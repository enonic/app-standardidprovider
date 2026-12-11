package com.enonic.app.standardidprovider.handler;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwksServiceImplTest
{
    private static final JwksSource JWKS = new JwksSource( URI.create( "https://issuer.example.com/jwks" ), null, null );

    private static final RSAPublicKey KEY = RSAKeyHelper.getPublicKey( TestHelper.ENCODED_PUBLIC_KEY );

    private final AtomicInteger fetches = new AtomicInteger();

    private final AtomicReference<CountDownLatch> stall = new AtomicReference<>();

    private final AtomicReference<String> published = new AtomicReference<>( jwks( "first" ) );

    private final AtomicReference<Instant> now = new AtomicReference<>( Instant.parse( "2026-12-10T10:00:00Z" ) );

    private final JwksServiceImpl service = new JwksServiceImpl( uri -> {
        fetches.incrementAndGet();
        final CountDownLatch release = stall.get();
        if ( release != null )
        {
            try
            {
                release.await();
            }
            catch ( InterruptedException e )
            {
                throw new IOException( e );
            }
        }
        final String body = published.get();
        if ( body == null )
        {
            throw new IOException( "answered 503" );
        }
        return body.getBytes( StandardCharsets.UTF_8 );
    }, new Clock()
    {
        @Override
        public ZoneOffset getZone()
        {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone( final java.time.ZoneId zone )
        {
            return this;
        }

        @Override
        public Instant instant()
        {
            return now.get();
        }
    } );

    private static String jwk( final String keyId, final String type, final String use )
    {
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return "{\"kty\":\"" + type + "\",\"use\":\"" + use + "\",\"alg\":\"RS256\",\"kid\":\"" + keyId + "\",\"n\":\"" +
            encoder.encodeToString( KEY.getModulus().toByteArray() ) + "\",\"e\":\"" +
            encoder.encodeToString( KEY.getPublicExponent().toByteArray() ) + "\"}";
    }

    private static String jwks( final String... keyIds )
    {
        final StringBuilder keys = new StringBuilder();
        for ( final String keyId : keyIds )
        {
            keys.append( keys.isEmpty() ? "" : "," ).append( jwk( keyId, "RSA", "sig" ) );
        }
        return "{\"keys\":[" + keys + "]}";
    }

    private void pass( final Duration duration )
    {
        now.updateAndGet( instant -> instant.plus( duration ) );
    }

    @Test
    void a_published_key_is_read_once_and_kept()
    {
        assertEquals( KEY, service.getKey( JWKS, "first" ).orElseThrow() );
        assertEquals( KEY, service.getKey( JWKS, "first" ).orElseThrow() );

        assertEquals( 1, fetches.get() );
    }

    @Test
    void keys_are_read_again_after_an_hour()
    {
        service.getKey( JWKS, "first" );
        published.set( jwks( "second" ) );
        pass( Duration.ofMinutes( 61 ) );

        assertTrue( service.getKey( JWKS, "first" ).isEmpty(), "a key the issuer withdrew" );
        assertEquals( 2, fetches.get() );
    }

    @Test
    void an_unknown_key_id_reads_the_keys_again_once_a_minute_at_most()
    {
        service.getKey( JWKS, "first" );
        published.set( jwks( "first", "second" ) );

        assertTrue( service.getKey( JWKS, "second" ).isEmpty(), "within the minute" );
        assertTrue( service.getKey( JWKS, "made-up" ).isEmpty() );
        assertEquals( 1, fetches.get() );

        pass( Duration.ofSeconds( 61 ) );
        assertEquals( KEY, service.getKey( JWKS, "second" ).orElseThrow() );
        assertEquals( 2, fetches.get() );
    }

    @Test
    void keys_that_cannot_be_read_are_none()
    {
        published.set( null );

        assertTrue( service.getKey( JWKS, "first" ).isEmpty() );
        assertTrue( service.getKey( JWKS, "first" ).isEmpty() );
        assertEquals( 1, fetches.get(), "not asked again within the minute" );

        published.set( jwks( "first" ) );
        pass( Duration.ofSeconds( 61 ) );
        assertEquals( KEY, service.getKey( JWKS, "first" ).orElseThrow() );
    }

    @Test
    void keys_are_kept_for_their_hour_when_reading_them_again_fails()
    {
        service.getKey( JWKS, "first" );
        published.set( null );
        pass( Duration.ofSeconds( 61 ) );

        assertTrue( service.getKey( JWKS, "made-up" ).isEmpty() );
        assertEquals( 2, fetches.get() );
        assertEquals( KEY, service.getKey( JWKS, "first" ).orElseThrow(), "the key read before" );
        assertTrue( service.getKey( JWKS, "made-up" ).isEmpty() );
        assertEquals( 2, fetches.get(), "not asked again within the minute" );

        pass( Duration.ofMinutes( 59 ) );
        assertTrue( service.getKey( JWKS, "first" ).isEmpty(), "past its hour" );
        assertEquals( 3, fetches.get() );

        pass( Duration.ofSeconds( 30 ) );
        assertTrue( service.getKey( JWKS, "first" ).isEmpty() );
        assertEquals( 3, fetches.get() );
    }

    @Test
    void only_signing_keys_with_an_id_count()
        throws Exception
    {
        final String unusable = jwk( "oct", "oct", "sig" ) + "," + jwk( "enc", "RSA", "enc" ) + "," + jwk( "", "RSA", "sig" );
        final String body = "{\"keys\":[" + unusable + "," +
            "{\"kty\":\"RSA\",\"kid\":\"broken\",\"n\":\"***\",\"e\":\"AQAB\"}," + jwk( "good", "RSA", "sig" ) + "]}";

        assertEquals( java.util.Set.of( "good" ), JwksServiceImpl.parse( body.getBytes( StandardCharsets.UTF_8 ) ).keySet() );
        assertTrue( JwksServiceImpl.parse( "{}".getBytes( StandardCharsets.UTF_8 ) ).isEmpty() );
    }

    @Test
    void a_key_for_something_else_than_verifying_its_algorithm_does_not_count()
        throws Exception
    {
        final String body = "{\"keys\":[" + with( "pss", "\"alg\":\"PS256\"" ) + "," + with( "es", "\"alg\":\"ES256\"" ) + "," +
            with( "encrypts", "\"key_ops\":[\"encrypt\"]" ) + "," + with( "no-ops", "\"key_ops\":[]" ) + "," +
            with( "ops-text", "\"key_ops\":\"verify\"" ) + "," + with( "verifies", "\"key_ops\":[\"sign\",\"verify\"]" ) + "," +
            with( "says-nothing", "\"x5t\":\"t\"" ) + "]}";

        assertEquals( java.util.Set.of( "verifies", "says-nothing" ),
                      JwksServiceImpl.parse( body.getBytes( StandardCharsets.UTF_8 ) ).keySet() );
    }

    private static String with( final String keyId, final String member )
    {
        final String alg = member.startsWith( "\"alg\"" ) ? "" : "\"alg\":\"RS256\",";
        return jwk( keyId, "RSA", "sig" ).replace( "\"alg\":\"RS256\",", alg + member + "," );
    }

    @Test
    void a_key_that_is_held_does_not_wait_for_the_keys_to_be_read_again()
        throws Exception
    {
        assertTrue( service.getKey( JWKS, "first" ).isPresent() );
        pass( Duration.ofMinutes( 2 ) );

        final CountDownLatch release = new CountDownLatch( 1 );
        stall.set( release );
        final Thread madeUp = new Thread( () -> service.getKey( JWKS, "made-up" ) );
        madeUp.start();
        try
        {
            while ( fetches.get() < 2 )
            {
                Thread.sleep( 10 );
            }
            final CompletableFuture<Boolean> held = CompletableFuture.supplyAsync( () -> service.getKey( JWKS, "first" ).isPresent() );
            assertTrue( held.get( 2, TimeUnit.SECONDS ) );
        }
        finally
        {
            release.countDown();
            madeUp.join();
        }
    }

    @Test
    void an_elliptic_curve_key_of_p256_counts()
        throws Exception
    {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance( "EC" );
        generator.initialize( new ECGenParameterSpec( "secp256r1" ) );
        final ECPublicKey key = (ECPublicKey) generator.generateKeyPair().getPublic();
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        final String point = "\"x\":\"" + encoder.encodeToString( key.getW().getAffineX().toByteArray() ) + "\",\"y\":\"" +
            encoder.encodeToString( key.getW().getAffineY().toByteArray() ) + "\"";
        final String body = "{\"keys\":[{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"ec\"," + point + "}," +
            "{\"kty\":\"EC\",\"crv\":\"P-384\",\"kid\":\"other-curve\"," + point + "}," +
            "{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"no-point\"}]}";

        final Map<String, PublicKey> keys = JwksServiceImpl.parse( body.getBytes( StandardCharsets.UTF_8 ) );

        assertEquals( java.util.Set.of( "ec" ), keys.keySet() );
        assertEquals( key, keys.get( "ec" ) );
    }
}
