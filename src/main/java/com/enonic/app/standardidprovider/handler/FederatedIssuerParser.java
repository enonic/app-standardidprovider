package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.enonic.xp.security.PrincipalKey;
import com.enonic.xp.security.RoleKeys;

/**
 * Reads the issuers of service account tokens, and the service accounts that name them, from the configuration. An
 * issuer or an account that could let in more than it says is left out as a whole, with a warning, so a mistake in one
 * never widens another. An account whose issuer is left out is left out with it.
 */
final class FederatedIssuerParser
{
    private static final Logger LOG = LoggerFactory.getLogger( FederatedIssuerParser.class );

    private static final String ISSUER = "issuer.";

    private static final String USER = "user.";

    private static final String TRUST = "trust.";

    private static final Pattern NAME = Pattern.compile( "[A-Za-z0-9_-]+" );

    private static final Pattern ACCOUNT_NAME = Pattern.compile( "[a-z0-9][a-z0-9_-]*" );

    private static final Pattern HEADER_NAME = Pattern.compile( "[A-Za-z0-9-]+" );

    private static final Set<String> RESERVED_ACCOUNTS = Set.of( "su", "anonymous" );

    /**
     * Claims every token of an issuer carries, or its holder picks: as a condition they tell no workload from another.
     */
    private static final Set<String> UNIDENTIFYING_CLAIMS = Set.of( "iss", "aud", "exp", "nbf", "iat", "jti" );

    private static final Set<String> ISSUER_SETTINGS =
        Set.of( "iss", "jwksUri", "caCertPath", "bearerTokenPath", "aud", "audSelf", "tokenHeader", "impersonate.header",
                "impersonate.claim", "impersonate.prefix", "impersonate.unknown", "impersonate.roles" );

    private static final Map<String, FederatedIssuer.Unknown> UNKNOWN =
        Map.of( "refuse", FederatedIssuer.Unknown.REFUSE, "self", FederatedIssuer.Unknown.SELF, "transient",
                FederatedIssuer.Unknown.TRANSIENT );

    private static final Map<String, FederatedIssuer.Roles> ROLES =
        Map.of( "account", FederatedIssuer.Roles.ACCOUNT, "user", FederatedIssuer.Roles.USER );

    private static final Set<PrincipalKey> UNGRANTABLE_ROLES = Set.of( RoleKeys.EVERYONE, RoleKeys.AUTHENTICATED );

    private FederatedIssuerParser()
    {
    }

    /**
     * @param configuration the properties of the configuration, among them ones of the framework's own that hold no
     *                      text, such as the number of the component
     */
    static List<FederatedIssuer> parse( final Map<String, ?> configuration )
    {
        final Map<String, FederatedIssuer> issuers = new TreeMap<>();
        blocks( configuration, ISSUER ).forEach( ( name, properties ) -> {
            try
            {
                issuers.put( name, issuer( name, properties ) );
            }
            catch ( IllegalArgumentException e )
            {
                LOG.warn( "Issuer [{}] is ignored: {}", name, e.getMessage() );
            }
        } );

        final Map<String, List<FederatedIssuer.Account>> accounts = new TreeMap<>();
        blocks( configuration, USER ).forEach( ( name, properties ) -> {
            try
            {
                final Map<Trust, FederatedIssuer.Account> trusts = trusts( name, properties );
                trusts.keySet()
                    .forEach( trust -> check( issuers.containsKey( trust.issuer() ), "there is no issuer [" + trust.issuer() + "]" ) );
                trusts.forEach(
                    ( trust, account ) -> accounts.computeIfAbsent( trust.issuer(), key -> new ArrayList<>() ).add( account ) );
            }
            catch ( IllegalArgumentException e )
            {
                LOG.warn( "User [{}] is ignored: {}", name, e.getMessage() );
            }
        } );

        return issuers.values()
            .stream()
            .map( issuer -> new FederatedIssuer( issuer.name(), issuer.iss(), issuer.jwks(), issuer.aud(), issuer.audSelf(),
                                                 issuer.tokenHeader(),
                                                 issuer.impersonation(),
                                                 accounts.getOrDefault( issuer.name(), List.of() ) ) )
            .toList();
    }

