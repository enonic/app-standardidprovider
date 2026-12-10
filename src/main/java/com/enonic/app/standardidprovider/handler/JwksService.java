package com.enonic.app.standardidprovider.handler;

import java.security.PublicKey;
import java.util.Optional;

/**
 * The signing keys issuers publish.
 */
public interface JwksService
{
    /**
     * The signing key an issuer publishes under a key id: an RSA key, or an elliptic curve key of the curve P-256.
     *
     * @param source  where the issuer publishes its keys
     * @param keyId   the {@code kid} of the token to verify
     * @return the key, or empty when the issuer publishes none by that id or its keys cannot be read
     */
    Optional<PublicKey> getKey( JwksSource source, String keyId );
}
