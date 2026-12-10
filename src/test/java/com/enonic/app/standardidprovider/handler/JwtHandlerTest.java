package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import com.auth0.jwt.interfaces.DecodedJWT;

import com.enonic.xp.data.PropertySet;
import com.enonic.xp.data.PropertyTree;
import com.enonic.xp.portal.PortalRequest;
import com.enonic.xp.portal.PortalRequestAccessor;
import com.enonic.xp.script.ScriptValue;
import com.enonic.xp.security.IdProvider;
import com.enonic.xp.security.IdProviderKey;
import com.enonic.xp.security.Principal;
import com.enonic.xp.security.PrincipalKey;
import com.enonic.xp.context.ContextAccessor;
import com.enonic.xp.security.RoleKeys;
import com.enonic.xp.security.PrincipalRelationship;
import com.enonic.xp.security.PrincipalKeys;
import com.enonic.xp.security.CreateUserParams;
import com.enonic.xp.security.SecurityService;
import com.enonic.xp.security.User;
import com.enonic.xp.security.auth.AuthenticationInfo;
import com.enonic.xp.security.auth.AuthenticationToken;
import com.enonic.xp.security.auth.VerifiedUsernameAuthToken;
import com.enonic.xp.testing.ScriptTestSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

public class JwtHandlerTest
    extends ScriptTestSupport
{
    private static final String ISSUER = "https://token.actions.githubusercontent.com";

    private static final String JWKS_URI = "https://token.actions.githubusercontent.com/.well-known/jwks";

    private static final String AUDIENCE = "https://xp.example.com";

    private static final String GITHUB = "serviceAccount.github.";

    private final Map<String, String> configurations = new HashMap<>();

    private StandardProviderConfigServiceImpl standardProviderConfig;

    private SecurityService securityService;

    private JwksService jwksService;

    @Override
    protected void initialize()
        throws Exception
    {
        super.initialize();

        securityService = Mockito.mock( SecurityService.class );

        this.standardProviderConfig = new StandardProviderConfigServiceImpl();
        this.standardProviderConfig.activate( configurations );

        DecodedJWT decodedJWT = Mockito.mock( DecodedJWT.class );

        JwtVerifierService jwtVerifierService = Mockito.mock( JwtVerifierService.class );
        Mockito.when( jwtVerifierService.verify( Mockito.any(), Mockito.any() ) ).thenReturn( decodedJWT );

        addService( SecurityService.class, securityService );
        addService( StandardProviderConfigService.class, standardProviderConfig );
        addService( JwtVerifierService.class, jwtVerifierService );

        jwksService = Mockito.mock( JwksService.class );
        Mockito.when( jwksService.getKey( Mockito.any(), Mockito.any() ) ).thenReturn( Optional.empty() );
        Mockito.when( jwksService.getKey( URI.create( JWKS_URI ), TestHelper.KID ) )
            .thenReturn( Optional.of( RSAKeyHelper.getPublicKey( TestHelper.ENCODED_PUBLIC_KEY ) ) );
        addService( JwksService.class, jwksService );

        PropertyTree profile = new PropertyTree();
        PropertySet publicKeySet = profile.newSet();
        publicKeySet.setString( "kid", TestHelper.KID );
        publicKeySet.setString( "publicKey", TestHelper.ENCODED_PUBLIC_KEY );

        profile.addSet( "publicKeys", publicKeySet );

        User user = User.create().key( PrincipalKey.from( "user:system:username" ) ).displayName( "Username" ).login( "username" ).email(
            "username@enonic.com" ).profile( profile ).build();

        Mockito.<Optional<? extends Principal>>when( securityService.getPrincipal( Mockito.any( PrincipalKey.class ) ) ).thenReturn(
            Optional.of( user ) );

        Mockito.when( securityService.authenticate( Mockito.any( AuthenticationToken.class ) ) ).thenReturn(
            AuthenticationInfo.create().user( user ).build() );
    }

    @BeforeEach
    public void setUp()
    {
        PortalRequest portalRequest = Mockito.mock( PortalRequest.class );
        Mockito.when( portalRequest.getIdProvider() ).thenReturn( IdProvider.create().key( IdProviderKey.system() ).build() );
        PortalRequestAccessor.set( portalRequest );
    }

    @Test
    public void testAutoLogin()
        throws Exception
    {
        Clock clock = Clock.fixed( Instant.now(), ZoneId.of( "UTC" ) );
        ScriptValue result = runFunction( "/test/autologin-test.js", "autoLogin", TestHelper.generateJwtToken( 10, clock ) );
        assertTrue( result.getValue( Boolean.class ) );

        ArgumentCaptor<VerifiedUsernameAuthToken> captor = ArgumentCaptor.forClass( VerifiedUsernameAuthToken.class );
        verify( securityService ).authenticate( captor.capture() );

        VerifiedUsernameAuthToken capturedParams = captor.getValue();

        assertEquals( "username", capturedParams.getUsername() );
        assertEquals( IdProviderKey.system(), capturedParams.getIdProvider() );
    }

    @Test
    public void testAutoLoginDisabled()
        throws Exception
    {
        this.configurations.put( "idprovider.system.autologin.jwt.enabled", "false" );
        this.standardProviderConfig.activate( configurations );

        Clock clock = Clock.fixed( Instant.now(), ZoneId.of( "UTC" ) );
        ScriptValue result = runFunction( "/test/autologin-test.js", "autoLogin", TestHelper.generateJwtToken( 10, clock ) );
        assertFalse( result.getValue( Boolean.class ) );
    }

    private void trustGithub()
    {
        configurations.put( GITHUB + "issuer", ISSUER );
        configurations.put( GITHUB + "jwksUri", JWKS_URI );
        configurations.put( GITHUB + "audience", AUDIENCE );
        configurations.put( GITHUB + "account.deployer.claims.repository_id", "89012345" );
        configurations.put( GITHUB + "account.deployer.claims.environment", "production" );
        configurations.put( GITHUB + "account.reader.subject", "repo:acme/docs:ref:refs/heads/main" );
        standardProviderConfig.activate( configurations );

        for ( final String name : new String[]{"deployer", "reader"} )
        {
            final PrincipalKey key = PrincipalKey.from( "user:system:" + name );
            final User account = User.create().key( key ).displayName( name ).login( name ).build();
            Mockito.<Optional<? extends Principal>>when( securityService.getPrincipal( key ) ).thenReturn( Optional.of( account ) );
        }
    }

    private static Map<String, Object> production()
    {
        return Map.of( "repository_id", "89012345", "environment", "production", "repository", "acme/site" );
    }

    private boolean login( final String token )
    {
        return runFunction( "/test/autologin-test.js", "autoLogin", token ).getValue( Boolean.class );
    }

    private String loggedInAs()
    {
        final ArgumentCaptor<VerifiedUsernameAuthToken> captor = ArgumentCaptor.forClass( VerifiedUsernameAuthToken.class );
        verify( securityService ).authenticate( captor.capture() );
        assertEquals( IdProviderKey.system(), captor.getValue().getIdProvider() );
        return captor.getValue().getUsername();
    }

    @Test
    public void testIssuerTokenLogsInTheAccountItsClaimsMatch()
        throws Exception
    {
        trustGithub();

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site:environment:production", production(), 300 ) ) );
        assertEquals( "deployer", loggedInAs() );
    }

    @Test
    public void testIssuerTokenLogsInTheAccountItsSubjectMatches()
        throws Exception
    {
        trustGithub();

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/docs:ref:refs/heads/main", Map.of(), 300 ) ) );
        assertEquals( "reader", loggedInAs() );
    }

    @Test
    public void testIssuerTokenLivesLongerThanAnAccountsOwn()
        throws Exception
    {
        trustGithub();

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 3600 ) ),
                    "the 30 seconds an account's own token may live do not apply" );
    }

    @Test
    public void testIssuerTokenForAnotherAudienceIsRefused()
        throws Exception
    {
        trustGithub();

        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, "https://other.example.com", "repo:acme/site", production(), 300 ) ) );
        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testIssuerTokenThatMatchesNoAccountIsRefused()
        throws Exception
    {
        trustGithub();

        final Map<String, Object> staging = Map.of( "repository_id", "89012345", "environment", "staging" );
        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", staging, 300 ) ) );

        final Map<String, Object> listed = Map.of( "repository_id", List.of( "89012345" ), "environment", "production" );
        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", listed, 300 ) ), "a list is no value" );

        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testIssuerTokenThatMatchesTwoAccountsIsRefused()
        throws Exception
    {
        trustGithub();

        assertFalse(
            login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/docs:ref:refs/heads/main", production(), 300 ) ) );
        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testIssuerTokenComparesANumberAsText()
        throws Exception
    {
        trustGithub();

        final Map<String, Object> numeric = Map.of( "repository_id", 89012345, "environment", "production" );
        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", numeric, 300 ) ) );
    }

    @Test
    public void testExpiredIssuerTokenIsRefused()
        throws Exception
    {
        trustGithub();

        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), -60 ) ) );
        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testIssuerTokenSignedByAKeyTheIssuerDoesNotPublishIsRefused()
        throws Exception
    {
        trustGithub();
        Mockito.when( jwksService.getKey( URI.create( JWKS_URI ), TestHelper.KID ) ).thenReturn( Optional.empty() );

        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 ) ) );
        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testIssuerTokenForAUserThatDoesNotExistIsRefused()
        throws Exception
    {
        trustGithub();
        Mockito.<Optional<? extends Principal>>when( securityService.getPrincipal( PrincipalKey.from( "user:system:deployer" ) ) )
            .thenReturn( Optional.empty() );

        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 ) ) );
        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testIssuerWithAFlowLogsInOnlyWhereTheVhostListsIt()
        throws Exception
    {
        configurations.put( GITHUB + "flow", "github" );
        trustGithub();
        final String token = TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 );

        assertFalse( login( token ), "a vhost that lists no flows" );
        assertFalse( runFunction( "/test/autologin-test.js", "autoLoginWithFlows", token, "autologin" ).getValue( Boolean.class ) );
        verify( securityService, never() ).authenticate( Mockito.any() );

        assertTrue( runFunction( "/test/autologin-test.js", "autoLoginWithFlows", token, "autologin,github" ).getValue( Boolean.class ) );
    }

    @Test
    public void testATokenOfATrustedIssuerIsNotTakenForAnAccountsOwn()
        throws Exception
    {
        trustGithub();

        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, "https://other.example.com", "user:system:username", Map.of(), 10 ) ),
                     "its subject names a user with that key id, but its issuer decides how it is checked" );
        verify( securityService, never() ).authenticate( Mockito.any() );
    }

    @Test
    public void testAnAccountsOwnTokenStillLogsInNextToTrustedIssuers()
        throws Exception
    {
        trustGithub();

        assertTrue( login( TestHelper.generateJwtToken( 10, Clock.fixed( Instant.now(), ZoneId.of( "UTC" ) ) ) ) );
        assertEquals( "username", loggedInAs() );
    }

    private static final PrincipalKey DEPLOYER = PrincipalKey.from( "user:system:deployer" );

    private static final PrincipalKey CONTENT_MANAGER = PrincipalKey.from( "role:cms.cm.app" );

    private void noDeployer()
    {
        Mockito.<Optional<? extends Principal>>when( securityService.getPrincipal( DEPLOYER ) ).thenReturn( Optional.empty() );
    }

    private void mapRoles()
    {
        configurations.put( GITHUB + "roles.claim", "repository" );
        configurations.put( GITHUB + "roles.mapping.0.value", "acme/site" );
        configurations.put( GITHUB + "roles.mapping.0.role", "role:system.admin" );
        configurations.put( GITHUB + "roles.mapping.1.value", "acme/docs" );
        configurations.put( GITHUB + "roles.mapping.1.role", CONTENT_MANAGER.toString() );
    }

    @Test
    public void testIssuerTokenCreatesTheAccountWhenAsked()
        throws Exception
    {
        configurations.put( GITHUB + "createAccount", "true" );
        trustGithub();
        noDeployer();
        Mockito.when( securityService.createUser( Mockito.any() ) )
            .thenReturn( User.create().key( DEPLOYER ).displayName( "deployer" ).login( "deployer" ).build() );

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 ) ) );

        final ArgumentCaptor<CreateUserParams> captor = ArgumentCaptor.forClass( CreateUserParams.class );
        verify( securityService ).createUser( captor.capture() );
        assertEquals( DEPLOYER, captor.getValue().getKey() );
        assertEquals( "deployer", captor.getValue().getLogin() );
        assertNull( captor.getValue().getPassword() );
        assertEquals( "deployer", loggedInAs() );
    }

    @Test
    public void testIssuerTokenThatMatchesNoAccountCreatesNone()
        throws Exception
    {
        configurations.put( GITHUB + "createAccount", "true" );
        trustGithub();
        noDeployer();

        final Map<String, Object> staging = Map.of( "repository_id", "89012345", "environment", "staging" );
        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", staging, 300 ) ) );
        assertFalse( login( TestHelper.generateIssuerToken( ISSUER, "https://other.example.com", "repo:acme/site", production(), 300 ) ) );

        verify( securityService, never() ).createUser( Mockito.any() );
    }

    @Test
    public void testIssuerTokenGivesTheAccountTheRolesItsClaimNames()
        throws Exception
    {
        mapRoles();
        trustGithub();
        Mockito.when( securityService.getMemberships( DEPLOYER ) ).thenReturn( PrincipalKeys.from( CONTENT_MANAGER ) );

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 ) ) );

        verify( securityService ).addRelationship( PrincipalRelationship.from( RoleKeys.ADMIN ).to( DEPLOYER ) );
        verify( securityService, never() ).removeRelationship( Mockito.any() );
        final AuthenticationInfo info = ContextAccessor.current().getLocalScope().getAttribute( AuthenticationInfo.class );
        assertTrue( info.hasRole( RoleKeys.ADMIN ), "the login holds a role given by this very request" );
    }

    @Test
    public void testIssuerTokenTakesAMappedRoleItDoesNotNameOnlyWhenSyncing()
        throws Exception
    {
        mapRoles();
        configurations.put( GITHUB + "roles.syncMode", "sync" );
        trustGithub();
        Mockito.when( securityService.getMemberships( DEPLOYER ) )
            .thenReturn( PrincipalKeys.from( RoleKeys.ADMIN, CONTENT_MANAGER, PrincipalKey.from( "role:custom" ) ) );

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 ) ) );

        verify( securityService ).removeRelationship( PrincipalRelationship.from( CONTENT_MANAGER ).to( DEPLOYER ) );
        verify( securityService, never() ).removeRelationship( PrincipalRelationship.from( PrincipalKey.from( "role:custom" ) ).to( DEPLOYER ) );
        verify( securityService, never() ).addRelationship( Mockito.any() );
    }

    @Test
    public void testARoleThatCannotBeGivenDoesNotStopTheLogin()
        throws Exception
    {
        mapRoles();
        trustGithub();
        Mockito.when( securityService.getMemberships( DEPLOYER ) ).thenReturn( PrincipalKeys.empty() );
        Mockito.doThrow( new IllegalArgumentException( "no such role" ) ).when( securityService ).addRelationship( Mockito.any() );

        assertTrue( login( TestHelper.generateIssuerToken( ISSUER, AUDIENCE, "repo:acme/site", production(), 300 ) ) );
        final AuthenticationInfo info = ContextAccessor.current().getLocalScope().getAttribute( AuthenticationInfo.class );
        assertFalse( info.hasRole( RoleKeys.ADMIN ) );
    }
}