    private static Map<String, Map<String, String>> blocks( final Map<String, ?> configuration, final String prefix )
    {
        final Map<String, Map<String, String>> blocks = new TreeMap<>();
        for ( final Map.Entry<String, ?> entry : configuration.entrySet() )
        {
            final String key = entry.getKey();
            if ( key == null || !key.startsWith( prefix ) )
            {
                continue;
            }
            final String rest = key.substring( prefix.length() );
            final int dot = rest.indexOf( '.' );
            if ( dot > 0 && entry.getValue() != null )
            {
                blocks.computeIfAbsent( rest.substring( 0, dot ), name -> new TreeMap<>() )
                    .put( rest.substring( dot + 1 ), entry.getValue().toString().trim() );
            }
        }
        return blocks;
    }

    private static FederatedIssuer issuer( final String name, final Map<String, String> properties )
    {
        check( NAME.matcher( name ).matches(), "its name holds other than letters, digits, dashes and underscores" );
        properties.keySet().forEach( key -> check( ISSUER_SETTINGS.contains( key ), "[" + key + "] is not a setting" ) );

        final String iss = required( properties, "iss" );
        final URI jwksUri = httpsUri( required( properties, "jwksUri" ) );
        final JwksSource jwks = new JwksSource( jwksUri, path( properties, "caCertPath" ), path( properties, "bearerTokenPath" ) );
        final List<String> aud =
            Stream.of( properties.getOrDefault( "aud", "" ).split( "," ) ).map( String::trim ).filter( value -> !value.isEmpty() ).toList();
        final String self = properties.get( "audSelf" );
        check( self == null || "true".equals( self ) || "false".equals( self ), "audSelf is neither true nor false" );
        final boolean audSelf = "true".equals( self );
        check( !aud.isEmpty() || audSelf, "aud is not set and audSelf is not true" );

        final String header = properties.get( "tokenHeader" );
        final String tokenHeader = "authorization".equalsIgnoreCase( header ) ? null : header;
        check( tokenHeader == null || HEADER_NAME.matcher( tokenHeader ).matches(), "[" + tokenHeader + "] cannot be the tokenHeader" );

        final String impersonateHeader = properties.get( "impersonate.header" );
        check( impersonateHeader == null || isOwnHeader( impersonateHeader ) && !impersonateHeader.equalsIgnoreCase( tokenHeader ),
               "[" + impersonateHeader + "] cannot be the impersonate.header" );

        final String impersonateClaim = properties.get( "impersonate.claim" );
        check( impersonateClaim == null || !impersonateClaim.isEmpty() && !UNIDENTIFYING_CLAIMS.contains( impersonateClaim ),
               "[" + impersonateClaim + "] cannot be the impersonate.claim" );
        check( impersonateClaim == null || impersonateHeader == null, "both impersonate.header and impersonate.claim are set" );

        final String prefix = properties.get( "impersonate.prefix" );
        check( prefix == null || impersonateClaim != null, "impersonate.prefix is set without an impersonate.claim" );
        check( prefix == null || !prefix.isEmpty(), "impersonate.prefix is empty" );

        final boolean impersonates = impersonateHeader != null || impersonateClaim != null;
        final String unknown = properties.get( "impersonate.unknown" );
        check( unknown == null || impersonates, "impersonate.unknown is set without an impersonate.header or impersonate.claim" );
        check( unknown == null || UNKNOWN.containsKey( unknown ), "impersonate.unknown is none of refuse, self and transient" );
        final FederatedIssuer.Unknown whenUnknown = unknown == null ? FederatedIssuer.Unknown.REFUSE : UNKNOWN.get( unknown );
        final String roles = properties.get( "impersonate.roles" );
        check( roles == null || impersonates, "impersonate.roles is set without an impersonate.header or impersonate.claim" );
        check( roles == null || ROLES.containsKey( roles ), "impersonate.roles is neither account nor user" );
        final FederatedIssuer.Roles whose = roles == null ? FederatedIssuer.Roles.ACCOUNT : ROLES.get( roles );
        final FederatedIssuer.Impersonation impersonation =
            impersonates ? new FederatedIssuer.Impersonation( impersonateHeader, impersonateClaim, prefix, whenUnknown, whose ) : null;

        return new FederatedIssuer( name, iss, jwks, aud, audSelf, tokenHeader, impersonation, List.of() );
    }

    /**
     * A trust of a user: its own name and the name of its issuer.
     */
    private record Trust(String name, String issuer)
    {
    }

