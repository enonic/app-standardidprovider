package com.enonic.app.standardidprovider.handler;

import java.security.interfaces.RSAPublicKey;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.auth0.jwt.interfaces.Verification;

import com.enonic.xp.context.Context;
import com.enonic.xp.context.ContextAccessor;
import com.enonic.xp.context.ContextBuilder;
import com.enonic.xp.data.PropertySet;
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

    private Supplier<SecurityService> securityServiceSupplier;

    private Supplier<JwtVerifierService> jwtVerifierServiceSupplier;

    private Supplier<StandardProviderConfigService> standardProviderConfigServiceSupplier;

    private Supplier<JwksService> jwksServiceSupplier;

    @Override
    public void initialize( final BeanContext beanContext )
    {
        this.securityServiceSupplier = beanContext.getService( SecurityService.class );
        this.jwtVerifierServiceSupplier = beanContext.getService( JwtVerifierService.class );
        this.standardProviderConfigServiceSupplier = beanContext.getService( StandardProviderConfigService.class );
        this.jwksServiceSupplier = beanContext.getService( JwksService.class );
    }

    /**
     * Logs in the service account a token is for: one the account signed with a key of its own, or one an issuer
     * the configuration names signed for a workload.
     *
     * @param jwtToken the bearer token of the request
     * @param flows    the flows the virtual host lists for the id provider, empty when it lists none
     * @return whether the request is logged in
     */
    public boolean verifyAndLogin( final String jwtToken, final List<String> flows )
    {
        final StandardProviderConfigService config = standardProviderConfigServiceSupplier.get();
        if ( !config.isAutologinJwtEnabled( IdProviderKey.system().toString() ) )
        {
            return false;
        }

        final DecodedJWT decodedJwt = JWT.decode( jwtToken );
        final List<FederatedIssuer> issuers = config.getServiceAccountIssuers()
            .stream()
            .filter( issuer -> issuer.issuer().equals( decodedJwt.getIssuer() ) )
            .toList();
        if ( !issuers.isEmpty() )
        {
            return issuers.stream()
                .filter( issuer -> issuer.flow() == null || flows.contains( issuer.flow() ) )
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

    private boolean federatedLogin( final FederatedIssuer issuer, final DecodedJWT decodedJwt )
    {
        final String refusal = federatedRefusal( issuer, decodedJwt );
        if ( refusal != null )
        {
            LOG.warn( "Login by issuer [{}] refused: {}", issuer.name(), refusal );
            return false;
        }
        return true;
    }

    private String federatedRefusal( final FederatedIssuer issuer, final DecodedJWT decodedJwt )
    {
        if ( !"RS256".equals( decodedJwt.getAlgorithm() ) || decodedJwt.getKeyId() == null )
        {
            return "the token is not signed with RS256 by a key it names";
        }
        final Optional<RSAPublicKey> key = jwksServiceSupplier.get().getKey( issuer.jwksUri(), decodedJwt.getKeyId() );
        if ( key.isEmpty() )
        {
            return "the issuer publishes no key the token names";
        }

        final Verification verification = JWT.require( Algorithm.RSA256( key.get() ) )
            .withIssuer( issuer.issuer() )
            .withAnyOfAudience( issuer.audience().toArray( String[]::new ) )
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
            return accounts.isEmpty() ? "the token matches no account" : "the token matches more than one account";
        }

        final PrincipalKey userKey = PrincipalKey.ofUser( IdProviderKey.system(), accounts.getFirst().name() );
        final User user = createContext().callWith( () -> supplyUser( userKey, issuer.createAccount() ) );
        if ( user == null )
        {
            return "[" + userKey + "] does not exist";
        }
        final Set<PrincipalKey> added = new HashSet<>();
        final Set<PrincipalKey> removed = new HashSet<>();
        if ( issuer.roles() != null )
        {
            createContext().runWith( () -> applyRoles( userKey, issuer.roles(), decodedJwt, added, removed ) );
        }
        final AuthenticationInfo authenticationInfo = authenticate( user );
        if ( !authenticationInfo.isAuthenticated() )
        {
            return "[" + userKey + "] cannot log in";
        }
        ContextAccessor.current().getLocalScope().setAttribute( withRoles( authenticationInfo, added, removed ) );
        LOG.debug( "Login by issuer [{}] as [{}]", issuer.name(), userKey );
        return null;
    }

    /**
     * Whether the token carries the subject and every claim value the account gives. A claim that is a list or an
     * object matches nothing: its text is not a value the token names.
     */
    private static boolean matches( final FederatedIssuer.Account account, final DecodedJWT decodedJwt )
    {
        if ( account.subject() != null && !account.subject().equals( decodedJwt.getSubject() ) )
        {
            return false;
        }
        return account.claims().entrySet().stream().allMatch( entry -> {
            final Claim claim = decodedJwt.getClaim( entry.getKey() );
            final Object value = claim.isMissing() || claim.isNull() ? null : claim.as( Object.class );
            return ( value instanceof String || value instanceof Number || value instanceof Boolean ) &&
                entry.getValue().equals( String.valueOf( value ) );
        } );
    }

    private User supplyUser( final PrincipalKey userKey, final boolean create )
    {
        final User existing = findUser( userKey.toString() );
        if ( existing != null || !create )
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
     * Gives the account every mapped role its token names and, when syncing, takes every mapped role the token does
     * not name. Roles outside the mapping are left as they are. A role that cannot be changed is logged and skipped.
     */
    private void applyRoles( final PrincipalKey userKey, final FederatedIssuer.Roles roles, final DecodedJWT decodedJwt,
                             final Set<PrincipalKey> added, final Set<PrincipalKey> removed )
    {
        final SecurityService securityService = securityServiceSupplier.get();
        final List<String> values = claimValues( decodedJwt, roles.claim() );
        final Set<PrincipalKey> desired = roles.mapping()
            .stream()
            .filter( mapping -> values.contains( mapping.value() ) )
            .map( FederatedIssuer.Mapping::role )
            .collect( Collectors.toSet() );
        final Set<PrincipalKey> current = securityService.getMemberships( userKey ).getSet();

        for ( final PrincipalKey role : desired )
        {
            if ( !current.contains( role ) && changeMembership( role, userKey, true ) )
            {
                added.add( role );
            }
        }
        if ( roles.sync() )
        {
            for ( final FederatedIssuer.Mapping mapping : roles.mapping() )
            {
                final PrincipalKey role = mapping.role();
                if ( current.contains( role ) && !desired.contains( role ) && !removed.contains( role ) &&
                    changeMembership( role, userKey, false ) )
                {
                    removed.add( role );
                }
            }
        }
    }

    private boolean changeMembership( final PrincipalKey role, final PrincipalKey userKey, final boolean add )
    {
        final PrincipalRelationship relationship = PrincipalRelationship.from( role ).to( userKey );
        try
        {
            if ( add )
            {
                securityServiceSupplier.get().addRelationship( relationship );
            }
            else
            {
                securityServiceSupplier.get().removeRelationship( relationship );
            }
            LOG.info( "{} [{}] {} [{}]", add ? "Added" : "Removed", userKey, add ? "to" : "from", role );
            return true;
        }
        catch ( RuntimeException e )
        {
            LOG.warn( "Could not {} [{}] {} [{}]: {}", add ? "add" : "remove", userKey, add ? "to" : "from", role, e.getMessage() );
            return false;
        }
    }

    /**
     * The login with the roles this request changed: memberships are read from an index that may not show them yet.
     */
    private static AuthenticationInfo withRoles( final AuthenticationInfo info, final Set<PrincipalKey> added,
                                                 final Set<PrincipalKey> removed )
    {
        if ( added.isEmpty() && removed.isEmpty() )
        {
            return info;
        }
        final Set<PrincipalKey> principals = new LinkedHashSet<>( info.getPrincipals().getSet() );
        principals.removeAll( removed );
        principals.addAll( added );
        return AuthenticationInfo.create().user( info.getUser() ).principals( principals ).build();
    }

    /**
     * The text values of a claim. A name holding a colon is one name, any other is a dotted path into the claims.
     */
    private static List<String> claimValues( final DecodedJWT decodedJwt, final String path )
    {
        final String[] keys = path.contains( ":" ) ? new String[]{path} : path.split( "\\." );
        final Claim claim = decodedJwt.getClaim( keys[0] );
        Object value = claim.isMissing() || claim.isNull() ? null : claim.as( Object.class );
        for ( int i = 1; i < keys.length; i++ )
        {
            value = value instanceof Map<?, ?> map ? map.get( keys[i] ) : null;
        }
        if ( value instanceof String text )
        {
            return List.of( text );
        }
        return value instanceof List<?> list ? list.stream().filter( String.class::isInstance ).map( String.class::cast ).toList() : List.of();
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
