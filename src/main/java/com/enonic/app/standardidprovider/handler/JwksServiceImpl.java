package com.enonic.app.standardidprovider.handler;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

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
 * key ids cannot make it call the issuer at will.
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
    public Optional<RSAPublicKey> getKey( final JwksSource source, final String keyId )
    {
        final Keys keys = cache.compute( source, ( key, held ) -> {
            final Instant now = clock.instant();
            final boolean fresh = held != null && now.isBefore( held.readAt.plus( KEEP ) );
            final boolean mayRetry = held == null || !now.isBefore( held.readAt.plus( RETRY ) );
            if ( fresh && ( held.byId.containsKey( keyId ) || !mayRetry ) )
            {
                return held;
            }
            return mayRetry ? read( key, now ) : held;
        } );
        return Optional.ofNullable( keys.byId.get( keyId ) );
    }

    private Keys read( final JwksSource source, final Instant now )
    {
        try
        {
            return new Keys( parse( fetcher.fetch( source ) ), now );
        }
        catch ( IOException | RuntimeException e )
        {
            LOG.warn( "Cannot read the keys at [{}]: {}", source.uri(), e.getMessage() );
            return new Keys( Map.of(), now );
        }
    }

    static Map<String, RSAPublicKey> parse( final byte[] jwks )
        throws IOException
    {
        final Map<String, RSAPublicKey> keys = new HashMap<>();
        for ( final JsonNode key : MAPPER.readTree( jwks ).path( "keys" ) )
        {
            final String keyId = key.path( "kid" ).asText( "" );
            final String use = key.path( "use" ).asText( "sig" );
            if ( !"RSA".equals( key.path( "kty" ).asText() ) || keyId.isEmpty() || !"sig".equals( use ) )
            {
                continue;
            }
            try
            {
                final BigInteger modulus = new BigInteger( 1, Base64.getUrlDecoder().decode( key.path( "n" ).asText() ) );
                final BigInteger exponent = new BigInteger( 1, Base64.getUrlDecoder().decode( key.path( "e" ).asText() ) );
                final RSAPublicKeySpec spec = new RSAPublicKeySpec( modulus, exponent );
                keys.put( keyId, (RSAPublicKey) KeyFactory.getInstance( "RSA" ).generatePublic( spec ) );
            }
            catch ( GeneralSecurityException | IllegalArgumentException e )
            {
                LOG.debug( "Key [{}] is left out: {}", keyId, e.getMessage() );
            }
        }
        return Map.copyOf( keys );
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
            final HttpResponse<InputStream> response = client.send( request, HttpResponse.BodyHandlers.ofInputStream() );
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
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
            throw new IOException( "interrupted", e );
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

    private record Keys(Map<String, RSAPublicKey> byId, Instant readAt)
    {
    }
}
