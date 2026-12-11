package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.nio.file.Path;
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
    private static Map<String, String> github()
    {
        final Map<String, String> configuration = new HashMap<>();
        configuration.put( "issuer.github.iss", "https://token.actions.githubusercontent.com" );
        configuration.put( "issuer.github.jwksUri", "https://token.actions.githubusercontent.com/.well-known/jwks" );
        configuration.put( "issuer.github.aud", "https://xp.example.com, https://xp.example.com/admin" );
        configuration.put( "user.deployer.trust.ci.issuer", "github" );
        configuration.put( "user.deployer.trust.ci.claims.repository_id", "89012345" );
        configuration.put( "user.deployer.trust.ci.claims.environment", "production" );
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
        configuration.put( "user.reader.trust.ci.issuer", "github" );
        configuration.put( "user.reader.trust.ci.claims.sub", "repo:acme/site:ref:refs/heads/main" );
        configuration.put( "idprovider.system.autologin.jwt.enabled", "true" );

        final List<FederatedIssuer> issuers = parse( configuration );

        assertEquals( 1, issuers.size() );
        final FederatedIssuer issuer = issuers.getFirst();
        assertEquals( "github", issuer.name() );
        assertEquals( "https://token.actions.githubusercontent.com", issuer.iss() );
        assertEquals( new JwksSource( URI.create( "https://token.actions.githubusercontent.com/.well-known/jwks" ), null, null ),
                      issuer.jwks() );
        assertEquals( List.of( "https://xp.example.com", "https://xp.example.com/admin" ), issuer.aud() );
        assertEquals( List.of( new FederatedIssuer.Account( "deployer",
                                                            Map.of( "repository_id", "89012345", "environment", "production" ),
                                                            List.of() ),
                               new FederatedIssuer.Account( "reader", Map.of( "sub", "repo:acme/site:ref:refs/heads/main" ), List.of() ) ),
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
        configuration.put( "user.deployer.roles", "role:system.admin, role:cms.cm.app" );

        assertEquals( List.of( PrincipalKey.from( "role:system.admin" ), PrincipalKey.from( "role:cms.cm.app" ) ),
                      parse( configuration ).getFirst().accounts().getFirst().roles() );
    }

    @Test
    void properties_of_the_framework_that_hold_no_text_are_passed_over()
    {
        final Map<String, Object> configuration = new HashMap<>( github() );
        configuration.put( "component.id", 42L );
        configuration.put( "component.name", "config" );
        configuration.put( "issuer.github.count", 3 );

        assertTrue( FederatedIssuerParser.parse( configuration ).isEmpty(), "a number is the text of a setting, here an unknown one" );
        configuration.remove( "issuer.github.count" );
        assertEquals( 1, FederatedIssuerParser.parse( configuration ).size() );
    }

    @Test
    void an_issuer_whose_accounts_may_act_for_users()
    {
        final Map<String, String> configuration = github();
        assertNull( parse( configuration ).getFirst().impersonation() );

        configuration.put( "issuer.github.impersonate.header", "X-On-Behalf-Of" );
        assertEquals( byAccount( "X-On-Behalf-Of", null, null, FederatedIssuer.Unknown.REFUSE ),
                      parse( configuration ).getFirst().impersonation() );

        configuration.put( "issuer.github.impersonate.unknown", "self" );
        assertEquals( byAccount( "X-On-Behalf-Of", null, null, FederatedIssuer.Unknown.SELF ),
                      parse( configuration ).getFirst().impersonation() );

        configuration.put( "issuer.github.impersonate.unknown", "refuse" );
        assertEquals( byAccount( "X-On-Behalf-Of", null, null, FederatedIssuer.Unknown.REFUSE ),
                      parse( configuration ).getFirst().impersonation() );

        configuration.put( "issuer.github.impersonate.unknown", "true" );
        assertTrue( parse( configuration ).isEmpty() );
    }

    @Test
    void an_issuer_whose_accounts_act_for_users_with_the_users_own_roles()
    {
        final Map<String, String> configuration = with( "issuer.github.impersonate.header", "X-On-Behalf-Of" );
        configuration.put( "issuer.github.impersonate.roles", "user" );
        assertEquals( FederatedIssuer.Roles.USER, parse( configuration ).getFirst().impersonation().roles() );

        configuration.put( "issuer.github.impersonate.roles", "account" );
        assertEquals( FederatedIssuer.Roles.ACCOUNT, parse( configuration ).getFirst().impersonation().roles() );

        configuration.put( "issuer.github.impersonate.roles", "both" );
        assertTrue( parse( configuration ).isEmpty() );
        assertNoIssuer( "issuer.github.impersonate.roles", "user" );
    }

    @Test
    void an_issuer_whose_tokens_name_the_user_to_act_for()
    {
        final Map<String, String> configuration = github();
        configuration.put( "issuer.github.impersonate.claim", "email" );
        assertEquals( byAccount( null, "email", null, FederatedIssuer.Unknown.REFUSE ),
                      parse( configuration ).getFirst().impersonation() );

        configuration.put( "issuer.github.impersonate.unknown", "transient" );
        assertEquals( byAccount( null, "email", null, FederatedIssuer.Unknown.TRANSIENT ),
                      parse( configuration ).getFirst().impersonation() );

        configuration.put( "issuer.github.impersonate.prefix", "accounts.google.com:" );
        assertEquals( byAccount( null, "email", "accounts.google.com:", FederatedIssuer.Unknown.TRANSIENT ),
                      parse( configuration ).getFirst().impersonation() );
        configuration.put( "issuer.github.impersonate.prefix", "" );
        assertTrue( parse( configuration ).isEmpty(), "an empty prefix" );
        configuration.remove( "issuer.github.impersonate.prefix" );

        configuration.put( "issuer.github.impersonate.header", "X-On-Behalf-Of" );
        assertTrue( parse( configuration ).isEmpty(), "a header and a claim" );
        configuration.remove( "issuer.github.impersonate.claim" );
        configuration.put( "issuer.github.impersonate.prefix", "accounts.google.com:" );
        assertTrue( parse( configuration ).isEmpty(), "a prefix for a header" );

        for ( final String claim : new String[]{"", "iss", "aud", "exp", "nbf", "iat", "jti"} )
        {
            assertNoIssuer( "issuer.github.impersonate.claim", claim );
        }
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
        for ( final String header : new String[]{"Authorization", "authorization", "X On Behalf Of", "X-On:Behalf", ""} )
        {
            assertNoIssuer( "issuer.github.impersonate.header", header );
        }
        assertNoIssuer( "issuer.github.impersonate.unknown", "refuse" );
        final Map<String, String> same = with( "issuer.github.tokenHeader", "X-Token" );
        same.put( "issuer.github.impersonate.header", "x-token" );
        assertTrue( parse( same ).isEmpty(), "one header for the token and the user" );
        assertNoIssuer( "issuer.github.createAccount", "true" );
        assertNoIssuer( "issuer.github.account.reader.sub", "repo:acme/site" );
    }

    @Test
    void an_account_that_could_let_in_more_than_it_says_is_left_out()
    {
        assertNoAccount( "user.deployer.trust.ci.issuer", null );
        assertNoAccount( "user.deployer.trust.ci.issuer", "gitlab" );
        assertNoAccount( "user.deployer.trust.ci.claims.iss", "https://token.actions.githubusercontent.com" );
        assertNoAccount( "user.deployer.trust.ci.claims.aud", "https://xp.example.com" );
        assertNoAccount( "user.deployer.trust.ci.claims.exp", "1796900000" );
        assertNoAccount( "user.deployer.trust.ci.claims.sub", "" );
        assertNoAccount( "user.deployer.sub", "repo:acme/site" );
        assertNoAccount( "user.deployer.subject", "repo:acme/site" );
        assertNoAccount( "user.deployer.role", "role:system.admin" );
        assertNoAccount( "user.deployer.roles", "" );
        assertNoAccount( "user.deployer.roles", "system.admin" );
        assertNoAccount( "user.deployer.roles", "role:system.admin, group:system:admins" );
        assertNoAccount( "user.deployer.roles", "user:system:su" );
        assertNoAccount( "user.deployer.roles", "role:system.everyone" );
        assertNoAccount( "user.deployer.roles", "role:system.authenticated" );
        assertNoAccount( "user.deployer.impersonate.header", "X-On-Behalf-Of" );
        assertNoAccount( "user.deployer.impersonate.idProvider", "enonic-cloud" );
        assertNoAccount( "user.deployer.impersonateHeader", "X-On-Behalf-Of" );
    }

    @Test
    void an_issuer_that_takes_the_address_a_request_comes_to_as_audience()
    {
        assertFalse( parse( github() ).getFirst().audSelf() );

        final Map<String, String> configuration = with( "issuer.github.audSelf", "true" );
        assertTrue( parse( configuration ).getFirst().audSelf() );
        configuration.remove( "issuer.github.aud" );
        assertEquals( List.of(), parse( configuration ).getFirst().aud(), "no other audience" );

        configuration.put( "issuer.github.audSelf", "false" );
        assertTrue( parse( configuration ).isEmpty(), "no audience at all" );
        assertNoIssuer( "issuer.github.audSelf", "yes" );
    }

    @Test
    void an_account_trusted_by_several_issuers_or_by_one_in_several_ways()
    {
        final Map<String, String> configuration = github();
        configuration.put( "issuer.google.iss", "https://accounts.google.com" );
        configuration.put( "issuer.google.jwksUri", "https://www.googleapis.com/oauth2/v3/certs" );
        configuration.put( "issuer.google.aud", "https://xp.example.com" );
        configuration.put( "user.deployer.roles", "role:system.admin" );
        configuration.put( "user.deployer.trust.docs.issuer", "github" );
        configuration.put( "user.deployer.trust.docs.claims.repository_id", "89012346" );
        configuration.put( "user.deployer.trust.cloud-run.issuer", "google" );
        configuration.put( "user.deployer.trust.cloud-run.claims.sub", "112233445566778899" );

        final List<PrincipalKey> admin = List.of( PrincipalKey.from( "role:system.admin" ) );
        final Map<String, List<FederatedIssuer.Account>> byIssuer = new HashMap<>();
        parse( configuration ).forEach( issuer -> byIssuer.put( issuer.name(), issuer.accounts() ) );

        assertEquals( List.of( new FederatedIssuer.Account( "deployer", Map.of( "repository_id", "89012345", "environment", "production" ),
                                                            admin ),
                               new FederatedIssuer.Account( "deployer", Map.of( "repository_id", "89012346" ), admin ) ),
                      byIssuer.get( "github" ) );
        assertEquals( List.of( new FederatedIssuer.Account( "deployer", Map.of( "sub", "112233445566778899" ), admin ) ),
                      byIssuer.get( "google" ) );

    }

    @Test
    void an_account_with_a_trust_that_could_let_in_more_than_it_says_is_left_out_as_a_whole()
    {
        assertNoAccount( "user.deployer.trust.docs.issuer", "gitlab" );
        assertNoAccount( "user.deployer.trust.docs.issuer", "github" );
        assertNoAccount( "user.deployer.trust.docs.claims.aud", "https://xp.example.com" );
        assertNoAccount( "user.deployer.trust.docs.sub", "repo:acme/docs" );
        assertNoAccount( "user.deployer.trust.docs", "github" );
        assertNoAccount( "user.deployer.trust.do.cs.issuer", "github" );
        assertNoAccount( "user.deployer.trust.docs.roles", "role:system.admin" );
        assertNoAccount( "user.deployer.issuer", "github" );
        assertNoAccount( "user.deployer.claims.sub", "repo:acme/site" );
    }

    @Test
    void an_account_needs_something_a_token_must_carry()
    {
        final Map<String, String> configuration = github();
        configuration.keySet().removeIf( key -> key.contains( ".claims." ) );
        configuration.put( "user.deployer.roles", "role:system.admin" );

        assertTrue( accounts( configuration ).isEmpty() );
    }

    @Test
    void a_name_that_cannot_be_an_account_is_left_out()
    {
        for ( final String name : new String[]{"su", "anonymous", "Deployer", "-deployer"} )
        {
            final Map<String, String> configuration = github();
            configuration.put( "user." + name + ".trust.ci.issuer", "github" );
            configuration.put( "user." + name + ".trust.ci.claims.sub", "repo:acme/site" );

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
        configuration.put( "user.importer.trust.ci.issuer", "google" );
        configuration.put( "user.importer.trust.ci.claims.sub", "112233445566778899" );
        configuration.put( "user.reader.trust.ci.issuer", "github" );
        configuration.put( "user.reader.trust.ci.claims.iss", "https://token.actions.githubusercontent.com" );

        assertEquals( List.of( "github" ), parse( configuration ).stream().map( FederatedIssuer::name ).toList() );
        assertEquals( List.of( "deployer" ), accounts( configuration ) );
    }

    private static FederatedIssuer.Impersonation byAccount( final String header, final String claim, final String prefix,
                                                            final FederatedIssuer.Unknown unknown )
    {
        return new FederatedIssuer.Impersonation( header, claim, prefix, unknown, FederatedIssuer.Roles.ACCOUNT );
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