    /**
     * The trusts of a user, each {@code trust.<name>} of its block as an account of its issuer. The roles are the
     * user's, whichever trust logs it in.
     */
    private static Map<Trust, FederatedIssuer.Account> trusts( final String name, final Map<String, String> properties )
    {
        check( ACCOUNT_NAME.matcher( name ).matches() && !RESERVED_ACCOUNTS.contains( name ), "its name cannot be an account" );

        final Map<String, Map<String, String>> trusts = new TreeMap<>();
        properties.forEach( ( key, value ) -> {
            check( !value.isEmpty(), "[" + key + "] is empty" );
            if ( key.startsWith( TRUST ) )
            {
                final String rest = key.substring( TRUST.length() );
                final int dot = rest.indexOf( '.' );
                check( dot > 0, "[" + key + "] is not a setting" );
                final String trust = rest.substring( 0, dot );
                check( NAME.matcher( trust ).matches(), "trust [" + trust + "] holds other than letters, digits, dashes and underscores" );
                trusts.computeIfAbsent( trust, any -> new TreeMap<>() ).put( rest.substring( dot + 1 ), value );
            }
            else
            {
                check( "roles".equals( key ), "[" + key + "] is not a setting" );
            }
        } );
        check( !trusts.isEmpty(), "it has no trust" );

        final List<PrincipalKey> roles = properties.containsKey( "roles" ) ? Stream.of( properties.get( "roles" ).split( "," ) )
            .map( String::trim )
            .map( FederatedIssuerParser::role )
            .toList() : List.of();

        final Map<Trust, FederatedIssuer.Account> accounts = new LinkedHashMap<>();
        trusts.forEach( ( trust, settings ) -> {
            final String where = "trust [" + trust + "]: ";
            final Map<String, String> claims = new TreeMap<>();
            settings.forEach( ( key, value ) -> {
                if ( key.startsWith( "claims." ) )
                {
                    final String claim = key.substring( "claims.".length() );
                    check( !claim.isEmpty() && !UNIDENTIFYING_CLAIMS.contains( claim ),
                           where + "claim [" + claim + "] does not tell one workload from another" );
                    claims.put( claim, value );
                }
                else
                {
                    check( "issuer".equals( key ), where + "[" + key + "] is not a setting" );
                }
            } );
            final String issuer = settings.get( "issuer" );
            check( issuer != null, where + "issuer is not set" );
            check( !claims.isEmpty(), where + "it says nothing a token must carry" );
            accounts.put( new Trust( trust, issuer ), new FederatedIssuer.Account( name, claims, roles ) );
        } );
        return accounts;
    }

    private static boolean isOwnHeader( final String header )
    {
        return HEADER_NAME.matcher( header ).matches() && !"authorization".equalsIgnoreCase( header );
    }

    private static PrincipalKey role( final String value )
    {
        PrincipalKey key = null;
        try
        {
            key = PrincipalKey.from( value );
        }
        catch ( IllegalArgumentException e )
        {
            LOG.debug( "Not a principal key [{}]", value );
        }
        check( key != null && key.isRole() && !UNGRANTABLE_ROLES.contains( key ), "[" + value + "] is not a role an account can be given" );
        return key;
    }

    private static String required( final Map<String, String> properties, final String key )
    {
        final String value = properties.get( key );
        check( value != null && !value.isEmpty(), key + " is not set" );
        return value;
    }

    private static Path path( final Map<String, String> properties, final String key )
    {
        final String value = properties.get( key );
        if ( value == null )
        {
            return null;
        }
        Path path = null;
        try
        {
            path = Path.of( value );
        }
        catch ( InvalidPathException e )
        {
            LOG.debug( "Not a path [{}]", value );
        }
        check( path != null && path.isAbsolute(), key + " is not the full path of a file" );
        return path;
    }

    private static URI httpsUri( final String value )
    {
        try
        {
            final URI uri = new URI( value );
            check( "https".equalsIgnoreCase( uri.getScheme() ) && uri.getHost() != null && uri.getUserInfo() == null,
                   "jwksUri is not an https URL" );
            return uri;
        }
        catch ( URISyntaxException e )
        {
            throw new IllegalArgumentException( "jwksUri is not an https URL" );
        }
    }

    private static void check( final boolean condition, final String message )
    {
        if ( !condition )
        {
            throw new IllegalArgumentException( message );
        }
    }
}
