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
issuer's token: the configuration lists the issuers and the accounts, and each account is created on
its first token.

```properties
# GitHub Actions as an issuer. Only tokens asked for this XP, by its address as the audience, are accepted.
issuer.github.iss = https://token.actions.githubusercontent.com
issuer.github.jwksUri = https://token.actions.githubusercontent.com/.well-known/jwks
issuer.github.aud = https://xp.example.com

# An administrator for the jobs of one repository that run in its "production" environment.
# The repository is named by its id, which no other repository can ever get.
user.deployer.trust.site.issuer = github
user.deployer.trust.site.claims.repository_id = 89012345
user.deployer.trust.site.claims.environment = production
user.deployer.roles = role:system.admin

# A user without roles of its own for the jobs of another repository that run on its main branch.
user.reader.trust.main.issuer = github
user.reader.trust.main.claims.repository_id = 89012399
user.reader.trust.main.claims.ref = refs/heads/main
```

Name a repository by `repository_id`, and an owner by `repository_owner_id`, not by name: a deleted or
renamed repository's name can be taken by someone else, its id cannot. The `sub` claim of GitHub holds
the name, so a condition on `claims.sub` alone has that weakness.

### Issuers

`github` names the issuer and takes letters, digits, `_` and `-`.

| Setting | Value |
|---|---|
| `iss` | The `iss` claim of the tokens, exactly as they carry it. A token with this issuer is checked as this issuer's alone. |
| `jwksUri` | The `https` address of the issuer's keys. Keys are kept for an hour and read again, at most once a minute, when a token names a key that is not among them. |
| `caCertPath` | Optional. The full path of a file of certificates, in PEM, that sign the certificate of `jwksUri`, for an address whose certificate is not one any client trusts. Only these are then trusted for it. |
| `bearerTokenPath` | Optional. The full path of a file of the token `jwksUri` is read with, for an address that does not answer just anyone. The file is read each time the keys are. |
| `impersonate.header` | Optional. The issuer's accounts may then act for a user, named by key in that header. |
| `impersonate.claim` | Optional, instead of `impersonate.header`. A request is then for the user this claim of the token names. |
| `impersonate.prefix` | Optional, with `impersonate.claim`. What the claim's value begins with before the login, such as `accounts.google.com:`. A value that begins otherwise names no one. |
| `impersonate.unknown` | Optional, with either of the two. What becomes of a request that names a user without a record. `refuse`, the default: it is not logged in. `self`: the account acts for itself. `transient`: it is logged in as the named user, who gets no record. |
| `impersonate.roles` | Optional, with either of the two. Whose roles and groups the named user is logged in with. `account`, the default: the account's, as below. `user`: the user's own, so the account only says who the request is for; a user without a record then has none. |
| `aud` | The `aud` claim a token must carry. Several values are separated by commas, and one of them is enough. Optional when `audSelf` is `true`. |
| `audSelf` | Optional, `false` by default. With `true`, a token may also be for the address the request comes to: the origin of the request and the source path of its mapping, such as `https://deploy.example.com` or `https://example.com/admin`. That is the `resource` XP's protected resource metadata names. Such a token logs in through that mapping only, for an issuer whose audience the workload chooses, such as GitHub Actions or Google Cloud Run. Use `aud` for an issuer that sets the audience itself. |
| `tokenHeader` | Optional, `Authorization` by default, where the token is a bearer token. Another header is for a proxy on the way that keeps `Authorization` to itself: the issuer's tokens are then read from that header alone, as the bare token. A token there that matches no account is logged at debug level only, as a proxy may put one on every user's request. |

### Users

A `user` block lists an account. `deployer` is the login of the user, `user:system:deployer`. `su` and
`anonymous` cannot be listed.

| Setting | Value |
|---|---|
| `trust.<name>.issuer` | The name of an issuer whose tokens log the account in. `<name>` names the trust and takes letters, digits, `_` and `-`. An account needs at least one trust. |
| `trust.<name>.claims.<claim>` | A claim a token of that issuer must carry with this value, `claims.sub` for its subject. A trust needs at least one. |
| `roles` | Optional. The roles the account is given, separated by commas, such as `role:system.admin`, whichever of its trusts logs it in. |

```properties
# One deployer for the jobs of two repositories and for a Cloud Run service.
user.deployer.roles = role:system.admin
user.deployer.trust.site.issuer = github
user.deployer.trust.site.claims.repository_id = 89012345
user.deployer.trust.docs.issuer = github
user.deployer.trust.docs.claims.repository_id = 89012346
user.deployer.trust.run.issuer = google
user.deployer.trust.run.claims.sub = 112233445566778899
```

A token logs in when it is signed with RS256 or ES256 by one of the issuer's keys, carries the issuer, an
audience and an expiry time that has not passed, and matches every condition of exactly one of the
issuer's accounts. A token that matches two accounts is refused, also when they are under two blocks of
one issuer. A token that matches two trusts of one account in one issuer logs that account in. Claim values are compared as text,
and a claim that holds a list or an object matches nothing. The claims `iss`, `aud`, `exp`,
`nbf`, `iat` and `jti` are not accepted under `claims`.
`idprovider.system.autologin.jwt.acceptLeewaySeconds` applies to these tokens, `maxLifetimeSeconds`
does not.

