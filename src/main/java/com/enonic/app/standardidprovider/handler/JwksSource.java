package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.nio.file.Path;

/**
 * Where an issuer publishes its signing keys, and what it takes to read them there.
 *
 * @param uri             the address of the keys
 * @param caCertPath      a file of the certificates that sign the address's own, in PEM, or null when the certificate is
 *                        one any client trusts
 * @param bearerTokenPath a file of the token the address is read with, or null when anyone may read it
 */
public record JwksSource(URI uri, Path caCertPath, Path bearerTokenPath)
{
}
