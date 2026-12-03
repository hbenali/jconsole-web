# Security

JMX can run arbitrary code in the JVM it manages, so **write access is shell access**. The defaults are tight:

- listens on `127.0.0.1` only;
- serves https itself with `--tls-cert`/`--tls-key` (see below), or behind a TLS proxy;
- always asks for sign-in (`--auth none` is refused off loopback);
- read-only (`--allow-write` is opt-in, and per-user roles can limit it further);
- only the JVMs you list or that run locally (`--allow-connect` is opt-in).

## Choosing an authentication mode

| You have | Use |
| --- | --- |
| just yourself | `token` (default) |
| a handful of users | `form` with `--users-file` (create hashes with `jconsole-web hash-password`) |
| a directory | `form` or `basic` with `--ldap-url` and `--ldap-dn-template` (use `ldaps://`) |
| an SSO provider (Keycloak, Entra ID, Okta, ...) | `oidc` |
| SAML, Kerberos, mTLS or another proxy-side login | `header` behind that proxy, with `--trusted-proxy` |

### Built-in TLS

A reverse proxy is optional: `--tls-cert FILE --tls-key FILE` (env `JCONSOLE_WEB_TLS_CERT` / `JCONSOLE_WEB_TLS_KEY`)
serve https on the same port, TLS 1.3/1.2 with forward-secret AEAD suites only, no client certificates. The certificate
file is PEM, server certificate first; the key is unencrypted PKCS#8 (`BEGIN PRIVATE KEY`), RSA, EC or Ed25519. Other key
forms are refused with the conversion command (`openssl pkcs8 -topk8 -nocrypt -in KEY.pem -out key-pkcs8.pem`). At start
the key must match the certificate (sign/verify of a random nonce) and the certificate must be valid now; expiry within
30 days and a key file readable by group or others are warned about. With TLS on, cookies are `Secure` and `__Host-`,
responses carry `Strict-Transport-Security: max-age=31536000` (no `includeSubDomains`/`preload`: sibling hosts are not
ours to pin), and a state-changing request needs an `https://` Origin; a `--public-url` must then be `https://` too.
Client-initiated renegotiation is refused. The files are read once; restart after renewing (the expiry is checked
only at start). `/healthz` is served over the same TLS port. Built-in TLS does not make a buffering proxy pointless on
an exposed port: a request (and a TLS handshake) must arrive within 10 s, but a slow client can hold a worker that long.

### Behind a reverse proxy

Optional (see above), but the place for HTTP/2, ACME automation or sharing a port.

- Terminate TLS at the proxy; give jconsole-web `--public-url https://...` so cookies are `Secure` and OIDC redirects are right.
- Keep the original `Host` (`proxy_set_header Host $host`) and add it with `--allowed-host`, or list the origin with `--allowed-origin`.
- Turn response buffering off for `/api/vms/*/stream` (server-sent events).
- Have the proxy **append** to `X-Forwarded-For` (`proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;` in nginx) and list it in `--trusted-proxy`: failed sign-ins are rate limited per client address, taken from the right-most entry that is not a trusted proxy. A proxy that forwards the client's header unchanged lets a client choose its address.
- In `header` mode the proxy must **overwrite** the user header, never forward the client's, and must be the only way to reach the port (`--trusted-proxy` enforces the peer address). In every mode, a `--trusted-proxy` range wider than a proxy's network is refused at start: in public space more than an IPv4 /16 or an IPv6 /48; in private space more than the private block itself (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `fc00::/7`, ...). A CDN's ranges (Cloudflare's `104.16.0.0/13`, its IPv6 `/32`s) are refused on purpose: anyone can send requests through a CDN (a Cloudflare Worker, for one) with a forwarded address or user header of their choice. Put your own reverse proxy behind the CDN, let it take the client address from the CDN's header, and list only that proxy.
- In `token` and `none` modes the live-stream limit (4) counts per client address. Behind a proxy, list it in `--trusted-proxy`, otherwise every client has the proxy's address and shares those 4 streams.
- `--ldap-url` takes exactly one URL: JNDI would treat a space-separated list as fallbacks, possibly to clear-text `ldap://`.
- A request must arrive in full within 10 s; a slow client can still hold worker threads that long, so let the proxy buffer requests.

