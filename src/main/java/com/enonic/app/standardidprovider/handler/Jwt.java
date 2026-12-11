package com.enonic.app.standardidprovider.handler;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A signed JSON Web Token (RFC 7519) in its compact form, as a service account or an issuer hands it over. Reading one
 * says nothing about who wrote it: only {@link #verify} does.
 */
public final class Jwt
{
    private static final ObjectMapper MAPPER = new ObjectMapper().enable( JsonParser.Feature.STRICT_DUPLICATE_DETECTION )
        .enable( DeserializationFeature.FAIL_ON_TRAILING_TOKENS );

    private static final int P256_BITS = 256;

    private static final BigDecimal EARLIEST = BigDecimal.valueOf( Instant.MIN.getEpochSecond() );

    private static final BigDecimal LATEST = BigDecimal.valueOf( Instant.MAX.getEpochSecond() );

    private final JsonNode header;

    private final JsonNode claims;

    private final byte[] signed;

    private final byte[] signature;

    private Jwt( final JsonNode header, final JsonNode claims, final byte[] signed, final byte[] signature )
    {
        this.header = header;
        this.claims = claims;
        this.signed = signed;
        this.signature = signature;
    }

    /**
     * Reads a token without verifying it.
     *
     * @param token the three parts of the compact form, separated by dots
     * @return the token
     * @throws IllegalArgumentException when it is not a signed token in the compact form
     */
    public static Jwt parse( final String token )
    {
        final String[] parts = token == null ? new String[0] : token.split( "\\.", -1 );
        if ( parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty() )
        {
            throw new IllegalArgumentException( "the token is not three parts separated by dots" );
        }
        final JsonNode header = object( parts[0], "header" );
        if ( header.has( "crit" ) )
        {
            throw new IllegalArgumentException( "the token's header asks for an extension that is not known here" );
        }
        final Jwt jwt = new Jwt( header, object( parts[1], "claims" ), ( parts[0] + "." + parts[1] ).getBytes( StandardCharsets.US_ASCII ),
                                 decode( parts[2], "signature" ) );
        jwt.instant( "exp" );
        jwt.instant( "nbf" );
        jwt.instant( "iat" );
        jwt.getAudience();
        return jwt;
    }

    private static byte[] decode( final String part, final String name )
    {
        try
        {
            return Base64.getUrlDecoder().decode( part );
        }
        catch ( IllegalArgumentException e )
        {
            throw new IllegalArgumentException( "the token's " + name + " is not base64url" );
        }
    }

    private static JsonNode object( final String part, final String name )
    {
        try
        {
            final JsonNode node = MAPPER.readTree( decode( part, name ) );
            if ( node == null || !node.isObject() )
            {
                throw new IllegalArgumentException( "the token's " + name + " is not a JSON object" );
            }
            return node;
        }
        catch ( IOException e )
        {
            throw new IllegalArgumentException( "the token's " + name + " is not a JSON object" );
        }
    }

    /**
     * The algorithm the token says it is signed with.
     *
     * @return the {@code alg} of its header, or null
     */
    public String getAlgorithm()
    {
        return text( header.get( "alg" ) );
    }

    /**
     * The key the token says it is signed with.
     *
     * @return the {@code kid} of its header, or null
     */
    public String getKeyId()
    {
        return text( header.get( "kid" ) );
    }

    /**
     * Who the token says issued it.
     *
     * @return the {@code iss} claim, or null
     */
    public String getIssuer()
    {
        return text( claims.get( "iss" ) );
    }

    /**
     * Who the token says it is about.
     *
     * @return the {@code sub} claim, or null
     */
    public String getSubject()
    {
        return text( claims.get( "sub" ) );
    }

    /**
     * Who the token says it is for.
     *
     * @return the values of the {@code aud} claim, which is one text or a list of texts; empty when there is none
     */
    public List<String> getAudience()
    {
        final JsonNode aud = claims.get( "aud" );
        final List<String> audience = new ArrayList<>();
        if ( aud == null || aud.isNull() )
        {
            return audience;
        }
        for ( final JsonNode value : aud.isArray() ? aud : List.of( aud ) )
        {
            if ( !value.isTextual() )
            {
                throw new IllegalArgumentException( "the token's aud is not text" );
            }
            audience.add( value.textValue() );
        }
        return audience;
    }

    /**
     * When the token says it was issued.
     *
     * @return the {@code iat} claim, or null
     */
    public Instant getIssuedAt()
    {
        return instant( "iat" );
    }

    /**
     * When the token says it expires.
     *
     * @return the {@code exp} claim, or null
     */
    public Instant getExpiresAt()
    {
        return instant( "exp" );
    }

    /**
     * A claim that is one value, as text.
     *
     * @param name the name of the claim
     * @return the text, number or boolean the claim holds, as text; null when there is no such claim or it holds a
     * list or an object
     */
    public String getScalar( final String name )
    {
        final JsonNode value = claims.get( name );
        return value != null && ( value.isTextual() || value.isNumber() || value.isBoolean() ) ? value.asText() : null;
    }

    private static String text( final JsonNode node )
    {
        return node != null && node.isTextual() ? node.textValue() : null;
    }

    private Instant instant( final String name )
    {
        final JsonNode value = claims.get( name );
        if ( value == null || value.isNull() )
        {
            return null;
        }
        if ( !value.isNumber() )
        {
            throw new IllegalArgumentException( "the token's " + name + " is not a number" );
        }
        final BigDecimal seconds = value.decimalValue();
        if ( seconds.compareTo( EARLIEST ) < 0 || seconds.compareTo( LATEST ) > 0 )
        {
            throw new IllegalArgumentException( "the token's " + name + " is not a time" );
        }
        return Instant.ofEpochSecond( seconds.longValue() );
    }

    /**
     * Verifies that the holder of a key signed the token, with the algorithm of that kind of key, and that it is in
     * force: issued, begun and not expired. A token whose algorithm is not the one of the key's kind is refused, so no
     * key is ever read as one of another kind.
     *
     * @param key           an RSA key for RS256, or an elliptic curve key of P-256 for ES256
     * @param now           the time to hold the token against
     * @param leewaySeconds how far the clock of whoever signed it may differ from this one
     * @throws IllegalArgumentException when the token is not signed by the key or is not in force, saying which
     */
    public void verify( final PublicKey key, final Instant now, final long leewaySeconds )
    {
        final String algorithm = getAlgorithm();
        final String jcaName;
        if ( "RS256".equals( algorithm ) && key instanceof RSAPublicKey )
        {
            jcaName = "SHA256withRSA";
        }
        else if ( "ES256".equals( algorithm ) && key instanceof ECPublicKey ecKey &&
            ecKey.getParams().getCurve().getField().getFieldSize() == P256_BITS && signature.length == P256_BITS / 4 )
        {
            jcaName = "SHA256withECDSAinP1363Format";
        }
        else
        {
            throw new IllegalArgumentException( "the token is not signed with the algorithm of its key" );
        }
        try
        {
            final Signature verifier = Signature.getInstance( jcaName );
            verifier.initVerify( key );
            verifier.update( signed );
            if ( !verifier.verify( signature ) )
            {
                throw new IllegalArgumentException( "the token's signature is not the key's" );
            }
        }
        catch ( GeneralSecurityException e )
        {
            throw new IllegalArgumentException( "the token's signature is not the key's" );
        }

        final Instant expiresAt = getExpiresAt();
        if ( expiresAt != null && !now.minusSeconds( leewaySeconds ).isBefore( expiresAt ) )
        {
            throw new IllegalArgumentException( "the token has expired" );
        }
        final Instant early = now.plusSeconds( leewaySeconds );
        final Instant notBefore = instant( "nbf" );
        if ( notBefore != null && early.isBefore( notBefore ) )
        {
            throw new IllegalArgumentException( "the token is not in force yet" );
        }
        final Instant issuedAt = getIssuedAt();
        if ( issuedAt != null && early.isBefore( issuedAt ) )
        {
            throw new IllegalArgumentException( "the token is issued in the future" );
        }
    }
}
