package com.enonic.app.standardidprovider.handler;

import java.net.URI;
import java.util.List;
import java.util.Map;

import com.enonic.xp.security.PrincipalKey;

/**
 * An issuer other than XP whose tokens log in service accounts: a workload presents a token the issuer signed for it,
 * such as the one GitHub issues for a workflow run, and logs in as the account its claims match.
 *
 * @param name     the name the configuration gives the entry
 * @param issuer   the {@code iss} its tokens carry
 * @param jwksUri  where its signing keys are read
 * @param audience the audiences a token may be for
 * @param flow     the flow a virtual host must list for the entry to apply there, or null when it applies wherever autologin does
 * @param accounts the accounts its tokens may log in
 */
public record FederatedIssuer(String name, String issuer, URI jwksUri, List<String> audience, String flow, List<Account> accounts)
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
     * @param name    the user's name
     * @param subject the {@code sub} the token must carry, or null when the claims alone tell
     * @param claims  claims the token must carry with these values
     * @param roles   the roles the account is given
     */
    public record Account(String name, String subject, Map<String, String> claims, List<PrincipalKey> roles)
    {
        public Account
        {
            claims = Map.copyOf( claims );
            roles = List.copyOf( roles );
        }
    }
}
