package com.enonic.app.standardidprovider.handler;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Keeps the keys of each issuer for an hour. A key id it does not hold makes it read the keys again, as an issuer
 * that rotates its keys signs with one published since, though no more than once a minute, so tokens with made-up
 * key ids cannot make it call the issuer at will. A key it holds is handed over without waiting for such a read.
 */
@Component(immediate = true)
public class JwksServiceImpl
    implements JwksService
{
    private static final Logger LOG = LoggerFactory.getLogger( JwksServiceImpl.class );

    private static final Duration KEEP = Duration.ofHours( 1 );

    private static final Duration RETRY = Duration.ofMinutes( 1 );

    private static final Duration TIMEOUT = Duration.ofSeconds( 5 );

    private static final int MAX_BYTES = 1024 * 1024;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<JwksSource, Keys> cache = new ConcurrentHashMap<>();

    private final Fetcher fetcher;

    private final Clock clock;

    @Activate
    public JwksServiceImpl()
    {
        this( JwksServiceImpl::fetch, Clock.systemUTC() );
    }

    JwksServiceImpl( final Fetcher fetcher, final Clock clock )
    {
        this.fetcher = fetcher;
        this.clock = clock;
    }

    @Override
    public Optional<PublicKey> getKey( final JwksSource source, final String keyId )
    {
        final Keys known = cache.get( source );
        if ( known != null && clock.instant().isBefore( known.readAt.plus( KEEP ) ) && known.byId.containsKey( keyId ) )
        {
            return Optional.of( known.byId.get( keyId ) );
        }
        final Keys keys = cache.compute( source, ( key, held ) -> {
            final Instant now = clock.instant();
            final boolean fresh = held != null && now.isBefore( held.readAt.plus( KEEP ) );
            final Map<String, PublicKey> usable = fresh ? held.byId : Map.of();
            if ( usable.containsKey( keyId ) )
            {
                return held;
            }
            final boolean mayRead = held == null || !now.isBefore( held.triedAt.plus( RETRY ) );
            if ( !mayRead )
            {
                return fresh ? held : new Keys( usable, held.readAt, held.triedAt );
            }
            try
            {
                return new Keys( parse( fetcher.fetch( key ) ), now, now );
            }
            catch ( IOException | RuntimeException e )
            {
                LOG.warn( "Cannot read the keys at [{}]: {}", key.uri(), e.getMessage() );
                return new Keys( usable, fresh ? held.readAt : now, now );
            }
        } );
        return Optional.ofNullable( keys.byId.get( keyId ) );
    }

    static Map<String, PublicKey> parse( final byte[] jwks )
        throws IOException
    {
        final Map<String, PublicKey> keys = new HashMap<>();
        for ( final JsonNode key : MAPPER.readTree( jwks ).path( "keys" ) )
        {
            final String keyId = key.path( "kid" ).asText( "" );
            if ( keyId.isEmpty() || !"sig".equals( key.path( "use" ).asText( "sig" ) ) )
            {
                continue;
            }
            try
            {
                final String type = key.path( "kty" ).asText();
                if ( !verifies( key, "RSA".equals( type ) ? "RS256" : "ES256" ) )
                {
                    continue;
                }
                if ( "RSA".equals( type ) )
                {
                    keys.put( keyId, KeyFactory.getInstance( "RSA" )
                        .generatePublic( new RSAPublicKeySpec( number( key, "n" ), number( key, "e" ) ) ) );
                }
                else if ( "EC".equals( type ) && "P-256".equals( key.path( "crv" ).asText() ) )
                {
                    final ECPoint point = new ECPoint( number( key, "x" ), number( key, "y" ) );
                    keys.put( keyId, KeyFactory.getInstance( "EC" ).generatePublic( new ECPublicKeySpec( point, p256() ) ) );
                }
            }
            catch ( GeneralSecurityException | IllegalArgumentException e )
            {
                LOG.debug( "Key [{}] is left out: {}", keyId, e.getMessage() );
            }
        }
        return Map.copyOf( keys );
    }

    /**
     * Whether a key that says what it is for, says it is for verifying signatures of the algorithm of its kind.
     */
    private static boolean verifies( final JsonNode key, final String algorithm )
    {
        if ( key.has( "alg" ) && !algorithm.equals( key.path( "alg" ).asText() ) )
        {
            return false;
        }
        if ( !key.has( "key_ops" ) )
        {
            return true;
        }
        for ( final JsonNode operation : key.path( "key_ops" ) )
        {
            if ( "verify".equals( operation.asText() ) )
            {
                return true;
            }
        }
        return false;
    }

    private static BigInteger number( final JsonNode key, final String name )
    {
        final byte[] bytes = Base64.getUrlDecoder().decode( key.path( name ).asText() );
        if ( bytes.length == 0 )
        {
            throw new IllegalArgumentException( name + " is missing" );
        }
        return new BigInteger( 1, bytes );
    }

    private static ECParameterSpec p256()
        throws GeneralSecurityException
    {
        final AlgorithmParameters parameters = AlgorithmParameters.getInstance( "EC" );
        parameters.init( new ECGenParameterSpec( "secp256r1" ) );
        return parameters.getParameterSpec( ECParameterSpec.class );
    }

    /**
     * Reads the keys. The files a source names are read each time: a mounted token is replaced as it nears its expiry.
     */
    static byte[] fetch( final JwksSource source )
        throws IOException
    {
        final HttpRequest.Builder requestBuilder = HttpRequest.newBuilder( source.uri() )
            .timeout( TIMEOUT )
            .header( "Accept", "application/jwk-set+json, application/json" )
            .GET();
        if ( source.bearerTokenPath() != null )
        {
            final String token = Files.readString( source.bearerTokenPath() ).trim();
            if ( token.isEmpty() || !token.chars().allMatch( c -> c > ' ' && c < 127 ) )
            {
                throw new IOException( "[" + source.bearerTokenPath() + "] holds no token" );
            }
            requestBuilder.header( "Authorization", "Bearer " + token );
        }
        final HttpRequest request = requestBuilder.build();
        final HttpClient.Builder clientBuilder =
            HttpClient.newBuilder().connectTimeout( TIMEOUT ).followRedirects( HttpClient.Redirect.NEVER );
        if ( source.caCertPath() != null )
        {
            clientBuilder.sslContext( trusting( source.caCertPath() ) );
        }
        try (HttpClient client = clientBuilder.build())
        {
            final CompletableFuture<byte[]> download =
                client.sendAsync( request, HttpResponse.BodyHandlers.ofInputStream() ).thenApplyAsync( JwksServiceImpl::body );
            try
            {
                return download.get( TIMEOUT.toMillis(), TimeUnit.MILLISECONDS );
            }
            catch ( TimeoutException e )
            {
                client.shutdownNow();
                throw new IOException( "gave no full answer in " + TIMEOUT.toSeconds() + " seconds", e );
            }
            catch ( InterruptedException e )
            {
                client.shutdownNow();
                Thread.currentThread().interrupt();
                throw new IOException( "interrupted", e );
            }
            catch ( ExecutionException e )
            {
                final Throwable cause = e.getCause() instanceof UncheckedIOException ? e.getCause().getCause() : e.getCause();
                throw cause instanceof IOException io ? io : new IOException( String.valueOf( cause.getMessage() ), cause );
            }
        }
    }

    private static byte[] body( final HttpResponse<InputStream> response )
    {
        try (InputStream body = response.body())
        {
            if ( response.statusCode() != 200 )
            {
                throw new IOException( "answered " + response.statusCode() );
            }
            final byte[] bytes = body.readNBytes( MAX_BYTES + 1 );
            if ( bytes.length > MAX_BYTES )
            {
                throw new IOException( "answered more than " + MAX_BYTES + " bytes" );
            }
            return bytes;
        }
        catch ( IOException e )
        {
            throw new UncheckedIOException( e );
        }
    }

    /**
     * A TLS context that trusts the certificates of a file and no others.
     */
    private static SSLContext trusting( final Path caCertPath )
        throws IOException
    {
        try (InputStream in = Files.newInputStream( caCertPath ))
        {
            final KeyStore trusted = KeyStore.getInstance( KeyStore.getDefaultType() );
            trusted.load( null, null );
            int index = 0;
            for ( final Certificate certificate : CertificateFactory.getInstance( "X.509" ).generateCertificates( in ) )
            {
                trusted.setCertificateEntry( "ca-" + index++, certificate );
            }
            if ( index == 0 )
            {
                throw new IOException( "[" + caCertPath + "] holds no certificate" );
            }
            final TrustManagerFactory trustManagers = TrustManagerFactory.getInstance( TrustManagerFactory.getDefaultAlgorithm() );
            trustManagers.init( trusted );
            final SSLContext context = SSLContext.getInstance( "TLS" );
            context.init( null, trustManagers.getTrustManagers(), null );
            return context;
        }
        catch ( GeneralSecurityException e )
        {
            throw new IOException( "[" + caCertPath + "] cannot be trusted: " + e.getMessage(), e );
        }
    }

    @FunctionalInterface
    interface Fetcher
    {
        byte[] fetch( JwksSource source )
            throws IOException;
    }

    /**
     * @param byId    the keys, by the id a token names them with
     * @param readAt  when they were read; they are kept for an hour
     * @param triedAt when the address was last asked, with or without an answer; it is not asked again for a minute
     */
    private record Keys(Map<String, PublicKey> byId, Instant readAt, Instant triedAt)
    {
    }
}
