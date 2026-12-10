package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.security.interfaces.RSAPublicKey;
import java.util.Optional;

/**
 * The signing keys issuers publish.
 */
public interface JwksService
{
    /**
     * The RSA key an issuer publishes under a key id.
     *
     * @param jwksUri where the issuer publishes its keys
     * @param keyId   the {@code kid} of the token to verify
     * @return the key, or empty when the issuer publishes none by that id or its keys cannot be read
     */
    Optional<RSAPublicKey> getKey( URI jwksUri, String keyId );
}
