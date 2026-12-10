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
 * @param createAccount whether a token creates the account it matches when there is no such user
 * @param roles    the roles its tokens give an account, or null when they give none
 */
public record FederatedIssuer(String name, String issuer, URI jwksUri, List<String> audience, String flow, List<Account> accounts,
                              boolean createAccount, Roles roles)
{
    public FederatedIssuer
    {
        audience = List.copyOf( audience );
        accounts = List.copyOf( accounts );
    }

    /**
     * A user of the id provider and what a token must carry to log in as it.
     *
     * @param name    the user's name
     * @param subject the {@code sub} the token must carry, or null when the claims alone tell
     * @param claims  claims the token must carry with these values
     */
    public record Account(String name, String subject, Map<String, String> claims)
    {
        public Account
        {
            claims = Map.copyOf( claims );
        }
    }

    /**
     * Roles a token gives the account it logs in, by the values of one of its claims.
     *
     * @param claim   the claim that is read: a name holding a colon is one name, any other is a dotted path
     * @param mapping the role each value gives
     * @param sync    whether an account loses a mapped role its token does not name
     */
    public record Roles(String claim, List<Mapping> mapping, boolean sync)
    {
        public Roles
        {
            mapping = List.copyOf( mapping );
        }
    }

    /**
     * A value of the roles claim and the role it gives.
     *
     * @param value the value
     * @param role  the role
     */
    public record Mapping(String value, PrincipalKey role)
    {
    }
}
