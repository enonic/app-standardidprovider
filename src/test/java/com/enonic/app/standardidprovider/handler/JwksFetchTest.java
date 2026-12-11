package com.enonic.app.standardidprovider.handler;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads keys from an address whose certificate no client trusts by default and which answers only a caller with a
 * token, as the API server of a cluster does.
 */
class JwksFetchTest
{
    private static final String TOKEN = "eyJhbGciOiJSUzI1NiJ9.reader.signature";

    private static final String KEYS = "{\"keys\":[]}";

    @TempDir
    static Path dir;

    private static HttpsServer server;

    private static URI uri;

    private static Path caCert;

    private static Path token;

    @BeforeAll
    static void serve()
        throws Exception
    {
        final Path keyStore = dir.resolve( "server.p12" );
        caCert = dir.resolve( "ca.crt" );
        keytool( "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost",
                 "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", keyStore.toString(), "-storepass",
                 "changeit" );
        keytool( "-exportcert", "-rfc", "-alias", "server", "-keystore", keyStore.toString(), "-storepass", "changeit", "-file",
                 caCert.toString() );
        token = Files.writeString( dir.resolve( "token" ), TOKEN + "\n" );

        final KeyStore keys = KeyStore.getInstance( "PKCS12" );
        try (InputStream in = Files.newInputStream( keyStore ))
        {
            keys.load( in, "changeit".toCharArray() );
        }
        final KeyManagerFactory keyManagers = KeyManagerFactory.getInstance( KeyManagerFactory.getDefaultAlgorithm() );
        keyManagers.init( keys, "changeit".toCharArray() );
        final SSLContext context = SSLContext.getInstance( "TLS" );
        context.init( keyManagers.getKeyManagers(), null, null );

        server = HttpsServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
        server.setHttpsConfigurator( new HttpsConfigurator( context ) );
        server.createContext( "/jwks", exchange -> {
            final boolean allowed = ( "Bearer " + TOKEN ).equals( exchange.getRequestHeaders().getFirst( "Authorization" ) );
            final byte[] body = ( allowed ? KEYS : "{}" ).getBytes( StandardCharsets.UTF_8 );
            exchange.sendResponseHeaders( allowed ? 200 : 401, body.length );
            exchange.getResponseBody().write( body );
            exchange.close();
        } );
        server.createContext( "/stalls", exchange -> {
            exchange.sendResponseHeaders( 200, 0 );
            exchange.getResponseBody().write( '{' );
            exchange.getResponseBody().flush();
            try
            {
                Thread.sleep( 20_000 );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        } );
        server.setExecutor( Executors.newCachedThreadPool( runnable -> {
            final Thread thread = new Thread( runnable );
            thread.setDaemon( true );
            return thread;
        } ) );
        server.start();
        uri = URI.create( "https://localhost:" + server.getAddress().getPort() + "/jwks" );
    }

    @AfterAll
    static void stop()
    {
        server.stop( 0 );
    }

    private static void keytool( final String... arguments )
        throws Exception
    {
        final String[] command = new String[arguments.length + 1];
        command[0] = Path.of( System.getProperty( "java.home" ), "bin", "keytool" ).toString();
        System.arraycopy( arguments, 0, command, 1, arguments.length );
        final Process process = new ProcessBuilder( command ).redirectErrorStream( true ).start();
        final String output = new String( process.getInputStream().readAllBytes(), StandardCharsets.UTF_8 );
        assertEquals( 0, process.waitFor(), output );
    }

    @Test
    void keys_are_read_with_the_certificate_and_the_token_of_the_files()
        throws Exception
    {
        assertEquals( KEYS, new String( JwksServiceImpl.fetch( new JwksSource( uri, caCert, token ) ), StandardCharsets.UTF_8 ) );
    }

    @Test
    void a_certificate_no_file_vouches_for_is_not_trusted()
    {
        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, null, token ) ) );
    }

    @Test
    void an_address_that_wants_a_token_gives_no_keys_without_one()
        throws Exception
    {
        final IOException refused = assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, caCert, null ) ) );
        assertEquals( "answered 401", refused.getMessage() );

        final Path wrong = Files.writeString( dir.resolve( "wrong" ), "another.token" );
        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, caCert, wrong ) ) );
    }

    @Test
    void an_answer_that_does_not_end_is_given_up()
    {
        final URI stalls = URI.create( uri.toString().replace( "/jwks", "/stalls" ) );
        final long started = System.nanoTime();

        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( stalls, caCert, token ) ) );

        assertTrue( Duration.ofNanos( System.nanoTime() - started ).toSeconds() < 8, "within the time one read may take" );
    }

    @Test
    void an_interrupted_read_of_an_answer_that_does_not_end_is_given_up_at_once()
        throws Exception
    {
        final URI stalls = URI.create( uri.toString().replace( "/jwks", "/stalls" ) );
        final Thread reader = new Thread( () -> assertThrows( IOException.class,
                                                              () -> JwksServiceImpl.fetch( new JwksSource( stalls, caCert, token ) ) ) );
        reader.start();
        Thread.sleep( 1_500 );
        reader.interrupt();
        reader.join( 2_000 );

        assertFalse( reader.isAlive(), "the read is over" );
    }

    @Test
    void files_that_do_not_hold_what_they_should_give_no_keys()
        throws Exception
    {
        final Path empty = Files.writeString( dir.resolve( "empty" ), " \n" );
        final Path lines = Files.writeString( dir.resolve( "lines" ), "a\r\nX-Injected: b" );

        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, caCert, empty ) ) );
        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, caCert, lines ) ) );
        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, empty, token ) ) );
        assertThrows( IOException.class, () -> JwksServiceImpl.fetch( new JwksSource( uri, dir.resolve( "missing" ), token ) ) );
    }
}