### OpenID Connect

Register `https://your-host/oidc/callback` (with `--base-path /jc`: `https://your-host/jc/oidc/callback`, and
`--public-url` must end with `/jc`) as a redirect URI, give the client id with `--oidc-client-id` and the secret (if
any) in `JCONSOLE_WEB_OIDC_CLIENT_SECRET`. A user name longer than 128 characters is refused, never cut. Always restrict who may sign in (`--allowed-group`, `--allowed-email-domain`,
`--allowed-user`): without a restriction every account of the provider would get in, so the server refuses to start.
An e-mail address counts only when the ID token says `email_verified: true` (absent means not verified); for providers that never send it use groups or `--oidc-user-claim`. A claim chosen with `--oidc-user-claim` is the only source of the user name (no fallback to `preferred_username`, which many providers let users pick); with the default the order is `preferred_username`, verified `email`, `sub`.

### Roles and sessions

With `--allow-write` an explicit `admin` / `viewer` in the users file wins over `--admin-user` for that name, also when LDAP accepted the password. Form/basic user names are reduced to one canonical form (outer spaces dropped, lower case, ASCII letters, digits and `. _ @ + -` only; anything else is refused), because a directory would bind `bob `, `BOB` or fullwidth `ｂｏｂ` as bob while missing bob's users-file role; `--admin-user` is compared in the same canonical form for them. Header and OIDC names match `--admin-user` exactly and `--allowed-user` ignoring ASCII letter case only (Unicode case mapping would turn e.g. the Kelvin sign U+212A into `k`). A form session follows the users file: a removed user, a new password or a new role applies on the next request. An LDAP session follows the users-file role the same way, and so does a cached basic-auth header.

### Limiting writes

`--allow-write` alone lets an admin invoke any MBean operation, including ones that stop the JVM or change its
behaviour. List what is needed instead:

    --allow-write \
      --allow-operation 'java.lang:type=Memory#gc' \
      --allow-operation 'com.example:type=Cache,*#clear*' \
      --allow-attribute 'java.util.logging:type=Logging#*' \
      --allow-operation 'jdk.management.jfr:type=FlightRecorder#startRecording' \
      --allow-operation 'jdk.management.jfr:type=FlightRecorder#stopRecording' \
      --allow-operation 'jdk.management.jfr:type=FlightRecorder#closeRecording' \
      --allow-operation 'jdk.management.jfr:type=FlightRecorder#openStream'

An entry is a JMX ObjectName pattern, `#`, and a case-sensitive name in which `*` is the only wildcard. With either
list set, every write that no entry names is refused (403, audited as `write-denied`), and the MBean view marks those
operations and attributes as not allowed. Running GC is `java.lang:type=Memory#gc`. Flight Recorder actions are
checked as the operations they end in: `startRecording`, `stopRecording`, `closeRecording` and, for downloads,
`openStream` on `jdk.management.jfr:type=FlightRecorder`. List those four rather than `FlightRecorder#*`: through
the MBean view, `*` would also allow `copyTo` (which writes a file anywhere the monitored JVM's user can write) and
`setConfiguration` with custom settings, around the limits below. In the environment give one entry per line
(`JCONSOLE_WEB_ALLOW_OPERATION`), since ObjectName patterns contain commas.

### Flight Recorder

Recordings need `--allow-write` and an admin account, also to list or download them: a recording holds more than a
viewer sees (environment variables, JVM arguments, stack traces, class names, sometimes data from events). A download
copies a running recording, so it must come from the page itself: the browser's `Sec-Fetch-Site` must say
`same-origin` (or `none`), and a request without that header needs a bearer token (scripts:
`curl -H "Authorization: Bearer $TOKEN" .../api/vms/ID/jfr/REC/download`). At most two downloads run at a time, one
takes at most 15 minutes, each call to the JVM's recorder at most a minute (a JVM that stops answering is
disconnected and reconnected on the next request; at most 8 calls run per JVM and 64 in all, stuck ones included, more get a 503), recordings over 4 GiB are refused, and a download that breaks off is a broken transfer,
never a short file that looks complete. A recording started from the page always has a size limit (1-2048 MiB, default 250) and runs
at most a day, with the JVM's predefined `default` or `profile` settings only, and without the environment-variable
events (`jdk.InitialEnvironmentVariable`): environment variables hold secrets, this server's own `JCONSOLE_WEB_*` ones
when it records itself. Other events still carry JVM arguments and system properties, so pass secrets through files.

