package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.enonic.xp.security.IdProviderKey;
import com.enonic.xp.security.PrincipalKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FederatedIssuerParserTest
{
    private static Map<String, String> github()
    {
        final Map<String, String> configuration = new HashMap<>();
        configuration.put( "issuer.github.iss", "https://token.actions.githubusercontent.com" );
        configuration.put( "issuer.github.jwksUri", "https://token.actions.githubusercontent.com/.well-known/jwks" );
        configuration.put( "issuer.github.aud", "https://xp.example.com, https://xp.example.com/admin" );
        configuration.put( "serviceAccount.deployer.issuer", "github" );
        configuration.put( "serviceAccount.deployer.claims.repository_id", "89012345" );
        configuration.put( "serviceAccount.deployer.claims.environment", "production" );
        return configuration;
    }

    private static List<FederatedIssuer> parse( final Map<String, String> configuration )
    {
        return FederatedIssuerParser.parse( configuration );
    }

    private static List<String> accounts( final Map<String, String> configuration )
    {
        return parse( configuration ).stream()
            .flatMap( issuer -> issuer.accounts().stream() )
            .map( FederatedIssuer.Account::name )
            .toList();
    }

    @Test
    void an_issuer_with_the_accounts_that_name_it()
    {
        final Map<String, String> configuration = github();
        configuration.put( "serviceAccount.reader.issuer", "github" );
        configuration.put( "serviceAccount.reader.sub", "repo:acme/site:ref:refs/heads/main" );
        configuration.put( "idprovider.system.autologin.jwt.enabled", "true" );

        final List<FederatedIssuer> issuers = parse( configuration );

        assertEquals( 1, issuers.size() );
        final FederatedIssuer issuer = issuers.getFirst();
        assertEquals( "github", issuer.name() );
        assertEquals( "https://token.actions.githubusercontent.com", issuer.iss() );
        assertEquals( new JwksSource( URI.create( "https://token.actions.githubusercontent.com/.well-known/jwks" ), null, null ),
                      issuer.jwks() );
        assertEquals( List.of( "https://xp.example.com", "https://xp.example.com/admin" ), issuer.aud() );
        assertEquals( List.of( new FederatedIssuer.Account( "deployer", null,
                                                            Map.of( "repository_id", "89012345", "environment", "production" ),
                                                            List.of(), null ),
                               new FederatedIssuer.Account( "reader", "repo:acme/site:ref:refs/heads/main", Map.of(), List.of(), null ) ),
                      issuer.accounts() );
    }

    @Test
    void an_issuer_whose_tokens_arrive_in_a_header_of_its_own()
    {
        assertNull( parse( github() ).getFirst().tokenHeader() );
        assertEquals( "X-Workload-Token", parse( with( "issuer.github.tokenHeader", "X-Workload-Token" ) ).getFirst().tokenHeader() );
        assertNull( parse( with( "issuer.github.tokenHeader", "Authorization" ) ).getFirst().tokenHeader(),
                    "the header a token arrives in anyway" );
    }

    @Test
    void an_issuer_whose_keys_take_a_certificate_and_a_token_to_read()
    {
        final Map<String, String> configuration = github();
        configuration.put( "issuer.github.caCertPath", "/var/run/secrets/ca.crt" );
        configuration.put( "issuer.github.bearerTokenPath", "/var/run/secrets/token" );

        final JwksSource jwks = parse( configuration ).getFirst().jwks();

        assertEquals( Path.of( "/var/run/secrets/ca.crt" ), jwks.caCertPath() );
        assertEquals( Path.of( "/var/run/secrets/token" ), jwks.bearerTokenPath() );
    }

    @Test
    void nothing_without_configuration()
    {
        assertTrue( parse( Map.of( "idprovider.system.autologin.jwt.enabled", "true" ) ).isEmpty() );
    }

    @Test
    void an_account_with_the_roles_it_is_given()
    {
        final Map<String, String> configuration = github();
        configuration.put( "serviceAccount.deployer.roles", "role:system.admin, role:cms.cm.app" );

        assertEquals( List.of( PrincipalKey.from( "role:system.admin" ), PrincipalKey.from( "role:cms.cm.app" ) ),
                      parse( configuration ).getFirst().accounts().getFirst().roles() );
    }

    @Test
    void an_account_that_may_act_for_users()
    {
        final Map<String, String> configuration = github();
        assertNull( parse( configuration ).getFirst().accounts().getFirst().impersonation() );

        configuration.put( "serviceAccount.deployer.impersonate.header", "X-On-Behalf-Of" );
        configuration.put( "serviceAccount.deployer.impersonate.idProvider", "enonic-cloud" );

        assertEquals( new FederatedIssuer.Impersonation( "X-On-Behalf-Of", IdProviderKey.from( "enonic-cloud" ) ),
                      parse( configuration ).getFirst().accounts().getFirst().impersonation() );
    }

    @Test
    void an_issuer_that_could_let_in_more_than_it_says_is_left_out_with_its_accounts()
    {
        assertNoIssuer( "issuer.github.jwksUri", "http://token.actions.githubusercontent.com/.well-known/jwks" );
        assertNoIssuer( "issuer.github.jwksUri", "not a url" );
        assertNoIssuer( "issuer.github.jwksUri", null );
        assertNoIssuer( "issuer.github.caCertPath", "ca.crt" );
        assertNoIssuer( "issuer.github.caCertPath", "" );
        assertNoIssuer( "issuer.github.bearerTokenPath", "../token" );
        assertNoIssuer( "issuer.github.iss", null );
        assertNoIssuer( "issuer.github.aud", null );
        assertNoIssuer( "issuer.github.aud", " , " );
        assertNoIssuer( "issuer.github.flow", "github" );
        assertNoIssuer( "issuer.github.tokenHeader", "X Token" );
        assertNoIssuer( "issuer.github.tokenHeader", "" );
        assertNoIssuer( "issuer.github.createAccount", "true" );
        assertNoIssuer( "issuer.github.account.reader.sub", "repo:acme/site" );
    }

    @Test
    void an_account_that_could_let_in_more_than_it_says_is_left_out()
    {
        assertNoAccount( "serviceAccount.deployer.issuer", null );
        assertNoAccount( "serviceAccount.deployer.issuer", "gitlab" );
        assertNoAccount( "serviceAccount.deployer.claims.iss", "https://token.actions.githubusercontent.com" );
        assertNoAccount( "serviceAccount.deployer.claims.aud", "https://xp.example.com" );
        assertNoAccount( "serviceAccount.deployer.claims.sub", "repo:acme/site" );
        assertNoAccount( "serviceAccount.deployer.sub", "" );
        assertNoAccount( "serviceAccount.deployer.role", "role:system.admin" );
        assertNoAccount( "serviceAccount.deployer.roles", "" );
        assertNoAccount( "serviceAccount.deployer.roles", "system.admin" );
        assertNoAccount( "serviceAccount.deployer.roles", "role:system.admin, group:system:admins" );
        assertNoAccount( "serviceAccount.deployer.roles", "user:system:su" );
        assertNoAccount( "serviceAccount.deployer.roles", "role:system.everyone" );
        assertNoAccount( "serviceAccount.deployer.roles", "role:system.authenticated" );
        assertNoAccount( "serviceAccount.deployer.impersonate.header", "X-On-Behalf-Of" );
        assertNoAccount( "serviceAccount.deployer.impersonate.idProvider", "enonic-cloud" );
    }

    @Test
    void impersonation_needs_a_header_of_its_own_and_an_id_provider()
    {
        final Map<String, String> configuration = github();
        configuration.put( "serviceAccount.deployer.impersonate.idProvider", "enonic-cloud" );
        for ( final String header : new String[]{"Authorization", "authorization", "X On Behalf Of", "X-On:Behalf"} )
        {
            configuration.put( "serviceAccount.deployer.impersonate.header", header );
            assertTrue( accounts( configuration ).isEmpty(), header );
        }
        configuration.put( "serviceAccount.deployer.impersonate.header", "X-On-Behalf-Of" );
        configuration.put( "serviceAccount.deployer.impersonate.idProvider", "enonic cloud" );
        assertTrue( accounts( configuration ).isEmpty() );
    }

    @Test
    void an_account_needs_something_a_token_must_carry()
    {
        final Map<String, String> configuration = github();
        configuration.keySet().removeIf( key -> key.contains( ".claims." ) );
        configuration.put( "serviceAccount.deployer.roles", "role:system.admin" );

        assertTrue( accounts( configuration ).isEmpty() );
    }

    @Test
    void a_name_that_cannot_be_an_account_is_left_out()
    {
        for ( final String name : new String[]{"su", "anonymous", "Deployer", "-deployer"} )
        {
            final Map<String, String> configuration = github();
            configuration.put( "serviceAccount." + name + ".issuer", "github" );
            configuration.put( "serviceAccount." + name + ".sub", "repo:acme/site" );

            assertEquals( List.of( "deployer" ), accounts( configuration ), name );
        }
    }

    @Test
    void a_mistake_in_one_leaves_the_others()
    {
        final Map<String, String> configuration = github();
        configuration.put( "issuer.google.iss", "https://accounts.google.com" );
        configuration.put( "issuer.google.jwksUri", "http://www.googleapis.com/oauth2/v3/certs" );
        configuration.put( "issuer.google.aud", "https://xp.example.com" );
        configuration.put( "serviceAccount.importer.issuer", "google" );
        configuration.put( "serviceAccount.importer.sub", "112233445566778899" );
        configuration.put( "serviceAccount.reader.issuer", "github" );
        configuration.put( "serviceAccount.reader.claims.iss", "https://token.actions.githubusercontent.com" );

        assertEquals( List.of( "github" ), parse( configuration ).stream().map( FederatedIssuer::name ).toList() );
        assertEquals( List.of( "deployer" ), accounts( configuration ) );
    }

    private static Map<String, String> with( final String key, final String value )
    {
        final Map<String, String> configuration = github();
        if ( value == null )
        {
            configuration.remove( key );
        }
        else
        {
            configuration.put( key, value );
        }
        return configuration;
    }

    private static void assertNoIssuer( final String key, final String value )
    {
        assertTrue( parse( with( key, value ) ).isEmpty(), key + " = " + value );
    }

    private static void assertNoAccount( final String key, final String value )
    {
        final List<FederatedIssuer> issuers = parse( with( key, value ) );
        assertEquals( 1, issuers.size(), key + " = " + value );
        assertTrue( issuers.getFirst().accounts().isEmpty(), key + " = " + value );
    }
}
