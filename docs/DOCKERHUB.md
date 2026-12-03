# jconsole-web

**JConsole in your browser.** Monitor and manage Java JVMs over JMX from a web UI: live charts, threads, MBeans,
notifications, diagnostic commands, Flight Recorder, Prometheus metrics. One small image, no dependencies beyond the
JRE, runs as a non-root user.

![Overview of a monitored JVM: heap, threads, classes, CPU and garbage collection charts](https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/overview.png)

**Source, docs and issues:** [github.com/hbenali/jconsole-web](https://github.com/hbenali/jconsole-web) ·
[Wiki](https://github.com/hbenali/jconsole-web/wiki) ·
[Releases](https://github.com/hbenali/jconsole-web/releases) ·
[Security policy](https://github.com/hbenali/jconsole-web/security/policy)

## Quick start

```sh
docker run --rm -p 127.0.0.1:8080:8080 \
  -e JCONSOLE_WEB_TOKEN=change-me-please \
  -e JCONSOLE_WEB_TARGET='app=service:jmx:rmi:///jndi/rmi://host.docker.internal:9010/jmxrmi' \
  hbenali/jconsoleweb
```

Open <http://127.0.0.1:8080/> and sign in with the token. Without `JCONSOLE_WEB_TOKEN` a token is generated and
printed in the logs (`docker logs`), with a ready-made sign-in link.

The application you want to watch needs remote JMX switched on, for example:

```
-Dcom.sun.management.jmxremote.port=9010 -Dcom.sun.management.jmxremote.rmi.port=9010
-Dcom.sun.management.jmxremote.authenticate=true -Dcom.sun.management.jmxremote.password.file=...
-Dcom.sun.management.jmxremote.ssl=true -Djava.rmi.server.hostname=<host>
```

## What you get

- **Overview**: live heap, threads, classes, CPU and garbage collection charts, recent collections with cause, pause
  and heap before/after; chart any numeric MBean attribute.
- **Threads**: state filters, CPU % per thread, stacks, deadlock detection, full thread dump, and **compare dumps**
  (stuck threads, hottest threads between samples).
- **MBeans**: tree, attributes and operations (writes are opt-in), and **live notifications**.
- **All JVMs**: every monitored JVM at a glance, including the ones that are down.
- **VM summary** with a redacted **snapshot** download for support tickets, **diagnostic commands** (what `jcmd`
  runs), **Flight Recorder** recordings (opt-in).
- **Prometheus** `/metrics` (opt-in, own token), a documented JSON API (OpenAPI 3.1 at `/api/openapi.json`),
  links to every view.
- Sign-in by token, form, HTTP Basic, LDAP, OpenID Connect or a reverse-proxy header; read-only by default.
- Light and dark themes, keyboard accessible (WCAG 2.2 AA), works on phones.

| | |
|---|---|
| ![Threads: state filters, CPU % per thread, the selected thread's stack](https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/threads.png) | ![Compare dumps: stuck and hottest threads between samples](https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/compare.png) |
| ![MBeans: tree, attributes and live notifications](https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/mbeans-notifications.png) | ![All JVMs: every JVM with heap, CPU, threads, GC time and uptime](https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/all-jvms.png) |
| ![The Overview in the dark theme](https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/overview-dark.png) | <img src="https://raw.githubusercontent.com/hbenali/jconsole-web/main/docs/images/phone.png" alt="The Overview on a phone" width="280"> |

## Tags

- `latest`: the newest release.
- `X.Y.Z` (for example `0.8.1`): one release, never moved. Pin this in production.

Platforms: `linux/amd64`, `linux/arm64`. The same images are on GitHub:
`ghcr.io/hbenali/jconsoleweb`.

## Configuration

Every command-line option has an environment variable: `--some-option` is `JCONSOLE_WEB_SOME_OPTION`. Lists
(`TARGET`, `ALLOWED_HOST`, ...) take commas or new lines. The ones you need most:

| Variable | Meaning |
| --- | --- |
| `JCONSOLE_WEB_TOKEN_FILE` | File holding the sign-in token (prefer it to `JCONSOLE_WEB_TOKEN`: a file stays out of `docker inspect`) |
| `JCONSOLE_WEB_TARGET` | JVMs to monitor: `name=service:jmx:rmi:///jndi/rmi://host:port/jmxrmi`, comma separated |
| `JCONSOLE_WEB_JMX_USER`, `JCONSOLE_WEB_JMX_PASSWORD_FILE` | Credentials for the targets' JMX |
| `JCONSOLE_WEB_ALLOW_WRITE` | `true` lets admins set attributes, invoke operations and run GC (off by default) |
| `JCONSOLE_WEB_ALLOWED_HOST` | Host names the server answers to, besides loopback (behind a proxy or on a LAN) |
| `JCONSOLE_WEB_PUBLIC_URL`, `JCONSOLE_WEB_BASE_PATH` | The address users open, and a path prefix behind a reverse proxy |
| `JCONSOLE_WEB_AUTH` | `token` (default), `form`, `basic`, `oidc`, `header` or `none` |
| `JCONSOLE_WEB_TLS_CERT`, `JCONSOLE_WEB_TLS_KEY` | Serve HTTPS directly |
| `JCONSOLE_WEB_METRICS_TOKEN_FILE` | Turns on Prometheus `/metrics`, with its own bearer token |
| `JCONSOLE_WEB_JAVA_OPTS` | JVM flags for jconsole-web itself (default `-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError`) |

The full list: [Options](https://github.com/hbenali/jconsole-web#options) and
[Authentication](https://github.com/hbenali/jconsole-web#authentication).

### Compose, with the secrets in files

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

## About the image

- Base: Azul Zulu OpenJDK 25 JRE on Alpine, pinned by digest; rebuilt for every release.
- Runs as user `10001`, listens on port `8080`, health check on `/healthz`.
- In a container it monitors remote JVMs over JMX (and itself); attaching to local processes is turned off
  (`--no-local`).
- Release jars come with SHA-256 checksums and an SBOM: see
  [Verifying a download](https://github.com/hbenali/jconsole-web#verifying-a-download).

## Security

Read-only unless you turn writes on, sign-in required by default, secrets taken from files, no third-party code. Each
monitored JVM is treated as untrusted (bounded reads, a deserialization filter). Report vulnerabilities privately:
[security policy](https://github.com/hbenali/jconsole-web/security/policy).

---

MIT licensed · by [Houssem Ben Ali](https://hbenali.ovh)
