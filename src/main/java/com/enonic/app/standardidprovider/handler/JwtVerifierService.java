package com.enonic.app.standardidprovider.handler;

import java.security.interfaces.RSAPublicKey;

/**
 * Verifies the token a service account signs with a key of its own.
 */
public interface JwtVerifierService
{
    /**
     * Verifies that a token is signed with RS256 by a key, is in force, and lives no longer than a service account's
     * own token may.
     *
     * @param jwt       the token
     * @param publicKey the key of the service account the token names
     * @throws RuntimeException when it is not
     */
    void verify( Jwt jwt, RSAPublicKey publicKey );
}