An account is created with its login as display name, without a password or an email, and is shown
in Users. On every login it is given the listed roles it does not hold. Roles are only ever given: one
taken off the list stays on the account until it is removed in Users. A role that cannot be given, one
that does not exist for example, is logged and the login goes on without it.

An issuer or an account with a missing or invalid setting is ignored as a whole, with a warning in
the log. An account whose issuer is ignored or not defined is ignored too, and so is an account with
one trust that is invalid or names such an issuer.

### Acting for a user

```properties
# An issuer of its own for the one service that acts for users, so that no other account gets the leave.
# Here the service runs in a Kubernetes cluster, whose keys are read with the files the cluster mounts.
issuer.cluster.iss = https://kubernetes.default.svc.cluster.local
issuer.cluster.jwksUri = https://kubernetes.default.svc/openid/v1/jwks
issuer.cluster.caCertPath = /var/run/secrets/kubernetes.io/serviceaccount/ca.crt
issuer.cluster.bearerTokenPath = /var/run/secrets/kubernetes.io/serviceaccount/token
issuer.cluster.aud = https://xp.example.com
issuer.cluster.impersonate.header = X-On-Behalf-Of

# The service, by the name the cluster gives its service account.
user.console.trust.cluster.issuer = cluster
user.console.trust.cluster.claims.sub = system:serviceaccount:console:console-api
user.console.roles = role:system.admin
```

A request of `console`, an account of that issuer, with `X-On-Behalf-Of: user:myidp:alice` is
logged in as that user, with the roles and groups of `console` and none of her own, and `console`
recorded as the actor. With `impersonate.roles = user` she has her own roles and groups instead, and none of `console`'s, so the audit log says who the call was for and who made it. The user may belong to any id provider. When the header
is absent, the account acts for itself. When it holds no key of a user who can log in, the request
is not logged in, unless `impersonate.unknown = self`: the account then acts for itself. `su` and `anonymous`
are never acted for, and the header cannot be `Authorization` or the `tokenHeader`. Every account of
the issuer has the leave: accounts that should not have it belong to an issuer without the header.

With `impersonate.unknown = transient`, a user key without a record is logged in all the same, with the
part after the last `:` as login and display name. Nothing is stored: the user is not shown in Users
and cannot be given roles of their own, while the audit log and what the user creates carry the key.
A disabled user is refused whatever the setting.

#### The user in the token

```properties
# Google's Identity-Aware Proxy as an issuer. The audience is the one backend service in front of this XP,
# so that a token the proxy signed for another backend, with another access policy, is refused.
issuer.iap.iss = https://cloud.google.com/iap
issuer.iap.jwksUri = https://www.gstatic.com/iap/verify/public_key-jwk
issuer.iap.aud = /projects/123456789/global/backendServices/987654321
issuer.iap.tokenHeader = x-goog-iap-jwt-assertion
issuer.iap.impersonate.claim = email
issuer.iap.impersonate.unknown = transient

# Whoever the proxy lets through, of the organisation's own domain only, with the roles of an operator.
# Who that is, is decided by the access policy of the backend service: grant it to a group, not to everyone.
user.operators.trust.iap.issuer = iap
user.operators.trust.iap.claims.hd = example.com
user.operators.roles = role:system.admin, role:system.admin.login
```

With `impersonate.claim`, the token itself says who the request is for, as the token a proxy such as
Google's Identity-Aware Proxy adds to the requests of the people it lets through. Above, everyone of
`example.com` who passes the proxy is logged in as `user:system:<email>`, with the roles of `operators`
and `operators` as the actor, and no user but `operators` is stored. The claim holds a user key, or a
login, which is then one of `system`. Where the issuer puts a namespace before the name, as Google does
in `sub` (`accounts.google.com:1234567890`), `impersonate.prefix` names it: the login is what follows,
and a value of another namespace is refused. A token without the claim, or with a value that is no name of a
user, is refused, unless `impersonate.unknown = self`. An issuer has the header or the claim, not both.
Whoever the issuer signs such a token for gets the account's roles, so the conditions of the account
and the issuer's audience are all that stand between a token and those roles.

### GitHub Actions

A job asks for a token with the audience and sends it as a bearer token. The job's permission
`id-token: write` is what lets it ask:

```yaml
permissions:
  id-token: write
steps:
  - run: |
      TOKEN=$(curl -sS -H "Authorization: Bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \
        "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=https://xp.example.com" | jq -r .value)
      curl -sS -H "Authorization: Bearer $TOKEN" https://xp.example.com/api/...
```

With `issuer.github.audSelf = true`, the job asks for the address it calls instead, and no `aud` needs
listing: the token then logs in through that mapping only.

The token is short-lived and good for this XP only. Do not print it, and do not send it anywhere
else.