### Diagnostic commands

The Diagnostics tab runs HotSpot diagnostic commands (what `jcmd` runs) through the
`com.sun.management:type=DiagnosticCommand` MBean. Two tiers:

- **Read-only, for every signed-in user** (viewers too, no `--allow-write` needed): `VM.version`, `VM.uptime`,
  `VM.flags`, `GC.heap_info`, `Thread.print` (optionally `-l`), `Compiler.codecache`, `VM.metaspace` and
  `VM.native_memory summary`. They show what the other tabs already show and take no other options (400).
- **Everything else is a write**: `--allow-write`, an admin, and with an operation list an entry naming the MBean
  operation, e.g. `--allow-operation 'com.sun.management:type=DiagnosticCommand#gcClassHistogram'`
  (`GC.class_histogram`). Options are free-form (at most 1000 characters, no control characters). Do not list
  `DiagnosticCommand#*`: it includes `JVMTI.agent_load` (runs code), `VM.set_flag` (changes the JVM), `GC.heap_dump` and `JFR.dump`
  (write files on the JVM's host), `VM.info` (prints environment variables, which often hold secrets) and
  `Compiler.directives_add` (reads files).

Running a read-only command is a POST too, so it gets the same cross-site protection as a write (same origin, JSON
only). Each run is audited (`event=dcmd` for the read-only ones, `event=write` for the others, `write-denied` for
refusals) with the command, its MBean operation and the number of options, never their values; a command offered
under another command's operation name (HotSpot always names one after the other) is not shown or run. At most four commands run at once on the
whole server (429 beyond), each call is bounded like the Flight Recorder ones (a JVM that stops answering is
disconnected), and the output is cut at 2 MiB.

### Notifications, watched attributes, All JVMs and snapshots

These are reads, for every signed-in user, and bounded like the rest:

- **Notifications** (MBeans tab): a subscription is one listener on one MBean for as long as its stream is open, and
  one of the user's live streams (4 per user, 16 on the server). Each notification is turned into JSON as it
  arrives, with small limits (type and message length, 2000 values and 64 K characters of data); at most 256 wait to
  be sent, the rest are counted as dropped. A notification whose data uses application classes is refused by the
  serial filter and counted as not received (the JMX client's warning for it is silenced, so a busy MBean cannot
  flood the log). The source is named only when it is an ObjectName.
- **GC chart**: the Overview stream listens to the JVM's garbage collectors (HotSpot's GC notifications) while it
  runs; at most 64 collections wait between two samples.
- **Watched attributes** (Plot): one request reads up to 32 numbers, one `getAttributes` per MBean, within 10 s
  (a JVM slower than that is disconnected); only numbers and booleans come back.
- **All JVMs**: reads this JVM, the `--target`s, added connections and local JVMs that are already open; it never
  attaches to a local JVM by itself. Like `/metrics`: its own call pool, 5 s per JVM, a JVM still stuck in an earlier
  call is skipped, results cached 3 s with one collection at a time.
