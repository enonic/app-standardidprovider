# Enonic XP - Standard ID Provider

[![Codacy Badge](https://api.codacy.com/project/badge/Grade/237105894f2b4e33a50d20da3cb86a91)](https://www.codacy.com/app/enonic/app-standardidprovider?utm_source=github.com&amp;utm_medium=referral&amp;utm_content=enonic/app-standardidprovider&amp;utm_campaign=Badge_Grade)


Standard Id provider for Enonic XP Admin

## Default OAuth consent page

XP shows this app's consent page, for device login and the authorization code flow, to the users of
any id provider whose app has no consent page of its own, when the vhost also maps the `system` id
provider. To map `system` for that page alone, give it this app's `consent` flow and nothing else:

```properties
mapping.example.idProvider.oidc = default
mapping.example.idProvider.oidc.flows = login,logout,device,code
mapping.example.idProvider.system = enabled
mapping.example.idProvider.system.flows = consent
```

The page's assets are served under `/_/idprovider/system/` whatever the flows, while `system`'s login,
autologin (service accounts) and logout stay off on that vhost.

## Service account login by a token of an external issuer

A service account is a user of the `system` id provider. It logs in with a token it signs with its own
key, or with a token signed by an issuer listed in `com.enonic.xp.app.standardidprovider.cfg`, such as
the OpenID Connect token of a GitHub Actions job. No key is stored for an account that logs in by an
issuer's token.

```properties
idprovider.system.autologin.jwt.issuer.github.issuer = https://token.actions.githubusercontent.com
idprovider.system.autologin.jwt.issuer.github.jwksUri = https://token.actions.githubusercontent.com/.well-known/jwks
idprovider.system.autologin.jwt.issuer.github.audience = https://xp.example.com
idprovider.system.autologin.jwt.issuer.github.account.deployer.claims.repository_id = 89012345
idprovider.system.autologin.jwt.issuer.github.account.deployer.claims.environment = production
idprovider.system.autologin.jwt.issuer.github.account.reader.subject = repo:acme/docs:ref:refs/heads/main
```

`github` names the entry and takes letters, digits, `_` and `-`.

| Setting | Value |
|---|---|
| `issuer` | The `iss` claim of the tokens. A token with this issuer is checked by this entry alone. |
| `jwksUri` | The `https` address of the issuer's keys. Keys are kept for an hour and read again, at most once a minute, when a token names a key that is not among them. |
| `audience` | The `aud` claim a token must carry. Several values are separated by commas, and one of them is enough. |
| `flow` | Optional. The entry then applies only on a vhost whose `system` id provider mapping lists this flow. |
| `account.<login>.subject` | The `sub` claim of the tokens that log in the user `user:system:<login>`. |
| `account.<login>.claims.<claim>` | A claim such a token must carry with this value. |

A token logs in when it is signed with RS256 by one of the issuer's keys, carries the issuer, an
audience and an expiry time that has not passed, and matches every condition of exactly one account.
A token that matches two accounts is refused. Claim values are compared as text, and a claim that
holds a list or an object matches nothing. The user must exist, and `su` and `anonymous` cannot be
logged in this way. `idprovider.system.autologin.jwt.acceptLeewaySeconds` applies to these tokens,
`maxLifetimeSeconds` does not.

An entry with a missing or invalid setting is ignored as a whole, with a warning in the log. Each
account needs a `subject` or a claim, and the claims `sub`, `iss`, `aud`, `exp`, `nbf`, `iat` and `jti`
are not accepted under `claims`.

A GitHub Actions job asks for a token with the audience and sends it as a bearer token:

```yaml
permissions:
  id-token: write
steps:
  - run: |
      TOKEN=$(curl -sS -H "Authorization: Bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \
        "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=https://xp.example.com" | jq -r .value)
      curl -sS -H "Authorization: Bearer $TOKEN" https://xp.example.com/api/...
```

Prefer `repository_id` and `repository_owner_id` to names in conditions: a deleted repository's name
can be taken by someone else, its id cannot.
