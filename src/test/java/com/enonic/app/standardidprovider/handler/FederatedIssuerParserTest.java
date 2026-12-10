package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.enonic.xp.security.PrincipalKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FederatedIssuerParserTest
{
    private static final String PREFIX = "serviceAccount.";

    private static Map<String, String> github()
    {
        final Map<String, String> configuration = new HashMap<>();
        configuration.put( PREFIX + "github.issuer", "https://token.actions.githubusercontent.com" );
        configuration.put( PREFIX + "github.jwksUri", "https://token.actions.githubusercontent.com/.well-known/jwks" );
        configuration.put( PREFIX + "github.audience", "https://xp.example.com, https://xp.example.com/admin" );
        configuration.put( PREFIX + "github.account.deployer.claims.repository_id", "89012345" );
        configuration.put( PREFIX + "github.account.deployer.claims.environment", "production" );
        return configuration;
    }

    private static List<FederatedIssuer> parse( final Map<String, String> configuration )
    {
        return FederatedIssuerParser.parse( configuration, PREFIX );
    }

    @Test
    void an_issuer_with_its_accounts()
    {
        final Map<String, String> configuration = github();
        configuration.put( PREFIX + "github.flow", "github" );
        configuration.put( PREFIX + "github.account.reader.subject", "repo:acme/site:ref:refs/heads/main" );
        configuration.put( "idprovider.system.autologin.jwt.enabled", "true" );
        configuration.put( "idprovider.system.serviceAccount.github.issuer", "https://elsewhere.example.com" );

        final List<FederatedIssuer> issuers = parse( configuration );

        assertEquals( 1, issuers.size() );
        final FederatedIssuer issuer = issuers.getFirst();
        assertEquals( "github", issuer.name() );
        assertEquals( "https://token.actions.githubusercontent.com", issuer.issuer() );
        assertEquals( URI.create( "https://token.actions.githubusercontent.com/.well-known/jwks" ), issuer.jwksUri() );
        assertEquals( List.of( "https://xp.example.com", "https://xp.example.com/admin" ), issuer.audience() );
        assertEquals( "github", issuer.flow() );
        assertEquals( List.of( new FederatedIssuer.Account( "deployer", null,
                                                            Map.of( "repository_id", "89012345", "environment", "production" ),
                                                            List.of() ),
                               new FederatedIssuer.Account( "reader", "repo:acme/site:ref:refs/heads/main", Map.of(), List.of() ) ),
                      issuer.accounts() );
    }

    @Test
    void no_issuer_without_configuration()
    {
        assertTrue( parse( Map.of( "idprovider.system.autologin.jwt.enabled", "true" ) ).isEmpty() );
    }

    @Test
    void a_flow_is_optional()
    {
        assertNull( parse( github() ).getFirst().flow() );
    }

    @Test
    void an_issuer_that_could_let_in_more_than_it_says_is_left_out()
    {
        assertIgnored( "jwksUri", "http://token.actions.githubusercontent.com/.well-known/jwks" );
        assertIgnored( "jwksUri", "not a url" );
        assertIgnored( "jwksUri", null );
        assertIgnored( "issuer", null );
        assertIgnored( "audience", null );
        assertIgnored( "audience", " , " );
        assertIgnored( "flow", "a b" );
        assertIgnored( "account.deployer.claims.iss", "https://token.actions.githubusercontent.com" );
        assertIgnored( "account.deployer.claims.aud", "https://xp.example.com" );
        assertIgnored( "account.deployer.claims.sub", "repo:acme/site" );
        assertIgnored( "account.su.subject", "repo:acme/site" );
        assertIgnored( "account.anonymous.subject", "repo:acme/site" );
        assertIgnored( "account.Deployer.subject", "repo:acme/site" );
        assertIgnored( "account.reader.subject", "" );
        assertIgnored( "account.reader.role", "system.admin" );
        assertIgnored( "createAccount", "true" );
        assertIgnored( "roles.claim", "repository" );
        assertIgnored( "account.reader.roles", "role:system.admin" );
        assertIgnored( "account.deployer.roles", "" );
        assertIgnored( "account.deployer.roles", "system.admin" );
        assertIgnored( "account.deployer.roles", "role:system.admin, group:system:admins" );
        assertIgnored( "account.deployer.roles", "user:system:su" );
        assertIgnored( "account.deployer.roles", "role:system.everyone" );
        assertIgnored( "account.deployer.roles", "role:system.authenticated" );
    }

    @Test
    void an_account_with_the_roles_it_is_given()
    {
        final Map<String, String> configuration = github();
        configuration.put( PREFIX + "github.account.deployer.roles", "role:system.admin, role:cms.cm.app" );

        assertEquals( List.of( PrincipalKey.from( "role:system.admin" ), PrincipalKey.from( "role:cms.cm.app" ) ),
                      parse( configuration ).getFirst().accounts().getFirst().roles() );
    }

    @Test
    void an_issuer_without_an_account_is_left_out()
    {
        final Map<String, String> configuration = github();
        configuration.keySet().removeIf( key -> key.contains( ".account." ) );

        assertTrue( parse( configuration ).isEmpty() );
    }

    @Test
    void a_mistake_in_one_issuer_leaves_the_others()
    {
        final Map<String, String> configuration = github();
        configuration.put( PREFIX + "google.issuer", "https://accounts.google.com" );
        configuration.put( PREFIX + "google.jwksUri", "http://www.googleapis.com/oauth2/v3/certs" );
        configuration.put( PREFIX + "google.audience", "https://xp.example.com" );
        configuration.put( PREFIX + "google.account.deployer.subject", "112233445566778899" );

        assertEquals( List.of( "github" ), parse( configuration ).stream().map( FederatedIssuer::name ).toList() );
    }

    private static void assertIgnored( final String setting, final String value )
    {
        final Map<String, String> configuration = github();
        if ( value == null )
        {
            configuration.remove( PREFIX + "github." + setting );
        }
        else
        {
            configuration.put( PREFIX + "github." + setting, value );
        }
        assertTrue( parse( configuration ).isEmpty(), setting + " = " + value );
    }
}
