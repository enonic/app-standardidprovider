package com.enonic.app.standardidprovider.handler;

import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTDecodeException;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.auth0.jwt.interfaces.Verification;

import com.enonic.xp.context.Context;
import com.enonic.xp.context.ContextAccessor;
import com.enonic.xp.context.ContextBuilder;
import com.enonic.xp.data.PropertySet;
import com.enonic.xp.portal.PortalRequest;
import com.enonic.xp.script.bean.BeanContext;
import com.enonic.xp.script.bean.ScriptBean;
import com.enonic.xp.security.CreateUserParams;
import com.enonic.xp.security.IdProviderKey;
import com.enonic.xp.security.PrincipalKey;
import com.enonic.xp.security.PrincipalRelationship;
import com.enonic.xp.security.RoleKeys;
import com.enonic.xp.security.SecurityService;
import com.enonic.xp.security.User;
import com.enonic.xp.security.auth.AuthenticationInfo;
import com.enonic.xp.security.auth.VerifiedUsernameAuthToken;

public class JwtHandler
    implements ScriptBean
{
    private static final Logger LOG = LoggerFactory.getLogger( JwtHandler.class );

    private static final User SU_USER = User.create().key( PrincipalKey.ofSuperUser() ).displayName( "Super User" ).login( "su" ).build();

    private static final AuthenticationInfo AUTHENTICATION_INFO =
        AuthenticationInfo.create().principals( RoleKeys.ADMIN ).user( SU_USER ).build();

    /**
     * A refusal that is no warning where a proxy puts the token of everyone who passes it in a header: most are
     * users, who go on to log in as they would without it.
     */
    private static final String NO_ACCOUNT = "the token matches no account";

    private Supplier<SecurityService> securityServiceSupplier;

    private Supplier<JwtVerifierService> jwtVerifierServiceSupplier;

    private Supplier<StandardProviderConfigService> standardProviderConfigServiceSupplier;

    private Supplier<JwksService> jwksServiceSupplier;

    private Supplier<PortalRequest> requestSupplier;

    @Override
    public void initialize( final BeanContext beanContext )
    {
        this.securityServiceSupplier = beanContext.getService( SecurityService.class );
        this.jwtVerifierServiceSupplier = beanContext.getService( JwtVerifierService.class );
        this.standardProviderConfigServiceSupplier = beanContext.getService( StandardProviderConfigService.class );
        this.jwksServiceSupplier = beanContext.getService( JwksService.class );
        this.requestSupplier = beanContext.getBinding( PortalRequest.class );
    }

    /**
     * Logs in the service account a token is for: one the account signed with a key of its own, or one an issuer
     * the configuration names signed for a workload.
     *
     * @param jwtToken the bearer token of the request
     * @return whether the request is logged in
     */
    public boolean verifyAndLogin( final String jwtToken )
    {
        final StandardProviderConfigService config = standardProviderConfigServiceSupplier.get();
        if ( !config.isAutologinJwtEnabled( IdProviderKey.system().toString() ) )
        {
            return false;
        }

        final DecodedJWT decodedJwt = JWT.decode( jwtToken );
        final List<FederatedIssuer> issuers = config.getServiceAccountIssuers()
            .stream()
            .filter( issuer -> issuer.iss().equals( decodedJwt.getIssuer() ) )
            .toList();
        if ( !issuers.isEmpty() )
        {
            return issuers.stream()
                .filter( issuer -> issuer.tokenHeader() == null )
                .anyMatch( issuer -> federatedLogin( issuer, decodedJwt ) );
        }

        final String kid = Objects.requireNonNull( decodedJwt.getKeyId() );
        final String principalKey = Objects.requireNonNull( decodedJwt.getSubject() );
        final User user = findUser( principalKey );

        if ( user != null && IdProviderKey.system().equals( user.getKey().getIdProviderKey() ) && user.getProfile() != null &&
            user.getProfile().getSets( "publicKeys" ) != null )
        {
            for ( PropertySet propertySet : user.getProfile().getSets( "publicKeys" ) )
            {
                if ( Objects.equals( kid, propertySet.getString( "kid" ) ) )
                {
                    jwtVerifierServiceSupplier.get().verify( decodedJwt,
                                                             RSAKeyHelper.getPublicKey( propertySet.getString( "publicKey" ) ) );

                    final AuthenticationInfo authenticationInfo = authenticate( user );
                    if ( authenticationInfo.isAuthenticated() )
                    {
                        ContextAccessor.current().getLocalScope().setAttribute( authenticationInfo );
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Logs in the service account of a token that arrives in a header of its issuer's own, where a proxy on the way
     * keeps {@code Authorization} to itself.
     *
     * @return whether the request is logged in
     */
    public boolean verifyHeaderAndLogin()
    {
        final StandardProviderConfigService config = standardProviderConfigServiceSupplier.get();
        if ( !config.isAutologinJwtEnabled( IdProviderKey.system().toString() ) )
        {
            return false;
        }
        for ( final FederatedIssuer issuer : config.getServiceAccountIssuers() )
        {
            final String token = issuer.tokenHeader() == null ? "" : header( issuer.tokenHeader() );
            if ( token.isEmpty() )
            {
                continue;
            }
            try
            {
                if ( federatedLogin( issuer, JWT.decode( token ) ) )
                {
                    return true;
                }
            }
            catch ( JWTDecodeException e )
            {
                LOG.warn( "Login by issuer [{}] refused: {}", issuer.name(), e.getMessage() );
            }
        }
        return false;
    }

    private String header( final String name )
    {
        return requestSupplier.get()
            .getHeaders()
            .entrySet()
            .stream()
            .filter( header -> name.equalsIgnoreCase( header.getKey() ) )
            .map( Map.Entry::getValue )
            .filter( Objects::nonNull )
            .map( String::trim )
            .findFirst()
            .orElse( "" );
    }

    private boolean federatedLogin( final FederatedIssuer issuer, final DecodedJWT decodedJwt )
    {
        final String refusal = federatedRefusal( issuer, decodedJwt );
        if ( refusal != null )
        {
            if ( NO_ACCOUNT.equals( refusal ) && issuer.tokenHeader() != null )
            {
                LOG.debug( "Login by issuer [{}] refused: {}", issuer.name(), refusal );
            }
            else
            {
                LOG.warn( "Login by issuer [{}] refused: {}", issuer.name(), refusal );
            }
            return false;
        }
        return true;
    }

    private String federatedRefusal( final FederatedIssuer issuer, final DecodedJWT decodedJwt )
    {
        final String algorithmName = decodedJwt.getAlgorithm();
        if ( !( "RS256".equals( algorithmName ) || "ES256".equals( algorithmName ) ) || decodedJwt.getKeyId() == null )
        {
            return "the token is not signed with RS256 or ES256 by a key it names";
        }
        final Optional<PublicKey> key = jwksServiceSupplier.get().getKey( issuer.jwks(), decodedJwt.getKeyId() );
        if ( key.isEmpty() )
        {
            return "the issuer publishes no key the token names";
        }
        final Algorithm algorithm = algorithm( algorithmName, key.get() );
        if ( algorithm == null )
        {
            return "the key the token names does not sign with " + algorithmName;
        }

        final Verification verification = JWT.require( algorithm )
            .withIssuer( issuer.iss() )
            .withAnyOfAudience( issuer.aud().toArray( String[]::new ) )
            .withClaimPresence( "exp" );
        final long leeway =
            standardProviderConfigServiceSupplier.get().getAutologinJwtAcceptLeewaySeconds( IdProviderKey.system().toString() );
        if ( leeway > -1 )
        {
            verification.acceptLeeway( leeway );
        }
        try
        {
            verification.build().verify( decodedJwt );
        }
        catch ( JWTVerificationException e )
        {
            return e.getMessage();
        }

        final List<FederatedIssuer.Account> accounts =
            issuer.accounts().stream().filter( account -> matches( account, decodedJwt ) ).toList();
        if ( accounts.size() != 1 )
        {
            return accounts.isEmpty() ? NO_ACCOUNT : "the token matches more than one account";
        }

        final FederatedIssuer.Account account = accounts.getFirst();
        final PrincipalKey userKey = PrincipalKey.ofUser( IdProviderKey.system(), account.name() );
        final User user = createContext().callWith( () -> supplyUser( userKey ) );
        final Set<PrincipalKey> added = createContext().callWith( () -> giveRoles( userKey, account.roles() ) );
        final AuthenticationInfo authenticationInfo = authenticate( user );
        if ( !authenticationInfo.isAuthenticated() )
        {
            return "[" + userKey + "] cannot log in";
        }
        final AuthenticationInfo own = withRoles( authenticationInfo, added );
        final FederatedIssuer.Impersonation impersonation = issuer.impersonation();
        final String named = impersonation == null ? "" : header( impersonation.header() );
        final AuthenticationInfo forUser = named.isEmpty() ? null : impersonate( own, named );
        if ( forUser == null && !named.isEmpty() )
        {
            if ( impersonation.refuseUnknown() )
            {
                return "[" + userKey + "] names [" + named + "], who is no user that can be logged in";
            }
            LOG.info( "[{}] names [{}], who is no user that can be logged in, and acts for itself", userKey, named );
        }
        ContextAccessor.current().getLocalScope().setAttribute( forUser == null ? own : forUser );
        LOG.debug( "Login by issuer [{}] as [{}]", issuer.name(), userKey );
        return null;
    }

    /**
     * The algorithm a token names, with the key it names, when the key is of the algorithm's kind: a token cannot
     * have a key read as one of another kind.
     */
    private static Algorithm algorithm( final String name, final PublicKey key )
    {
        if ( "RS256".equals( name ) && key instanceof RSAPublicKey rsaKey )
        {
            return Algorithm.RSA256( rsaKey );
        }
        if ( "ES256".equals( name ) && key instanceof ECPublicKey ecKey && ecKey.getParams().getCurve().getField().getFieldSize() == 256 )
        {
            return Algorithm.ECDSA256( ecKey );
        }
        return null;
    }

    /**
     * Whether the token carries every claim value the account gives. A claim that is a list or an
     * object matches nothing: its text is not a value the token names.
     */
    private static boolean matches( final FederatedIssuer.Account account, final DecodedJWT decodedJwt )
    {
        return account.claims().entrySet().stream().allMatch( entry -> {
            final Claim claim = decodedJwt.getClaim( entry.getKey() );
            final Object value = claim.isMissing() || claim.isNull() ? null : claim.as( Object.class );
            return ( value instanceof String || value instanceof Number || value instanceof Boolean ) &&
                entry.getValue().equals( String.valueOf( value ) );
        } );
    }

    private User supplyUser( final PrincipalKey userKey )
    {
        final User existing = findUser( userKey.toString() );
        if ( existing != null )
        {
            return existing;
        }
        LOG.info( "Creating service account [{}]", userKey );
        try
        {
            return securityServiceSupplier.get()
                .createUser( CreateUserParams.create().userKey( userKey ).displayName( userKey.getId() ).login( userKey.getId() ).build() );
        }
        catch ( RuntimeException e )
        {
            final User created = findUser( userKey.toString() );
            if ( created == null )
            {
                throw e;
            }
            return created;
        }
    }

    /**
     * Gives the account the roles the configuration lists for it and it does not hold. A role that cannot be given is
     * logged and skipped.
     *
     * @return the roles given now
     */
    private Set<PrincipalKey> giveRoles( final PrincipalKey userKey, final List<PrincipalKey> roles )
    {
        final Set<PrincipalKey> added = new LinkedHashSet<>();
        if ( roles.isEmpty() )
        {
            return added;
        }
        final Set<PrincipalKey> current = securityServiceSupplier.get().getMemberships( userKey ).getSet();
        for ( final PrincipalKey role : roles )
        {
            if ( !current.contains( role ) && giveRole( role, userKey ) )
            {
                added.add( role );
            }
        }
        return added;
    }

    private boolean giveRole( final PrincipalKey role, final PrincipalKey userKey )
    {
        try
        {
            securityServiceSupplier.get().addRelationship( PrincipalRelationship.from( role ).to( userKey ) );
            LOG.info( "Added [{}] to [{}]", userKey, role );
            return true;
        }
        catch ( RuntimeException e )
        {
            LOG.warn( "Could not add [{}] to [{}]: {}", userKey, role, e.getMessage() );
            return false;
        }
    }

    /**
     * The login with the roles this request gave: memberships are read from an index that may not show them yet.
     */
    private static AuthenticationInfo withRoles( final AuthenticationInfo info, final Set<PrincipalKey> added )
    {
        if ( added.isEmpty() )
        {
            return info;
        }
        final Set<PrincipalKey> principals = new LinkedHashSet<>( info.getPrincipals().getSet() );
        principals.addAll( added );
        return AuthenticationInfo.create().user( info.getUser() ).principals( principals ).build();
    }

    /**
     * The login of the user a request names, with the authority of the service account and the account as the actor,
     * so the audit log says who the call was for and who made it.
     *
     * @return null when the name is no key of a user that can be logged in
     */
    private AuthenticationInfo impersonate( final AuthenticationInfo account, final String named )
    {
        final PrincipalKey accountKey = account.getUser().getKey();
        final User user = namedUser( named );
        if ( user == null || user.isDisabled() )
        {
            return null;
        }
        LOG.debug( "[{}] acts for [{}]", accountKey, user.getKey() );
        return AuthenticationInfo.create()
            .user( user )
            .principals( account.getPrincipals().stream().filter( key -> key.isRole() || key.isGroup() ).toList() )
            .actor( accountKey )
            .build();
    }

    private User namedUser( final String userKey )
    {
        final PrincipalKey key;
        try
        {
            key = PrincipalKey.from( userKey );
        }
        catch ( IllegalArgumentException e )
        {
            return null;
        }
        final boolean reserved = key.equals( PrincipalKey.ofSuperUser() ) || key.equals( PrincipalKey.ofAnonymous() );
        return key.isUser() && !reserved ? findUser( key.toString() ) : null;
    }

    private User findUser( String userKey )
    {
        return createContext().callWith(
            () -> securityServiceSupplier.get()
                .getPrincipal( PrincipalKey.from( userKey ) )
                .filter( User.class::isInstance )
                .map( User.class::cast )
                .orElse( null ) );
    }

    private AuthenticationInfo authenticate( final User serviceAccount )
    {
        VerifiedUsernameAuthToken authenticationToken = new VerifiedUsernameAuthToken(IdProviderKey.system(), serviceAccount.getLogin());

        return securityServiceSupplier.get().authenticate( authenticationToken );
    }

    private static Context createContext()
    {
        return ContextBuilder.create().authInfo( AUTHENTICATION_INFO ).build();
    }
}
