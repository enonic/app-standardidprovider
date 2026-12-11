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
 * @param aud      the audiences a token may be for, besides the mapping's own when {@code audSelf}
 * @param audSelf  whether a token may be for the address of the mapping the request comes through: its origin and the
 *                 mapping's source path
 * @param tokenHeader the header its tokens arrive in, or null when they arrive as a bearer token in {@code Authorization}
 * @param impersonation how a request of one of its accounts names a user to act for, or null when its accounts act
 *                 for themselves only
 * @param accounts the service accounts that name the issuer
 */
public record FederatedIssuer(String name, String iss, JwksSource jwks, List<String> aud, boolean audSelf, String tokenHeader,
                              Impersonation impersonation, List<Account> accounts)
{
    public FederatedIssuer
    {
        aud = List.copyOf( aud );
        accounts = List.copyOf( accounts );
    }

    /**
     * One trust of a service account in the issuer: what a token must carry to log in as it, and the roles the account
     * holds. An account may have several trusts, in one issuer or several, each an account of its own here. The user is
     * created on its first token.
     *
     * @param name          the user's name
     * @param claims        claims the token must carry with these values
     * @param roles         the roles the account is given
     */
    public record Account(String name, Map<String, String> claims, List<PrincipalKey> roles)
    {
        public Account
        {
            claims = Map.copyOf( claims );
            roles = List.copyOf( roles );
        }
    }

    /**
     * The leave of an issuer's accounts to act for a user: a request names the user, by key in a header or in a claim
     * of its token, and is logged in as that user with the account as the actor.
     *
     * @param header  the header that names the user, or null when a claim does
     * @param claim   the claim that names the user, or null when a header does
     * @param prefix  what the claim's value begins with before the login, or null when the value is a key or a login
     * @param unknown what becomes of a request that names no user with a record
     * @param roles   whose roles and groups the user is logged in with
     */
    public record Impersonation(String header, String claim, String prefix, Unknown unknown, Roles roles)
    {
    }

    /**
     * Whose roles and groups a user a request names is logged in with.
     */
    public enum Roles
    {
        /**
         * The account's: the user acts with the account's authority.
         */
        ACCOUNT,
        /**
         * The user's own: the account only says who the request is for. A user without a record has none.
         */
        USER
    }

    /**
     * What becomes of a request that names a user without a record.
     */
    public enum Unknown
    {
        /**
         * The request is not logged in.
         */
        REFUSE,
        /**
         * The account acts for itself.
         */
        SELF,
        /**
         * The request is logged in as the named user, who gets no record.
         */
        TRANSIENT
    }
}
