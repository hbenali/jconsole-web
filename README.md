# jconsole-web

[![CI](https://github.com/hbenali/jconsole-web/actions/workflows/push.yml/badge.svg)](https://github.com/hbenali/jconsole-web/actions/workflows/push.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

**JConsole in your browser.** One jar, no dependencies, Java 17+. Monitor and manage JVMs over JMX from a web UI,
the way [frontail](https://github.com/hbenali/frontail) puts `tail -F` in a browser.

- **Overview**: live heap, threads, classes and CPU charts (hover for values), uptime, GC totals.
- **Memory**: every memory pool with usage bars and peaks; run a GC (opt-in).
- **Threads**: sortable table with state filters and CPU time, stack trace per thread, deadlock detection, full thread dump.
- **MBeans**: grouped tree (domain > type > ...) with filter, attributes (nested values folded), set attributes and invoke operations (opt-in).
- **VM summary**: VM, OS, JVM arguments, class path, system properties.
- Local JVMs of the same user (Attach API), remote JMX over RMI, or the JVM running jconsole-web itself.
- Sign-in: shared token, none, HTTP Basic, form, reverse-proxy header, OpenID Connect, LDAP.

## Quick start

```sh
mvn -B package -DskipTests
java -jar target/jconsole-web-*.jar
# jconsole-web 0.1.0 listening on http://127.0.0.1:8080/
# Open http://127.0.0.1:8080/?token=...   (a token is generated and printed)
```

Docker (Docker Hub or GHCR):

```sh
docker run --rm -p 8080:8080 -e JCONSOLE_WEB_TOKEN=change-me-please \
  hbenali/jconsoleweb \
  --target 'app=service:jmx:rmi:///jndi/rmi://host.docker.internal:9010/jmxrmi'
# or: ghcr.io/hbenali/jconsoleweb
```

Monitoring an application remotely needs JMX switched on in *that* JVM, for example:

```
-Dcom.sun.management.jmxremote.port=9010 -Dcom.sun.management.jmxremote.rmi.port=9010
-Dcom.sun.management.jmxremote.authenticate=true -Dcom.sun.management.jmxremote.password.file=...
-Dcom.sun.management.jmxremote.ssl=true -Djava.rmi.server.hostname=<host>
```

Local JVMs need nothing: jconsole-web attaches and starts the management agent itself (same user, JDK needed).

## Options

`java -jar jconsole-web.jar --help` lists everything. The important ones:

| Option | Meaning |
| --- | --- |
| `-H, --host` / `-p, --port` | listen address (default `127.0.0.1:8080`) |
| `-t, --target NAME=URL` | remote JMX target (repeatable); `--jmx-user` + env `JCONSOLE_WEB_JMX_PASSWORD` |
| `--no-local`, `--no-self` | hide local JVMs / the own JVM |
| `--allow-connect` | let signed-in admins type any JMX URL in the UI |
| `--allow-write` | allow setting attributes, invoking operations and GC (**off by default**) |
| `--auth MODE` | `token` (default), `none`, `basic`, `form`, `header`, `oidc` |
| `--public-url URL` | external URL (needed for `oidc`; `https` makes cookies `Secure`) |

## Authentication

Every mode keeps the same protections: strict CSP, `HttpOnly` + `SameSite=Strict` session cookie, Origin check on
every state-changing request, JSON-only write API, failed-login limiting, Host-header check on loopback.

| Mode | How it works |
| --- | --- |
| `token` | One shared token: `--token`, `--token-file`, env `JCONSOLE_WEB_TOKEN`, or generated at startup. Sign in at `/?token=...` or the form; API clients send `Authorization: Bearer`. |
| `none` | No sign-in. Only accepted on loopback, or with `--insecure-allow-anonymous`. |
| `basic` / `form` | Users from `--users-file` (`name:hash[:admin\|viewer]`, hashes from `jconsole-web hash-password`, PBKDF2-SHA256 600k) and/or LDAP (`--ldap-url ldaps://... --ldap-dn-template 'uid={0},ou=people,dc=example,dc=org'`). The file is re-read when it changes. |
| `header` | Trust the user name header (`--auth-header`, default `X-Forwarded-User`) set by a reverse proxy. **Requires** `--trusted-proxy ADDR/CIDR`: requests from any other address get 403, so the header cannot be forged. |
| `oidc` | OpenID Connect authorization code flow with PKCE and nonce (Keycloak, Entra ID, Okta, Authentik, Google, ...). Needs `--oidc-issuer`, `--oidc-client-id` (secret in env `JCONSOLE_WEB_OIDC_CLIENT_SECRET`), `--public-url` and at least one of `--allowed-user`, `--allowed-email-domain`, `--allowed-group` (or `--oidc-allow-any`). Register `PUBLIC_URL/oidc/callback` as the redirect URI. |

**Roles.** With `--allow-write`, everybody who signs in may write unless you restrict it: a users file role of
`viewer`, or `--admin-user NAME` (repeatable), makes the others read-only.

**SAML** is not built in: validating XML signatures is easy to get wrong and the JDK has no SAML service provider.
Use a SAML-aware proxy (Shibboleth SP, `mod_auth_mellon`, Keycloak with oauth2-proxy) and `--auth header`. nginx example:

```nginx
location / {
    auth_request /oauth2/auth;                       # or your SAML/OIDC module
    auth_request_set $user $upstream_http_x_auth_request_user;
    proxy_set_header X-Forwarded-User $user;         # overwrite, never pass the client's value
    proxy_set_header Host $host;
    proxy_pass http://127.0.0.1:8080;                # run with: --auth header --trusted-proxy 127.0.0.1 --allowed-host jc.example.org
    proxy_buffering off;                             # live charts use server-sent events
}
```

## Security notes

JMX can run arbitrary code in the target JVM (for example through `DiagnosticCommand` or MLet), so treat write access
like shell access. Defaults are deliberately tight: loopback only, authentication always on, no writes, no arbitrary
JMX URLs. Put TLS in front when it leaves your machine (a reverse proxy), and see [SECURITY.md](SECURITY.md).

## Development

```sh
mvn -B verify              # compile with -Xlint:all -Werror, run the tests
java -jar target/jconsole-web-*.jar --no-local -p 8080
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [CLAUDE.md](CLAUDE.md). Releases: [RELEASING.md](RELEASING.md).

## License

MIT, see [LICENSE](LICENSE).
