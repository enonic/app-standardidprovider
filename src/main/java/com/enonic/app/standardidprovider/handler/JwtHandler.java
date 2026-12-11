package com.enonic.app.standardidprovider.handler;

import java.security.PublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import com.enonic.xp.web.vhost.VirtualHost;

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

        final Jwt decodedJwt = Jwt.parse( jwtToken );
        final List<FederatedIssuer> issuers = config.getServiceAccountIssuers()
            .stream()
            .filter( issuer -> issuer.iss().equals( decodedJwt.getIssuer() ) )
            .toList();
        if ( !issuers.isEmpty() )
        {
            return federatedLogin( issuers.stream()
                                       .filter( issuer -> issuer.tokenHeader() == null )
                                       .map( issuer -> new Presented( issuer, decodedJwt ) )
                                       .toList() );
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
        final List<Presented> presented = new ArrayList<>();
        for ( final FederatedIssuer issuer : config.getServiceAccountIssuers() )
        {
            final String token = issuer.tokenHeader() == null ? "" : header( issuer.tokenHeader() );
            if ( token.isEmpty() )
            {
                continue;
            }
            try
            {
                presented.add( new Presented( issuer, Jwt.parse( token ) ) );
            }
            catch ( IllegalArgumentException e )
            {
                LOG.warn( "Login by issuer [{}] refused: {}", issuer.name(), e.getMessage() );
            }
        }
        return federatedLogin( presented );
    }

    /**
     * The address of the mapping the request comes through, as a client names it: the origin, then the mapping's source
     * path unless that is the root. It is the {@code resource} XP's protected resource metadata names for the mapping.
     */
    private String selfAudience()
    {
        final PortalRequest request = requestSupplier.get();
        final String scheme = request.getScheme();
        final int port = request.getPort();
        final boolean defaultPort = port <= 0 || ( "https".equals( scheme ) ? port == 443 : "http".equals( scheme ) && port == 80 );
        final VirtualHost mapping = request.getVirtualHost();
        final String source = mapping == null || "/".equals( mapping.getSource() ) ? "" : mapping.getSource();
        return scheme + "://" + request.getHost() + ( defaultPort ? "" : ":" + port ) + source;
    }

    private record Presented(FederatedIssuer issuer, Jwt jwt)
    {
    }

    private record Found(FederatedIssuer issuer, FederatedIssuer.Account account, Jwt jwt)
    {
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

    /**
     * Logs in the one account the tokens are for. Two blocks of the configuration may name one issuer, so the account is
     * looked for under every issuer a token was presented to, and a request that is for two accounts is refused, be
     * they under one of them or two. Trusts of one account in one issuer that the token matches are that account once.
     */
    private boolean federatedLogin( final List<Presented> presented )
    {
        final Map<String, Found> byAccount = new LinkedHashMap<>();
        for ( final Presented token : presented )
        {
            final FederatedIssuer issuer = token.issuer();
            final Object result = accountOrRefusal( issuer, token.jwt() );
            if ( result instanceof List<?> accounts )
            {
                accounts.forEach( account -> {
                    final FederatedIssuer.Account one = (FederatedIssuer.Account) account;
                    byAccount.putIfAbsent( issuer.name() + "/" + one.name(), new Found( issuer, one, token.jwt() ) );
                } );
            }
            else if ( NO_ACCOUNT.equals( result ) && issuer.tokenHeader() != null )
            {
                LOG.debug( "Login by issuer [{}] refused: {}", issuer.name(), result );
            }
            else
            {
                LOG.warn( "Login by issuer [{}] refused: {}", issuer.name(), result );
            }
        }
        final List<Found> found = List.copyOf( byAccount.values() );
        if ( found.size() != 1 )
        {
            if ( !found.isEmpty() )
            {
                LOG.warn( "Login refused: the request is for more than one account, {}",
                          found.stream().map( one -> one.issuer().name() + "/" + one.account().name() ).toList() );
            }
            return false;
        }
        final Found one = found.getFirst();
        final String refusal = login( one.issuer(), one.account(), one.jwt() );
        if ( refusal != null )
        {
            LOG.warn( "Login by issuer [{}] refused: {}", one.issuer().name(), refusal );
        }
        return refusal == null;
    }

    /**
     * @return the accounts of the issuer the token is for, at least one, or why there is none, in words for the log
     */
    private Object accountOrRefusal( final FederatedIssuer issuer, final Jwt decodedJwt )
    {
        if ( decodedJwt.getKeyId() == null )
        {
            return "the token names no key";
        }
        final Optional<PublicKey> key = jwksServiceSupplier.get().getKey( issuer.jwks(), decodedJwt.getKeyId() );
        if ( key.isEmpty() )
        {
            return "the issuer publishes no key the token names";
        }
        final long leeway =
            standardProviderConfigServiceSupplier.get().getAutologinJwtAcceptLeewaySeconds( IdProviderKey.system().toString() );
        try
        {
            decodedJwt.verify( key.get(), Instant.now(), Math.max( leeway, 0 ) );
        }
        catch ( IllegalArgumentException e )
        {
            return e.getMessage();
        }
        if ( decodedJwt.getExpiresAt() == null )
        {
            return "the token does not expire";
        }
        if ( !issuer.iss().equals( decodedJwt.getIssuer() ) )
        {
            return "the token is not the issuer's";
        }
        // The address XP tells clients to ask a token for is this XP's, whichever mapping it names, so a token for it
        // is meant for this XP. Which mapping a user may enter is the mapping's to say.
        final String self = selfAudience();
        if ( decodedJwt.getAudience().stream().noneMatch( aud -> issuer.aud().contains( aud ) || aud.equals( self ) ) )
        {
            return "the token is for another audience";
        }

        final List<FederatedIssuer.Account> accounts =
            issuer.accounts().stream().filter( account -> matches( account, decodedJwt ) ).toList();
        return accounts.isEmpty() ? NO_ACCOUNT : accounts;
    }

    /**
     * @return null when the request is logged in, or why it is not, in words for the log
     */
    private String login( final FederatedIssuer issuer, final FederatedIssuer.Account account, final Jwt decodedJwt )
    {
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
        final boolean byClaim = impersonation != null && impersonation.claim() != null;
        final String named = impersonation == null
            ? ""
            : byClaim ? Objects.requireNonNullElse( decodedJwt.getScalar( impersonation.claim() ), "" ) : header( impersonation.header() );
        final AuthenticationInfo forUser = named.isEmpty()
            ? null
            : impersonate( own, namedKey( named, impersonation ), impersonation );
        if ( forUser == null && ( byClaim || !named.isEmpty() ) )
        {
            if ( impersonation.unknown() != FederatedIssuer.Unknown.SELF )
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
     * Whether the token carries every claim value the account gives. A claim that is a list or an
     * object matches nothing: its text is not a value the token names.
     */
    private static boolean matches( final FederatedIssuer.Account account, final Jwt decodedJwt )
    {
        return account.claims()
            .entrySet()
            .stream()
            .allMatch( entry -> entry.getValue().equals( decodedJwt.getScalar( entry.getKey() ) ) );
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
     * The login of the user a request names, with the roles and groups of the service account or the user's own, and
     * the account as the actor, so the audit log says who the call was for and who made it.
     *
     * @return null when the key is none of a user that can be logged in
     */
    private AuthenticationInfo impersonate( final AuthenticationInfo account, final PrincipalKey key,
                                            final FederatedIssuer.Impersonation impersonation )
    {
        final boolean recordless = impersonation.unknown() == FederatedIssuer.Unknown.TRANSIENT;
        if ( key == null || !key.isUser() || key.equals( PrincipalKey.ofSuperUser() ) || key.equals( PrincipalKey.ofAnonymous() ) )
        {
            return null;
        }
        final PrincipalKey accountKey = account.getUser().getKey();
        final User stored = findUser( key.toString() );
        final User user = stored != null || !recordless
            ? stored
            : User.create().key( key ).login( key.getId() ).displayName( key.getId() ).build();
        if ( user == null || user.isDisabled() )
        {
            return null;
        }
        final List<PrincipalKey> principals;
        if ( impersonation.roles() == FederatedIssuer.Roles.ACCOUNT )
        {
            principals = account.getPrincipals().stream().filter( principal -> principal.isRole() || principal.isGroup() ).toList();
        }
        else if ( stored == null )
        {
            principals = List.of( RoleKeys.AUTHENTICATED, RoleKeys.EVERYONE );
        }
        else
        {
            final AuthenticationInfo own = securityServiceSupplier.get()
                .authenticate( new VerifiedUsernameAuthToken( user.getKey().getIdProviderKey(), user.getLogin() ) );
            if ( !own.isAuthenticated() )
            {
                return null;
            }
            principals = own.getPrincipals().stream().filter( principal -> principal.isRole() || principal.isGroup() ).toList();
        }
        LOG.debug( "[{}] acts for [{}]", accountKey, user.getKey() );
        return AuthenticationInfo.create().user( user ).principals( principals ).actor( accountKey ).build();
    }

    /**
     * The key a request names a user by. A header holds the key in full. A claim may hold a bare login instead, such
     * as an email address, which is one of the {@code system} id provider, and so is what follows the prefix the
     * issuer's claim is to begin with: a value of another kind than the one expected names no one.
     */
    private static PrincipalKey namedKey( final String named, final FederatedIssuer.Impersonation impersonation )
    {
        try
        {
            final String prefix = impersonation.prefix();
            if ( prefix != null )
            {
                final String login = named.startsWith( prefix ) ? named.substring( prefix.length() ) : "";
                return login.isEmpty() ? null : PrincipalKey.ofUser( IdProviderKey.system(), login );
            }
            return impersonation.claim() != null && named.indexOf( ':' ) < 0
                ? PrincipalKey.ofUser( IdProviderKey.system(), named )
                : PrincipalKey.from( named );
        }
        catch ( IllegalArgumentException e )
        {
            return null;
        }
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
