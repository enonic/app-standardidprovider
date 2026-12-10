package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.util.List;
import java.util.Map;

import com.enonic.xp.security.IdProviderKey;
import com.enonic.xp.security.PrincipalKey;

/**
 * An issuer other than XP whose tokens log in service accounts: a workload presents a token the issuer signed for it,
 * such as the one GitHub issues for a workflow run, and logs in as the account its claims match.
 *
 * @param name     the name the configuration gives the issuer
 * @param iss      the {@code iss} claim its tokens carry
 * @param jwksUri  where its signing keys are read
 * @param audience the audiences a token may be for
 * @param tokenHeader the header its tokens arrive in, or null when they arrive as a bearer token in {@code Authorization}
 * @param accounts the service accounts that name the issuer
 */
public record FederatedIssuer(String name, String iss, URI jwksUri, List<String> audience, String tokenHeader,
                              List<Account> accounts)
{
    public FederatedIssuer
    {
        audience = List.copyOf( audience );
        accounts = List.copyOf( accounts );
    }

    /**
     * A service account, what a token must carry to log in as it, and the roles it holds. The user is created on its
     * first token.
     *
     * @param name          the user's name
     * @param subject       the {@code sub} the token must carry, or null when the claims alone tell
     * @param claims        claims the token must carry with these values
     * @param roles         the roles the account is given
     * @param impersonation how the account names the user it acts for, or null when it acts for itself only
     */
    public record Account(String name, String subject, Map<String, String> claims, List<PrincipalKey> roles, Impersonation impersonation)
    {
        public Account
        {
            claims = Map.copyOf( claims );
            roles = List.copyOf( roles );
        }
    }

    /**
     * The leave of a service account to act for a user: a request names the user in a header, and is logged in as
     * that user with the account's authority and the account as the actor.
     *
     * @param header     the header that names the user
     * @param idProvider the id provider the user belongs to
     */
    public record Impersonation(String header, IdProviderKey idProvider)
    {
    }
}