- **Snapshot**: a GET that makes the JVM work (a thread dump pauses it), so like a recording download it must come
  from the page itself (`Sec-Fetch-Site`, or a bearer token for scripts). At most two at once, 90 s each. System
  properties and options named like passwords, secrets, tokens, credentials, API/private/access keys, cookies or
  session ids are replaced, as are URL passwords and the program arguments in `sun.java.command`. This is a filter by
  name, not a guarantee: read the file before sharing it.

### Token links

The printed link is `http://host:port/#token=...`. The token is in the URL fragment, which is never sent to the server or a proxy, and the page removes it from the address bar before it signs in. `/?token=...` is not accepted.

### Prometheus metrics

`/metrics` is off unless `--metrics-token-file` or `JCONSOLE_WEB_METRICS_TOKEN` is set (there is no option carrying the
token itself: the command line is visible to every local user). While off, the path answers like any unknown one.
When on:

- only `Authorization: Bearer <metrics token>` opens it, compared in constant time, whatever `--auth` is. A session
  cookie, Basic credentials or the UI token are refused, so a page open in a signed-in browser can neither read it nor
  be used against it, and the metrics token opens nothing else. The two tokens must differ (checked at start);
- a wrong token is audited (`event=login-failed mode=metrics`) and counts against the client address (10 a minute,
  then 429), apart from sign-ins: a scraper with a stale token does not lock UI sign-ins from its host, nor the other
  way round. Clients sharing an address (behind a NAT, or a proxy not listed in `--trusted-proxy`) can still lock the
  scraper out with wrong tokens. A missing token is a plain 401 and is not counted. Successful scrapes are
  not logged;
- the Host check applies as for every page: on a loopback bind or with `--allowed-host`, Prometheus must use a listed
  host name in its target;
- it covers this JVM and the `--target` JVMs only, never browser-added or local attach JVMs; names and values of pools
  and collectors come from those JVMs and are capped (64 each, 128 characters, escaped) along with the whole output
  (10,000 series, 4 MiB); a JVM gets 8 s per scrape, and one that hangs is disconnected, shown as `jvm_up 0` and not
  called again while its call is stuck. Scrapes use calls of their own, apart from the page's, so neither can crowd
  out the other. Results are cached for 5 s and only one collection runs at a time.

Metrics reveal heap sizes, thread counts and target names; treat the token like any other monitoring credential.

## Docker and Kubernetes secrets

Prefer files over environment variables for secrets: `JCONSOLE_WEB_TOKEN_FILE`, `JCONSOLE_WEB_JMX_PASSWORD_FILE`,
`JCONSOLE_WEB_OIDC_CLIENT_SECRET_FILE`, `JCONSOLE_WEB_METRICS_TOKEN_FILE` (mount the secret at `/run/secrets/...`, or a Kubernetes secret volume). The value
then appears in neither `docker inspect`, `/proc/*/environ` nor the process list. Every other option is a
`JCONSOLE_WEB_*` variable too, so a container needs no command line.

## Audit log

Standard error carries one line per sign-in, failed sign-in (including a wrong `/metrics` token), write and refused write
(`... audit event=write user=alice ip=203.0.113.7 vm=app action=invoke mbean=... operation=gc`). Ship it with your
container logs. Written values are never logged.

## Passwords and secrets

Never put secrets in argv where you can avoid it: use `JCONSOLE_WEB_TOKEN`, `--token-file`, `JCONSOLE_WEB_JMX_PASSWORD`,
`JCONSOLE_WEB_OIDC_CLIENT_SECRET`. Passwords in the users file are PBKDF2-HMAC-SHA256 (600,000 iterations), plain text is rejected.

## Reporting a vulnerability

Use GitHub's private vulnerability reporting, see [SECURITY.md](https://github.com/hbenali/jconsole-web/blob/main/SECURITY.md).
