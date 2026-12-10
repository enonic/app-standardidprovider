package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.enonic.xp.security.PrincipalKey;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
                                                            Map.of( "repository_id", "89012345", "environment", "production" ) ),
                               new FederatedIssuer.Account( "reader", "repo:acme/site:ref:refs/heads/main", Map.of() ) ),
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
        assertIgnored( "createAccount", "yes" );
        assertIgnored( "keys", "https://token.actions.githubusercontent.com/.well-known/jwks" );
        assertIgnored( "roles.claim", "repository" );
        assertIgnored( "roles.syncMode", "sync" );
        assertIgnored( "roles.mapping.0.role", "role:system.admin" );
    }

    @Test
    void accounts_are_not_created_and_given_no_roles_unless_asked()
    {
        final FederatedIssuer issuer = parse( github() ).getFirst();

        assertFalse( issuer.createAccount() );
        assertNull( issuer.roles() );
    }

    @Test
    void an_issuer_that_creates_its_accounts_and_gives_them_roles()
    {
        final Map<String, String> configuration = github();
        configuration.put( PREFIX + "github.createAccount", "true" );
        configuration.put( PREFIX + "github.roles.claim", "repository" );
        configuration.put( PREFIX + "github.roles.mapping.0.value", "acme/site" );
        configuration.put( PREFIX + "github.roles.mapping.0.role", "role:system.admin" );
        configuration.put( PREFIX + "github.roles.mapping.1.value", "acme/docs" );
        configuration.put( PREFIX + "github.roles.mapping.1.role", "role:cms.cm.app" );

        final FederatedIssuer issuer = parse( configuration ).getFirst();

        assertTrue( issuer.createAccount() );
        assertEquals( new FederatedIssuer.Roles( "repository", List.of(
            new FederatedIssuer.Mapping( "acme/site", PrincipalKey.from( "role:system.admin" ) ),
            new FederatedIssuer.Mapping( "acme/docs", PrincipalKey.from( "role:cms.cm.app" ) ) ), false ), issuer.roles() );

        configuration.put( PREFIX + "github.roles.syncMode", "sync" );
        assertTrue( parse( configuration ).getFirst().roles().sync() );
    }

    @Test
    void roles_that_are_not_wholly_said_leave_the_issuer_out()
    {
        final Map<String, String> configuration = github();
        configuration.put( PREFIX + "github.roles.claim", "repository" );
        configuration.put( PREFIX + "github.roles.mapping.0.value", "acme/site" );
        configuration.put( PREFIX + "github.roles.mapping.0.role", "role:system.admin" );
        assertEquals( 1, parse( configuration ).size() );

        for ( final String role : new String[]{"system.admin", "group:system:admins", "user:system:su", "role:system.everyone",
            "role:system.authenticated"} )
        {
            configuration.put( PREFIX + "github.roles.mapping.0.role", role );
            assertTrue( parse( configuration ).isEmpty(), role );
        }
        configuration.put( PREFIX + "github.roles.mapping.0.role", "role:system.admin" );

        configuration.put( PREFIX + "github.roles.syncMode", "replace" );
        assertTrue( parse( configuration ).isEmpty() );
        configuration.remove( PREFIX + "github.roles.syncMode" );

        configuration.put( PREFIX + "github.roles.mapping.1.value", "acme/docs" );
        assertTrue( parse( configuration ).isEmpty(), "a value without a role" );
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
