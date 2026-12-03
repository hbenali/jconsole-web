# jconsole-web

[![CI](https://github.com/hbenali/jconsole-web/actions/workflows/push.yml/badge.svg)](https://github.com/hbenali/jconsole-web/actions/workflows/push.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![OpenSSF Best Practices](https://www.bestpractices.dev/projects/17362/badge)](https://www.bestpractices.dev/projects/17362)

**JConsole in your browser.** One jar, no dependencies, Java 17+. Monitor and manage JVMs over JMX from a web UI.

![Overview of a monitored JVM: heap, threads, classes, CPU and garbage collection charts](docs/images/overview.png)

- **Overview**: live heap, threads, classes, CPU and garbage collection charts (hover for values), uptime, GC totals,
  and the recent collections with their cause, pause and heap before/after (from HotSpot's GC notifications). Any
  numeric MBean attribute can be charted here too (**Plot** on the MBeans tab; as a value or a rate per second).
- **Memory**: every memory pool with usage bars and peaks; run a GC (opt-in).
- **Threads**: sortable table with state filters, CPU time and CPU % since the last refresh (the busiest thread is named), stack trace per thread, deadlock detection, full thread dump, and **compare dumps**: 2 to 5 samples 0.5 to 5 s apart showing stuck threads (RUNNABLE/BLOCKED on the same frame every time, with their common stack), the hottest threads by CPU time in between (with their share of a core and stack), and threads blocked throughout.
- **MBeans**: grouped tree (domain > type > ...) with filter, attributes (nested values folded), set attributes and invoke operations (opt-in),
  and **notifications**: subscribe to any MBean that sends them and watch them arrive live.
  Long values and operation results are folded with Expand and Copy, and recognised formats are laid out: JSON, XML,
  JWT (decoded, not verified), Base64 text, `key=value` maps, query strings, class paths and lists, CSV/TSV as a table;
  stack traces and YAML are labelled; numbers that look like epoch milliseconds show the date on hover.
- **VM summary**: VM, OS, JVM arguments, class path, system properties, and **Download snapshot**: one JSON file with
  the summary, memory pools, threads, a thread dump, VM flags and heap layout for a support ticket, with values named
  like passwords, tokens or keys, URL passwords and program arguments replaced.
- **All JVMs**: one table for every JVM (this one, `--target`s, added connections, local JVMs already opened) with
  heap, CPU, threads, deadlocks, GC time, uptime and trend lines, refreshed every 5 s.
- **Flight Recorder** (opt-in): start, stop, download and close JFR recordings of any JVM, remote ones included; open
  the `.jfr` file in JDK Mission Control or with `jfr print`.
- **Diagnostics**: run HotSpot diagnostic commands (what `jcmd` runs) on any JVM, remote ones included. Read-only ones
  (`VM.version`, `VM.uptime`, `VM.flags`, `GC.heap_info`, `Thread.print`, `Compiler.codecache`, `VM.metaspace`,
  `VM.native_memory summary`) for every user; the others (heap histogram, heap dump, `VM.info`, `JFR.*`, ...) are
  writes: `--allow-write`, an admin and, when there is an `--allow-operation` list, an entry in it.
- Local JVMs of the same user (Attach API), remote JMX over RMI, or the JVM running jconsole-web itself.
- Light, dark or system theme (switch in the header, remembered per browser), keyboard accessible (WCAG 2.2 AA: no axe-core violation on any tab in either theme; Lighthouse accessibility 100), responsive down to 320 px phones.
- Sign-in: shared token, none, HTTP Basic, form, reverse-proxy header, OpenID Connect, LDAP.
- **Prometheus metrics** (opt-in): `GET /metrics` for this JVM and every `--target` (memory, pools, threads, deadlocks,
  classes, GC, CPU, uptime), with its own bearer token.

## Screenshots

| | |
|---|---|
| ![Threads tab: state filters, CPU % per thread, the busiest thread's stack](docs/images/threads.png) | ![Compare dumps: threads stuck on the same frame and the hottest threads between samples](docs/images/compare.png) |
| **Threads**: state filters, CPU % per thread, stack of the selected thread | **Compare dumps**: stuck threads, hottest threads and their stacks |
| ![MBeans tab: the MBean tree, an MBean's attributes and its notifications arriving live](docs/images/mbeans-notifications.png) | ![All JVMs tab: every JVM with heap, CPU, threads, GC time and uptime, one target down](docs/images/all-jvms.png) |
| **MBeans**: tree, attributes, live notifications | **All JVMs**: every JVM at a glance, including the ones that are down |
| ![The Overview in the dark theme](docs/images/overview-dark.png) | <img src="docs/images/phone.png" alt="The Overview on a phone" width="300"> |
| **Dark theme** (or follow the system) | **Phones** down to 320 px |

## Quick start

```sh
mvn -B package -DskipTests
java -jar target/jconsole-web-*.jar
# jconsole-web 0.1.0 listening on http://127.0.0.1:8080/
# Open http://127.0.0.1:8080/#token=...   (a token is generated and printed)
```

Docker (Docker Hub or GHCR):

```sh
docker run --rm -p 8080:8080 \
  -e JCONSOLE_WEB_TOKEN=change-me-please \
  -e JCONSOLE_WEB_TARGET='app=service:jmx:rmi:///jndi/rmi://host.docker.internal:9010/jmxrmi' \
  hbenali/jconsoleweb          # or ghcr.io/hbenali/jconsoleweb
```

Compose with Docker secrets, so the token is neither in the environment nor in `docker inspect` / the process list:

```yaml
services:
  jconsole-web:
    image: hbenali/jconsoleweb:0.8.1
    ports: ["127.0.0.1:8080:8080"]
    environment:
      JCONSOLE_WEB_TOKEN_FILE: /run/secrets/jcw_token
      JCONSOLE_WEB_TARGET: "app=service:jmx:rmi:///jndi/rmi://app:9010/jmxrmi"
      JCONSOLE_WEB_JMX_USER: monitor
      JCONSOLE_WEB_JMX_PASSWORD_FILE: /run/secrets/jmx_password
    secrets: [jcw_token, jmx_password]
secrets:
  jcw_token: { file: ./secrets/jcw_token }
  jmx_password: { file: ./secrets/jmx_password }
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
| `--allow-write` | allow setting attributes, invoking operations, GC, Flight Recorder and the non-read-only diagnostic commands (**off by default**) |
| `--allow-operation P` | with `--allow-write`: only these operations, `P` = `OBJECT-NAME-PATTERN#NAME` (`*` in the name matches anything), e.g. `java.lang:type=Memory#gc`, `com.example:type=Cache,*#clear*`, `com.sun.management:type=DiagnosticCommand#gcClassHistogram` (a diagnostic command); repeatable, one per line in the environment |
| `--allow-attribute P` | with `--allow-write`: only these attributes can be set (same form). With either list, writes outside the lists are refused |
| `--auth MODE` | `token` (default), `none`, `basic`, `form`, `header`, `oidc` |
| `--public-url URL` | external URL (needed for `oidc`; `https` makes cookies `Secure`) |
| `--base-path PATH` | serve under a URL prefix such as `/jconsole` (default `/`); for a proxy that does not strip the prefix. With `oidc`, `--public-url` must end with it (checked at start) |
| `--tls-cert FILE` / `--tls-key FILE` | serve https itself: PEM certificate chain (server certificate first) and its unencrypted PKCS#8 key; both or neither, see [TLS](#tls) |
| `--metrics-token-file F` | turn on `GET /metrics` (Prometheus) with the bearer token in that file, or env `JCONSOLE_WEB_METRICS_TOKEN`; see [Prometheus metrics](#prometheus-metrics) |

### Environment variables and secrets

Every option is also an environment variable: `JCONSOLE_WEB_` + the option name in capitals with `_` for `-`
(`--allow-write` is `JCONSOLE_WEB_ALLOW_WRITE=true`, `--port` is `JCONSOLE_WEB_PORT=9000`). Repeatable options
(`--target`, `--trusted-proxy`, `--allowed-user`, ...) take a comma- or newline-separated list. Command-line options win
over the environment. The container image sets `JCONSOLE_WEB_HOST=0.0.0.0` and `JCONSOLE_WEB_NO_LOCAL=true`.

Secrets can be read from files (Docker secrets, Kubernetes secrets, systemd credentials) with the `_FILE` variants, which
keeps them out of the environment, `docker inspect` and the process list:

| Secret | Plain | From a file |
| --- | --- | --- |
| Access token | `JCONSOLE_WEB_TOKEN` | `JCONSOLE_WEB_TOKEN_FILE` (`--token-file`) |
| Password for `--target` JVMs | `JCONSOLE_WEB_JMX_PASSWORD` | `JCONSOLE_WEB_JMX_PASSWORD_FILE` (`--jmx-password-file`) |
| OIDC client secret | `JCONSOLE_WEB_OIDC_CLIENT_SECRET` | `JCONSOLE_WEB_OIDC_CLIENT_SECRET_FILE` (`--oidc-client-secret-file`) |
| `/metrics` bearer token | `JCONSOLE_WEB_METRICS_TOKEN` | `JCONSOLE_WEB_METRICS_TOKEN_FILE` (`--metrics-token-file`) |

JVM flags (Docker image only): `JCONSOLE_WEB_JAVA_OPTS` is split on spaces and passed to `java` before `-jar`. The default is
`-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError`; setting it replaces that default, so repeat what you still want:

```sh
docker run --rm -p 8080:8080 -e JCONSOLE_WEB_TOKEN=change-me-please \
  -e JCONSOLE_WEB_JAVA_OPTS='-Xmx512m -XX:+UseSerialGC -Duser.timezone=UTC' hbenali/jconsoleweb
```

Outside Docker pass the flags to `java` yourself (`java -Xmx512m -jar jconsole-web.jar`); `JAVA_TOOL_OPTIONS` also works
everywhere, but the JVM prints a "Picked up" line for it. Arguments after the image name still reach jconsole-web itself.

A secret file must be a regular file of at most 4 KiB; the trailing newline is removed. Setting both a secret and its
file is an error rather than a guess. There is deliberately no command-line option for the JMX, OIDC or metrics secrets.

## Authentication

Every mode keeps the same protections: strict CSP, `HttpOnly` + `SameSite=Strict` session cookie, Origin check on
every state-changing request, JSON-only write API, failed-login limiting (per account and per client address, an
IPv6 client counted by its /64), Host-header check on loopback, at most 4 live streams per user (per client address
in `token` and `none` modes, where everyone signs in alike). Over https the
cookies are `__Host-` cookies (`Path=/`; under `--base-path` the prefix goes into the cookie name, so every
backend on that host receives them: share a host only with backends you trust). `GET /healthz`
answers `ok` without sign-in for container health checks (the Docker image declares a `HEALTHCHECK` on it) and says
nothing else. A secret-based mode bound to a non-loopback address without an `https` `--public-url` prints a warning
at start: use `--tls-cert`/`--tls-key` or put TLS in front.

### TLS

jconsole-web can serve https itself, no proxy needed:

```sh
java -jar jconsole-web.jar --host 0.0.0.0 --tls-cert /etc/jcw/fullchain.pem --tls-key /etc/jcw/key.pem
```

- `--tls-cert` (`JCONSOLE_WEB_TLS_CERT`): PEM certificates, the server's own first, then the intermediates (a Let's
  Encrypt `fullchain.pem` is right). `--tls-key` (`JCONSOLE_WEB_TLS_KEY`): its private key, RSA, EC or Ed25519, as
  unencrypted PKCS#8 (`-----BEGIN PRIVATE KEY-----`). A `BEGIN RSA PRIVATE KEY` / `BEGIN EC PRIVATE KEY` key or an
  encrypted one is refused with the command that converts it: `openssl pkcs8 -topk8 -nocrypt -in KEY.pem -out key-pkcs8.pem`.
  Both are file paths, so the environment variables carry no secret. Keep the key file `chmod 600`: a key readable by its
  group or everyone is warned about at start.
- Checked at start: the key matches the certificate (a nonce is signed and verified), the certificate is valid now (an
  expired one is refused, one expiring within 30 days is warned about).
- TLS 1.3 and 1.2 only, forward-secret AEAD cipher suites only (ECDHE with AES-GCM or ChaCha20-Poly1305 for 1.2), no
  client certificates. Plain http on the same port fails the handshake; there is no http listener and no redirect.
- With TLS on, cookies are `Secure` `__Host-` cookies, every response has `Strict-Transport-Security: max-age=31536000`
  (no `includeSubDomains`, no `preload`), a state-changing request must come from an `https://` origin, and the
  plain-http warning is not printed.
- The files are read once: after renewing the certificate, **restart** jconsole-web.
- A reverse proxy is still the place for HTTP/2, ACME automation or several services on one port; then leave these
  options out and give `--public-url https://...` instead.

| Mode | How it works |
| --- | --- |
| `token` | One shared token: `--token`, `--token-file`, env `JCONSOLE_WEB_TOKEN`, or generated at startup. Sign in with the form, or with the printed link `http://host:port/#token=...`: the token is in the URL *fragment*, which the browser never sends to the server or a proxy (so it is not in access logs or Referer headers), and the page removes it from the address bar before signing in. `/?token=...` is no longer accepted. API clients send `Authorization: Bearer`. |
| `none` | No sign-in. Only accepted on loopback, or with `--insecure-allow-anonymous`. |
| `basic` / `form` | Users from `--users-file` (`name:hash[:admin\|viewer]`, hashes from `jconsole-web hash-password`, PBKDF2-SHA256 600k; names are ASCII letters, digits and `. _ @ + -`, case-insensitive) and/or LDAP (`--ldap-url ldaps://... --ldap-dn-template 'uid={0},ou=people,dc=example,dc=org'`). The file is re-read when it changes. |
| `header` | Trust the user name header (`--auth-header`, default `X-Forwarded-User`) set by a reverse proxy. **Requires** `--trusted-proxy ADDR/CIDR`: requests from any other address get 403, so the header cannot be forged. |
| `oidc` | OpenID Connect authorization code flow with PKCE and nonce (Keycloak, Entra ID, Okta, Authentik, Google, ...). Needs `--oidc-issuer`, `--oidc-client-id` (secret in env `JCONSOLE_WEB_OIDC_CLIENT_SECRET`), `--public-url` and at least one of `--allowed-user`, `--allowed-email-domain`, `--allowed-group` (or `--oidc-allow-any`). Register `PUBLIC_URL/oidc/callback` as the redirect URI. |

**Roles.** With `--allow-write`, everybody who signs in may write unless you restrict it: a users file role of
`viewer`, or `--admin-user NAME` (repeatable), makes the others read-only. An explicit `admin` or `viewer` in the users file is
the more specific rule and wins over `--admin-user` for that name, also when the password was accepted by LDAP. Form/basic
user names are canonical (outer spaces dropped, ASCII letter case ignored, also against `--admin-user`); header and OIDC
names match `--admin-user` exactly and `--allowed-user` ignoring ASCII letter case only. A form
session follows the users file: removing the user or changing their password or role ends or updates their session at
the next request.

**OpenID Connect and e-mail.** An e-mail address is only used (for `--allowed-email-domain`, `--allowed-user` or as the
user name) when the ID token has `email_verified: true`; a missing claim counts as not verified. For providers that never
send it (some Entra ID setups) restrict by `--allowed-group` or name users by `--oidc-user-claim` instead.

**Behind a reverse proxy** the proxy must *append* the connecting address to `X-Forwarded-For`, as nginx's
`proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;` does, and its address must be listed in `--trusted-proxy`.
jconsole-web counts failed sign-ins per client address taken from the right-most entry that is not a trusted proxy. A proxy
that passes the client's own header through untouched (nginx without that line, a plain TCP proxy) lets a client pick its
address and sidestep the limit, so every proxy example here sets it.

**SAML** is not built in: validating XML signatures is easy to get wrong and the JDK has no SAML service provider.
Use a SAML-aware proxy (Shibboleth SP, `mod_auth_mellon`, Keycloak with oauth2-proxy) and `--auth header`. nginx example:

```nginx
location / {
    auth_request /oauth2/auth;                       # or your SAML/OIDC module
    auth_request_set $user $upstream_http_x_auth_request_user;
    proxy_set_header X-Forwarded-User $user;         # overwrite, never pass the client's value
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;   # append, so failed sign-ins are counted per real client
    proxy_pass http://127.0.0.1:8080;                # run with: --auth header --trusted-proxy 127.0.0.1 --allowed-host jc.example.org
    proxy_buffering off;                             # live charts use server-sent events
}
```

## HTTP API

Everything the page does is a JSON API under `/api/`, described in OpenAPI 3.1:
[`src/main/resources/web/openapi.json`](src/main/resources/web/openapi.json), also served by the running server at
`GET /api/openapi.json` (signed in, like the rest of the API). Open it in any OpenAPI tool (Swagger UI or Editor,
Redocly, Postman...); none is bundled, to keep the jar free of third-party code. Scripts send
`Authorization: Bearer <token>`:

```sh
curl -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/vms
curl -H "Authorization: Bearer $TOKEN" http://127.0.0.1:8080/api/vms/self/sample
```

Writes (`POST`/`DELETE`) need `--allow-write` and an admin, must be `Content-Type: application/json` and are audited.

## Links to a view

The address bar follows the page: `#<jvm>/<tab>`, plus the MBean or thread on those tabs, so a view can be
bookmarked, shared, reloaded, and Back and Forward move between views. For example
`http://host:8080/#self/mbeans/java.lang:type=Memory`, `#t0/threads/42` or `#/dashboard`. The part after `#` never
reaches the server (nor its logs); links made before (`#self`) still open that JVM's Overview.

## Prometheus metrics

Off by default. Give a token (at least 8 characters, different from `--token`) and `GET /metrics` (under
`--base-path` if set) serves the Prometheus text format 0.0.4 for this JVM (`target="self"`, unless `--no-self`) and
every `--target` JVM (`target="NAME"`; a name used twice gets ` (tN)` added). JVMs added in the browser and local
JVMs found by attach are not included.

```sh
openssl rand -hex 24 > /etc/jconsole-web/metrics-token
java -jar jconsole-web.jar --metrics-token-file /etc/jconsole-web/metrics-token --target app=service:jmx:rmi:///jndi/rmi://app:9010/jmxrmi
```

```yaml
scrape_configs:
  - job_name: jconsole-web
    scrape_interval: 15s
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/jconsole-web-metrics-token
    static_configs:
      - targets: ["jconsole.example.org:8080"]   # must be an accepted Host (loopback, --allowed-host, --public-url)
```

| Series | Type | Labels |
| --- | --- | --- |
| `jvm_up` | gauge | `target`; 0 when the JVM could not be read in time (then it has no other series) |
| `jvm_memory_used_bytes`, `jvm_memory_committed_bytes`, `jvm_memory_max_bytes` | gauge | `target`, `area` = `heap` / `nonheap`; max is left out when undefined |
| `jvm_memory_pool_used_bytes` | gauge | `target`, `pool` |
| `jvm_threads_current`, `jvm_threads_daemon`, `jvm_threads_peak`, `jvm_threads_deadlocked` | gauge | `target` |
| `jvm_classes_loaded` (gauge), `jvm_classes_unloaded_total` (counter) | | `target` |
| `jvm_gc_collection_seconds_count`, `_sum` | summary (no quantiles) | `target`, `gc` |
| `process_cpu_usage` | gauge, 0-1 | `target`; left out when the JVM does not know |
| `jvm_uptime_seconds` | gauge | `target` |
| `jcw_scrape_duration_seconds` | gauge | `target` |

Only `Authorization: Bearer <metrics token>` opens it, in every `--auth` mode: no session cookie, no Basic
credentials, not the UI token. Wrong tokens are audited and rate limited per client address like failed sign-ins
(shared with them: a scraper with a wrong token can lock its address out of the sign-in for a minute). Successful
scrapes are not logged. The output is cached for 5 s and one collection runs at a time; each JVM gets 8 s (below
Prometheus' default `scrape_timeout` of 10 s), a JVM that does not answer is `jvm_up 0` and is not called again until
its stuck call returns. At most 64 memory pools and
64 collectors per JVM, label values cut at 128 characters, 10,000 series and 4 MiB per scrape (a JVM that would go
past that is reported down). `jvm_threads_deadlocked` uses `findDeadlockedThreads`, an operation: a read-only JMX
role on the target refuses it, and the series is left out.

## Security notes

JMX can run arbitrary code in the target JVM (for example through `DiagnosticCommand` or MLet), so treat write access
like shell access. Defaults are deliberately tight: loopback only, authentication always on, no writes, no arbitrary
JMX URLs. Use TLS when it leaves your machine (`--tls-cert`/`--tls-key` or a reverse proxy), and see [SECURITY.md](SECURITY.md).

- **`/metrics`** has its own bearer token and no other way in, see [Prometheus metrics](#prometheus-metrics).
- **Audit log**: sign-ins, failed sign-ins, writes (GC, attribute set, operation invoke, connect) and refused writes
  are logged on standard error as `audit event=... user=... ip=...`. Written values are never logged, and client-supplied
  text is reduced to printable ASCII so it cannot forge log lines.
- **Deserialization**: JMX/RMI deserialize what the monitored JVM sends. A process-wide serial filter allows only JDK
  management and RMI types, with depth, size and reference limits (`--no-serial-filter` turns it off; an existing
  `-Djdk.serialFilter` is left alone).
- **Typed connect URLs** (`--allow-connect`) are limited to `service:jmx:rmi:///jndi/rmi://host:port/name`; JNDI
  (`ldap`, `dns`), `stub` and `iiop` forms are refused, and `--connect-allow-host` can pin the hosts. RMI lets the
  *registry* name the host of the real connection, so pin hosts only if you also trust those registries.
- **Local JVM list** shows only the main class or jar, never the arguments. Attaching to a local JVM starts its local
  management agent (as JConsole does).
- **Allowing users** by `--allowed-user` matches `preferred_username` or e-mail, which some identity providers let users
  edit; prefer `--allowed-group` or `--allowed-email-domain`.
- Everything a signed-in viewer can read is what JMX exposes: system properties and JVM arguments of the target can contain secrets.
  The snapshot file replaces the obvious ones (by name), not every secret a JVM can hold: read it before you share it.
- **Notifications** are a read (viewers too): one listener on the MBean while the stream is open, removed when it
  closes; it uses one of the user's live streams (4 per user, 16 in all). Notifications whose data uses application
  classes are refused by the serial filter and counted as not received.

## Verifying a download

Each release has the jar, a CycloneDX SBOM (`jconsole-web-X.Y.Z.cdx.json` and `.xml`) and `SHA256SUMS`:

```sh
sha256sum -c SHA256SUMS                                   # jar and SBOMs
gh attestation verify jconsole-web-X.Y.Z.jar --repo hbenali/jconsole-web                  # build provenance
gh attestation verify jconsole-web-X.Y.Z.jar --repo hbenali/jconsole-web \
   --predicate-type https://cyclonedx.org/bom                                             # the SBOM bound to the jar
```

The jar has no third-party dependencies, which the SBOM records (zero components). The Docker images carry their own SBOM
and provenance attestations (`docker buildx imagetools inspect hbenali/jconsoleweb:X.Y.Z`).

## Development

```sh
mvn -B verify              # compile with -Xlint:all -Werror, run the tests
java -jar target/jconsole-web-*.jar --no-local -p 8080
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [CLAUDE.md](CLAUDE.md). Releases: [RELEASING.md](RELEASING.md).

## License

MIT, see [LICENSE](LICENSE).
