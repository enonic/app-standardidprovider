package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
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
 * Reads the issuers of service account tokens from the configuration. An entry that could let in more than it says is left
 * out as a whole, with a warning, so a mistake in one never widens another.
 */
final class FederatedIssuerParser
{
    private static final Logger LOG = LoggerFactory.getLogger( FederatedIssuerParser.class );

    private static final Pattern NAME = Pattern.compile( "[A-Za-z0-9_-]+" );

    private static final Pattern ACCOUNT_NAME = Pattern.compile( "[a-z0-9][a-z0-9_-]*" );

    private static final Set<String> RESERVED_ACCOUNTS = Set.of( "su", "anonymous" );

    /**
     * Claims every token of an issuer carries, or its holder picks: as a condition they tell no workload from another.
     */
    private static final Set<String> UNIDENTIFYING_CLAIMS = Set.of( "sub", "iss", "aud", "exp", "nbf", "iat", "jti" );

    private static final Set<String> SETTINGS = Set.of( "issuer", "jwksUri", "audience", "flow", "createAccount" );

    private static final Set<PrincipalKey> UNGRANTABLE_ROLES = Set.of( RoleKeys.EVERYONE, RoleKeys.AUTHENTICATED );

    private FederatedIssuerParser()
    {
    }

    static List<FederatedIssuer> parse( final Map<String, String> configuration, final String prefix )
    {
        final Map<String, Map<String, String>> entries = new TreeMap<>();
        configuration.forEach( ( key, value ) -> {
            if ( key.startsWith( prefix ) )
            {
                final String rest = key.substring( prefix.length() );
                final int dot = rest.indexOf( '.' );
                if ( dot > 0 && value != null )
                {
                    entries.computeIfAbsent( rest.substring( 0, dot ), name -> new TreeMap<>() )
                        .put( rest.substring( dot + 1 ), value.trim() );
                }
            }
        } );

        final List<FederatedIssuer> issuers = new ArrayList<>();
        entries.forEach( ( name, properties ) -> {
            try
            {
                issuers.add( issuer( name, properties ) );
            }
            catch ( IllegalArgumentException e )
            {
                LOG.warn( "Issuer [{}{}] is ignored: {}", prefix, name, e.getMessage() );
            }
        } );
        return List.copyOf( issuers );
    }

    private static FederatedIssuer issuer( final String name, final Map<String, String> properties )
    {
        check( NAME.matcher( name ).matches(), "its name holds other than letters, digits, dashes and underscores" );

        final String issuer = required( properties, "issuer" );
        final URI jwksUri = httpsUri( required( properties, "jwksUri" ) );
        final List<String> audience =
            Stream.of( required( properties, "audience" ).split( "," ) ).map( String::trim ).filter( value -> !value.isEmpty() ).toList();
        check( !audience.isEmpty(), "audience is empty" );
        final String flow = properties.get( "flow" );
        check( flow == null || NAME.matcher( flow ).matches(), "flow holds other than letters, digits, dashes and underscores" );

        final String createAccount = properties.getOrDefault( "createAccount", "false" );
        check( Set.of( "true", "false" ).contains( createAccount ), "createAccount is neither true nor false" );

        final Map<String, String> subjects = new TreeMap<>();
        final Map<String, Map<String, String>> claims = new TreeMap<>();
        properties.forEach( ( key, value ) -> {
            if ( !key.startsWith( "account." ) )
            {
                check( SETTINGS.contains( key ) || key.startsWith( "roles." ), "[" + key + "] is not a setting" );
                return;
            }
            final String[] parts = key.substring( "account.".length() ).split( "\\.", 3 );
            check( !value.isEmpty(), "[" + key + "] is empty" );
            if ( parts.length == 2 && "subject".equals( parts[1] ) )
            {
                subjects.put( parts[0], value );
            }
            else if ( parts.length == 3 && "claims".equals( parts[1] ) )
            {
                check( !UNIDENTIFYING_CLAIMS.contains( parts[2] ),
                       "claim [" + parts[2] + "] of account [" + parts[0] + "] does not tell one workload from another" );
                claims.computeIfAbsent( parts[0], account -> new TreeMap<>() ).put( parts[2], value );
            }
            else
            {
                throw new IllegalArgumentException( "[" + key + "] is not a setting" );
            }
        } );

        final List<FederatedIssuer.Account> accounts = Stream.concat( subjects.keySet().stream(), claims.keySet().stream() )
            .distinct()
            .sorted()
            .map( account -> {
                check( ACCOUNT_NAME.matcher( account ).matches() && !RESERVED_ACCOUNTS.contains( account ),
                       "[" + account + "] cannot be an account" );
                return new FederatedIssuer.Account( account, subjects.get( account ), claims.getOrDefault( account, Map.of() ) );
            } )
            .toList();
        check( !accounts.isEmpty(), "it names no account" );

        return new FederatedIssuer( name, issuer, jwksUri, audience, flow, accounts, Boolean.parseBoolean( createAccount ),
                                    roles( properties ) );
    }

    private static FederatedIssuer.Roles roles( final Map<String, String> properties )
    {
        final Map<String, String> values = new TreeMap<>();
        final Map<String, String> roles = new TreeMap<>();
        String claim = null;
        String syncMode = "add";
        for ( final Map.Entry<String, String> property : properties.entrySet() )
        {
            final String key = property.getKey();
            if ( !key.startsWith( "roles." ) )
            {
                continue;
            }
            final String value = property.getValue();
            check( !value.isEmpty(), "[" + key + "] is empty" );
            final String[] parts = key.substring( "roles.".length() ).split( "\\." );
            if ( parts.length == 1 && "claim".equals( parts[0] ) )
            {
                claim = value;
            }
            else if ( parts.length == 1 && "syncMode".equals( parts[0] ) )
            {
                syncMode = value;
            }
            else if ( parts.length == 3 && "mapping".equals( parts[0] ) && "value".equals( parts[2] ) )
            {
                values.put( parts[1], value );
            }
            else if ( parts.length == 3 && "mapping".equals( parts[0] ) && "role".equals( parts[2] ) )
            {
                roles.put( parts[1], value );
            }
            else
            {
                throw new IllegalArgumentException( "[" + key + "] is not a setting" );
            }
        }
        if ( claim == null && values.isEmpty() && roles.isEmpty() && !properties.containsKey( "roles.syncMode" ) )
        {
            return null;
        }
        check( claim != null, "roles.claim is not set" );
        check( Set.of( "add", "sync" ).contains( syncMode ), "roles.syncMode is neither add nor sync" );
        check( !values.isEmpty() && values.keySet().equals( roles.keySet() ), "a roles.mapping lacks its value or its role" );

        final List<FederatedIssuer.Mapping> mapping =
            values.entrySet().stream().map( entry -> new FederatedIssuer.Mapping( entry.getValue(), role( roles.get( entry.getKey() ) ) ) ).toList();
        return new FederatedIssuer.Roles( claim, mapping, "sync".equals( syncMode ) );
    }

    private static PrincipalKey role( final String value )
    {
        try
        {
            final PrincipalKey key = PrincipalKey.from( value );
            check( key.isRole() && !UNGRANTABLE_ROLES.contains( key ), "[" + value + "] is not a role an account can be given" );
            return key;
        }
        catch ( IllegalArgumentException e )
        {
            throw new IllegalArgumentException( "[" + value + "] is not a role an account can be given" );
        }
    }

    private static String required( final Map<String, String> properties, final String key )
    {
        final String value = properties.get( key );
        check( value != null && !value.isEmpty(), key + " is not set" );
        return value;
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
