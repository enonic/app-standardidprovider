package com.enonic.app.standardidprovider.handler;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtTest
{
    private static final Instant NOW = Instant.parse( "2026-12-10T10:00:00Z" );

    private static final PublicKey RSA_KEY = RSAKeyHelper.getPublicKey( TestHelper.ENCODED_PUBLIC_KEY );

    private static KeyPair rsa;

    private static KeyPair ec;

    private static KeyPair ec384;

    @BeforeAll
    static void keys()
        throws Exception
    {
        final KeyPairGenerator rsaGenerator = KeyPairGenerator.getInstance( "RSA" );
        rsaGenerator.initialize( 2048 );
        rsa = rsaGenerator.generateKeyPair();
        ec = curve( "secp256r1" );
        ec384 = curve( "secp384r1" );
    }

    private static KeyPair curve( final String name )
        throws Exception
    {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance( "EC" );
        generator.initialize( new ECGenParameterSpec( name ) );
        return generator.generateKeyPair();
    }

    private static Map<String, Object> claims()
    {
        final Map<String, Object> claims = new LinkedHashMap<>();
        claims.put( "iss", "https://issuer.example.com" );
        claims.put( "sub", "workload" );
        claims.put( "aud", "https://xp.example.com" );
        claims.put( "iat", NOW.getEpochSecond() );
        claims.put( "exp", NOW.plusSeconds( 300 ).getEpochSecond() );
        return claims;
    }

    private static String raw( final String header, final String claims )
    {
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString( header.getBytes( StandardCharsets.UTF_8 ) ) + "." +
            encoder.encodeToString( claims.getBytes( StandardCharsets.UTF_8 ) ) + ".c2ln";
    }

    private static void assertRefused( final String message, final String token, final PublicKey key )
    {
        assertEquals( message, refusal( token, key, NOW, 0 ) );
    }

    private static String refusal( final String token, final PublicKey key, final Instant now, final long leeway )
    {
        return assertThrows( IllegalArgumentException.class, () -> Jwt.parse( token ).verify( key, now, leeway ) ).getMessage();
    }

    private static void assertVerified( final String token, final PublicKey key, final Instant now, final long leeway )
    {
        assertDoesNotThrow( () -> Jwt.parse( token ).verify( key, now, leeway ) );
    }

    @Test
    void what_a_token_says()
        throws Exception
    {
        final Map<String, Object> claims = claims();
        claims.put( "repository_id", 89012345 );
        claims.put( "environment", "production" );
        claims.put( "fork", false );
        claims.put( "labels", List.of( "a" ) );
        claims.put( "nested", Map.of( "a", "b" ) );

        final Jwt jwt = Jwt.parse( TestHelper.sign( "RS256", "kid-1", claims, rsa.getPrivate() ) );

        assertEquals( "RS256", jwt.getAlgorithm() );
        assertEquals( "kid-1", jwt.getKeyId() );
        assertEquals( "https://issuer.example.com", jwt.getIssuer() );
        assertEquals( "workload", jwt.getSubject() );
        assertEquals( List.of( "https://xp.example.com" ), jwt.getAudience() );
        assertEquals( NOW, jwt.getIssuedAt() );
        assertEquals( NOW.plusSeconds( 300 ), jwt.getExpiresAt() );
        assertEquals( "89012345", jwt.getScalar( "repository_id" ) );
        assertEquals( "production", jwt.getScalar( "environment" ) );
        assertEquals( "false", jwt.getScalar( "fork" ) );
        assertNull( jwt.getScalar( "labels" ) );
        assertNull( jwt.getScalar( "nested" ) );
        assertNull( jwt.getScalar( "missing" ) );
    }

    @Test
    void an_audience_is_one_text_or_a_list_of_them()
    {
        assertEquals( List.of( "a", "b" ), Jwt.parse( raw( "{\"alg\":\"RS256\"}", "{\"aud\":[\"a\",\"b\"]}" ) ).getAudience() );
        assertTrue( Jwt.parse( raw( "{\"alg\":\"RS256\"}", "{}" ) ).getAudience().isEmpty() );
        assertThrows( IllegalArgumentException.class, () -> Jwt.parse( raw( "{\"alg\":\"RS256\"}", "{\"aud\":[\"a\",1]}" ) ) );
        assertThrows( IllegalArgumentException.class, () -> Jwt.parse( raw( "{\"alg\":\"RS256\"}", "{\"aud\":{\"a\":\"b\"}}" ) ) );
    }

    @Test
    void a_token_signed_by_the_key_is_verified()
        throws Exception
    {
        assertVerified( TestHelper.sign( "RS256", "k", claims(), rsa.getPrivate() ), rsa.getPublic(), NOW, 0 );
        assertVerified( TestHelper.sign( "ES256", "k", claims(), ec.getPrivate() ), ec.getPublic(), NOW, 0 );
    }

    @Test
    void a_token_signed_by_another_key_is_refused()
        throws Exception
    {
        assertRefused( "the token's signature is not the key's", TestHelper.sign( "RS256", "k", claims(), rsa.getPrivate() ), RSA_KEY );
        final String byAnother = TestHelper.sign( "ES256", "k", claims(), curve( "secp256r1" ).getPrivate() );
        assertRefused( "the token's signature is not the key's", byAnother, ec.getPublic() );
    }

    @Test
    void a_token_changed_after_it_was_signed_is_refused()
        throws Exception
    {
        final String[] parts = TestHelper.sign( "RS256", "k", claims(), rsa.getPrivate() ).split( "\\." );
        final Map<String, Object> other = claims();
        other.put( "sub", "another" );
        final String forged = parts[0] + "." + TestHelper.sign( "RS256", "k", other, rsa.getPrivate() ).split( "\\." )[1] + "." + parts[2];

        assertRefused( "the token's signature is not the key's", forged, rsa.getPublic() );
    }

    @Test
    void a_key_is_never_read_as_one_of_another_kind()
        throws Exception
    {
        final String mismatch = "the token is not signed with the algorithm of its key";

        assertRefused( mismatch, TestHelper.sign( "HS256", "k", claims(), rsa.getPublic() ), rsa.getPublic() );
        assertRefused( mismatch, TestHelper.sign( "ES256", "k", claims(), ec.getPrivate() ), rsa.getPublic() );
        assertRefused( mismatch, TestHelper.sign( "RS256", "k", claims(), rsa.getPrivate() ), ec.getPublic() );
        assertRefused( mismatch, TestHelper.sign( "ES384", "k", claims(), ec.getPrivate() ), ec.getPublic() );
        assertRefused( mismatch, TestHelper.sign( "ES256", "k", claims(), ec384.getPrivate() ), ec384.getPublic() );
        assertRefused( mismatch, raw( "{\"alg\":\"none\"}", "{}" ), rsa.getPublic() );
        assertRefused( mismatch, raw( "{}", "{}" ), rsa.getPublic() );
        assertRefused( mismatch, raw( "{\"alg\":[\"RS256\"]}", "{}" ), rsa.getPublic() );
    }

    @Test
    void a_token_is_held_against_the_time()
        throws Exception
    {
        final String token = TestHelper.sign( "RS256", "k", claims(), rsa.getPrivate() );
        final PublicKey key = rsa.getPublic();

        assertVerified( token, key, NOW.plusSeconds( 299 ), 0 );
        assertEquals( "the token has expired", refusal( token, key, NOW.plusSeconds( 300 ), 0 ) );
        assertVerified( token, key, NOW.plusSeconds( 320 ), 30 );

        assertEquals( "the token is issued in the future", refusal( token, key, NOW.minusSeconds( 10 ), 0 ) );
        assertVerified( token, key, NOW.minusSeconds( 10 ), 30 );

        final Map<String, Object> later = claims();
        later.put( "nbf", NOW.plusSeconds( 60 ).getEpochSecond() );
        assertRefused( "the token is not in force yet", TestHelper.sign( "RS256", "k", later, rsa.getPrivate() ), rsa.getPublic() );
    }

    @Test
    void a_time_may_have_a_fraction()
    {
        assertEquals( NOW, Jwt.parse( raw( "{}", "{\"exp\":" + NOW.getEpochSecond() + ".75}" ) ).getExpiresAt() );
        assertEquals( NOW, Jwt.parse( raw( "{}", "{\"exp\":" + NOW.getEpochSecond() / 10 + "e1}" ) ).getExpiresAt() );
        assertEquals( Instant.EPOCH, Jwt.parse( raw( "{}", "{\"exp\":1e-999999999}" ) ).getExpiresAt() );
    }

    @Test
    void what_is_no_token_is_not_read()
    {
        final String header = "{\"alg\":\"RS256\"}";
        for ( final String token : new String[]{"", "a.b", "a.b.c.d", "a..c", ".b.c", "a.b.", "not a token", raw( "[]", "{}" ),
            raw( header, "\"text\"" ), raw( header, "{" ), raw( "{\"alg\":\"RS256\",\"alg\":\"none\"}", "{}" ),
            raw( header, "{\"sub\":\"a\",\"sub\":\"b\"}" ), raw( header, "{\"exp\":\"tomorrow\"}" ), raw( header, "{\"iat\":true}" ),
            raw( header, "{\"sub\":\"a\"}{\"sub\":\"b\"}" ), raw( header + "{}", "{}" ), raw( header, "{} 1" ),
            raw( header, "{\"exp\":-18446744071709551616}" ), raw( header, "{\"nbf\":18446744073709551616}" ),
            raw( header, "{\"iat\":1e999999999}" ), raw( header, "{\"exp\":-1e999999999}" ),
            raw( "{\"alg\":\"RS256\",\"crit\":[\"b64\"]}", "{}" ), raw( header, "{}" ).replace( ".c2ln", ".***" )} )
        {
            assertThrows( IllegalArgumentException.class, () -> Jwt.parse( token ), token );
        }
        assertThrows( IllegalArgumentException.class, () -> Jwt.parse( null ) );
    }
}
