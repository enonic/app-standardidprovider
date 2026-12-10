package com.enonic.app.standardidprovider.handler;

import java.util.List;
import java.util.Map;

import com.enonic.xp.security.PrincipalKey;

/**
 * An issuer other than XP whose tokens log in service accounts: a workload presents a token the issuer signed for it,
 * such as the one GitHub issues for a workflow run, and logs in as the account its claims match.
 *
 * @param name     the name the configuration gives the issuer
 * @param iss      the {@code iss} claim its tokens carry
 * @param jwks     where its signing keys are read
 * @param aud      the audiences a token may be for
 * @param tokenHeader the header its tokens arrive in, or null when they arrive as a bearer token in {@code Authorization}
 * @param impersonateHeader the header in which a request of one of its accounts names the user it acts for, by the
 *                          user's key, or null when its accounts act for themselves only
 * @param accounts the service accounts that name the issuer
 */
public record FederatedIssuer(String name, String iss, JwksSource jwks, List<String> aud, String tokenHeader, String impersonateHeader,
                              List<Account> accounts)
{
    public FederatedIssuer
    {
        aud = List.copyOf( aud );
        accounts = List.copyOf( accounts );
    }

    /**
     * A service account, what a token must carry to log in as it, and the roles it holds. The user is created on its
     * first token.
     *
     * @param name          the user's name
     * @param sub           the {@code sub} the token must carry, or null when the claims alone tell
     * @param claims        claims the token must carry with these values
     * @param roles         the roles the account is given
     */
    public record Account(String name, String sub, Map<String, String> claims, List<PrincipalKey> roles)
    {
        public Account
        {
            claims = Map.copyOf( claims );
            roles = List.copyOf( roles );
        }
    }
}
