# jconsole-web

JConsole in your browser: monitor and manage JVMs over JMX from a web UI

## Commands

```sh
mvn -B verify                                   # compile (-Xlint:all -Werror = the lint step) + tests
mvn -B package -DskipTests && java -jar target/jconsole-web-*.jar --no-local   # run it
java -jar target/jconsole-web-*.jar hash-password                              # make a users-file hash
node --test src/test/js/*.test.js               # the page's pure helpers (web/formats.js, web/routes.js)
```

Java 17+ source level, zero runtime dependencies (JDK `HttpServer`, JMX, Attach API, `javax.naming` for LDAP). Keep it that way.

Run the tests, linter and type/vet checks before committing; CI runs them on every push.

## Layout

- `Main`: entry point (parse, validate, start, shutdown hook, `hash-password`). `Config`: options and `validate()` (refuses unsafe combos).
- `WebServer`: all HTTP: routing, security headers, Host/Origin checks, sign-in endpoints per mode, JSON API, SSE `/api/vms/{id}/stream`.
- `Auth` (principals, sessions, token/password/header checks, client address behind proxies), `Throttle`, `UserStore` + `Passwords` (PBKDF2 users file), `Ldap`, `Oidc`, `Cidr`. `Audit`: one log line per sign-in/write. `SerialFilter`: process-wide deserialization allow-list for JMX/RMI data.
- `Config`: options, env vars (`JCONSOLE_WEB_<OPTION>`, merged in front of argv so the command line wins) and `_FILE` secrets (`readSecretFile`). Adding an option means: the `case`, the usage text, and the `ENV_*` lists (a test-less drift check is in the review notes below).
- `Targets`: the JVM list and cached JMX connections (self, Attach API, `--target`, browser-added). `Metrics`: Overview/Memory/Threads/Summary via platform MXBeans. `MBeans`: tree, attributes, set, invoke. `Values`: JMX value <-> JSON. `Json`: tiny writer/parser.
- `src/main/resources/web/`: the UI, plain files, no build step, CSP-safe (no inline script/style, no `innerHTML`; every JVM-provided string goes through `textContent`). `login.html` is a template (`@@HINT@@`, `@@FIELDS@@`, `@@ERROR@@`).
- Tests: JUnit 5; `WebServerTest` and `AuthTest` start the real server in-process (`-p 0`, own JVM as target); `AuthTest` also runs a fake OpenID provider.

## Conventions and gotchas

- **Auth is on in every mode but `none`, and `none` refuses a non-loopback bind.** `header` mode is only safe with `--trusted-proxy`; the peer address check is the whole security of that mode (`AuthTest.headerModeTrustsOnlyTheListedProxies`).
- **OIDC session cookie is `SameSite=Strict`, so the callback answers with a `meta refresh` page, not a redirect**: a redirect chain that started on the identity provider would not carry the cookie and loop. The pre-login `jcw_oidc` cookie is `Lax` on purpose. The ID token comes straight from the TLS token endpoint (OIDC Core 3.1.3.7), so its signature is not checked; that is why http issuers are only allowed on loopback.
- **Never build an LDAP DN from raw input** (`Ldap.escapeDn`) and never bind with an empty password (many servers treat it as anonymous and "succeed").
- **One canonical name per account** (`UserStore.canonical`: strip, ASCII `[A-Za-z0-9._@+-]`, lower case) for the users file, LDAP bind, throttle key, audit and `--admin-user` (via `Auth.isAdminCanonical`). Header/OIDC names: `--admin-user` exact, `--allowed-user` with `Auth.foldAscii` only; never `toLowerCase` an identity from another system (U+212A KELVIN SIGN lower-cases to `k`). A directory normalizes the bind DN (case, outer spaces, NBSP, fullwidth letters), so any looser comparison lets `bob `/`ｂｏｂ` bind as bob and miss bob's viewer role (0.4.2; lower-casing alone in 0.4.1 was not enough).
- **An explicit `--oidc-user-claim` has no fallback**: falling back to `preferred_username` (user-chosen on many IdPs) let an unverified-email account take an `--admin-user` identity.
- **Write API requires `--allow-write` AND an admin principal AND `Content-Type: application/json` AND a matching Origin.** The JSON-only rule makes a cross-site form unable to reach it without a CORS preflight, which is never answered.
- **MBean names**: `ObjectName.getCanonicalName()` sorts keys; the UI hierarchy uses `getKeyPropertyListString()` order (`MBeans.orderedKeys`, quoted values may contain commas) with `type` forced first.
- **The read-only JMX role cannot call operations**, so `ThreadMXBean.getThreadInfo` is denied (the Threads tab needs a control role on the target); attribute reads still work.
- **A killed background task kills the servers started in it**: start long-lived test servers with `setsid nohup`.
- Longs above 2^53 are sent as strings (`Json`), JS would silently round them.
- **Env vars/secrets**: every option is `JCONSOLE_WEB_<OPTION>`; secrets also come from `*_FILE`. A secret and its file together is an error (never guess). JMX/OIDC secrets deliberately have no argv option. Never echo a secret in an error message.
- **Deserialization**: the JMX client deserializes whatever the monitored JVM sends, so `SerialFilter` allows only JDK management/RMI types plus limits. Verified against a real remote RMI JVM, local attach and self; if a new feature needs another package, add it to `PATTERN` and re-test against a real remote JVM.
- **Typed connect URLs** are restricted by regex to `service:jmx:rmi://[host]/jndi/rmi://host:port/name` (`Targets.dynamicHost`); never loosen to "starts with service:jmx:" (JNDI/ldap injection, caller-supplied `stub`).
- **Never log written values; sanitize everything client-supplied in log lines** (`Audit.clean`).
- **Thread pool gotcha**: a `ThreadPoolExecutor` only grows past its core size when the queue is full, so the pool is fixed (64) with a bounded queue. `maxReqTime` (10 s) drops stalled requests; do NOT set `maxRspTime`, live streams are long responses (checked: a 42 s stream survives).
- **Bound everything a client or a JMX server controls.** `Values` caps total nodes and characters per response, one `Values.Budget` shared by every attribute (shared references expand; huge BigIntegers are not printed), `Json` caps the response and quotes numbers beyond 2^53, the serial filter caps depth/refs/bytes, the throttle evicts the stalest key instead of ignoring new ones (account keys in their own table), live streams are capped per user, and `Targets` locks per target id and caches a failed connect for 5 s so one hanging JVM cannot block the others.
- **Every write goes through `WritePolicy`** (`--allow-operation` / `--allow-attribute`): invoke, set attribute, GC (`java.lang:type=Memory#gc`) and Flight Recorder actions (`jdk.management.jfr:type=FlightRecorder#startRecording|stopRecording|closeRecording|openStream`). A new write endpoint must name the MBean operation it ends in and call `requireListed`, and `MBeans.detail` reports `allowed` so the UI can disable what is not listed.
- **Flight Recorder (`Jfr`) is admin + `--allow-write` even for reads**, downloads are same-origin only (a GET that clones a running recording), stream in 512 KiB blocks (below the serial filter's array limit) and are capped; a browser can pick only predefined configurations and always gets a size limit. Every recorder call goes through `JmxCalls.bounded(targetId, ...)` (60 s, then `Targets.drop(id, conn)` drops that very connection and closes it in the background): an RMI call has no timeout of its own, and a stopped connector does not even fail an in-flight call. `Main` also sets `sun.rmi.transport.tcp.responseTimeout` (300 s) and `handshakeTimeout` (20 s) unless given; a JMX call can still take a few of these (the JMX client retries once). A failure after the headers throws `WebServer.AbortResponse`, which skips `ex.close()` so the client sees a broken transfer, never a short complete file.
- **Calls to a JVM go through `JmxCalls`** with the target id: `SHARED` (64 threads, used by JFR, dcmd and thread compare) and a separate pool per `Prometheus`, each capping running calls per JVM at 8, stuck ones included, so one hung JVM cannot turn away the calls to the others. A call cut short by a request's own time budget (download deadline, thread compare's 25 s) must not run `onStuck`: the JVM answers, only slowly, and dropping the connection would reset every user's live view.
- **Built-in TLS (`Tls`)**: `--tls-cert`/`--tls-key` (PEM chain leaf first, unencrypted PKCS#8 key, parsed by hand, no deps) make `WebServer` an `HttpsServer` (TLS 1.3/1.2, ECDHE+AEAD only via `Tls.serverParameters`); TLS on means `Secure` `__Host-` cookies, HSTS, https-only Origin, an https `--public-url` (refused otherwise), and no client-initiated renegotiation. PEM is read line by line (`Tls.blocks`, linear; a regex was quadratic on junk files). Checked at start (key/cert match, validity), read once (restart to renew). JDK clients refuse TLS 1.1 themselves, so `TlsTest` checks the server's parameters and a CBC-only handshake, not just a 1.1 handshake.
- **`/metrics` (`Prometheus`) has exactly one way in: `Auth.metricsBearerOk`** (its own token, every mode; never a session, Basic or the UI token; wrong tokens throttled per ip under their own `metrics:` key, so they never lock UI sign-ins or the other way round, and audited, successes not). It reads only self and `--target` JVMs, one call per JVM on its own `JmxCalls` pool (8 s, under Prometheus' default 10 s scrape timeout), skips a JVM whose last call is still stuck, caches the output 5 s with one collection at a time, and caps names, label length, series and bytes; off, it must stay indistinguishable from an unknown path.
- **The API is described in `web/openapi.json`** (OpenAPI 3.1, served at `GET /api/openapi.json`). `OpenApiTest` fails when the router matches a path segment the spec lacks (it scans `WebServer.java` for `seg[N].equals`/`what.equals`/`path.equals` literals) or a described operation hits the router's own "not found"; so a new route means a new spec entry (a required query parameter needs an `example`). `info.version` must equal the pom version: the version bump commit updates both. No Swagger UI is bundled (third-party code, and it needs a looser CSP).
- **URL routes live in the fragment (`web/routes.js`)**: `#<vm>[/<tab>[/<mbean or thread id>]]`, `#/dashboard`; pure parse/format (node-tested), never thrown on, `#token=` is not a route (login.js consumes it). User navigation `pushState`s (no `hashchange`, so no loop); `hashchange` (Back, Forward, edited links) runs `applyRoute`, which corrects unknown JVMs/tabs in place with `replaceState` but never rewrites an entry it came back to. A new tab goes in `routes.js` `TABS` and `TAB_TITLES` in app.js.
- **Value formatting runs in the page (`web/formats.js`)**: pure string functions, no DOM, no `DOMParser`/`JSON.parse` round-trips for display (XML entities are never expanded, numbers beyond 2^53 keep their digits); app.js renders the result with `textContent` only. Values over 1 MiB are not examined. The server sends one string value up to `Values.MAX_STRING` (256 K chars) inside the per-response budget.
- **Diagnostic commands (`Dcmd`) have two tiers**: the fixed `Dcmd.SAFE` list (exact option strings only) is a read for every signed-in user; every other command is a write through `requireListed` as `com.sun.management:type=DiagnosticCommand#<operation>`. The JVM supplies both the command name and the operation, so `Dcmd.list` drops a command whose operation is not `Dcmd.operationFor(name)` (HotSpot's own naming): otherwise a JVM could offer any operation under a safe name. Its POST is the only POST that skips `requireWrite` in `vm()`, so `dcmd()` calls `requireJson` itself (same-origin is checked in `route()`). Never add a command to `SAFE` that writes files, pauses the JVM for long (GC.class_histogram runs a full GC), or prints more than the UI shows (VM.info prints the environment).
- **Thread dump comparison (`ThreadCompare`) holds a worker for seconds**: at most 2 at once (429), 25 s per request whatever the call timeout, 2000 threads / 32 frames / bounded text per sample; it is a viewer read.
- **Notifications (`Notifications`) are a stream per MBean subscription** (`GET notifications?name=`): a viewer read that takes a live stream slot (`takeStream`/`releaseStream`, shared with `/stream`), subscribes with one bounded call (409 not a broadcaster, 404 no MBean), converts each notification in the listener with a small `Values.Budget(nodes, chars, maxString)` into a bounded queue (overflow counted as `dropped`), and removes the listener in the background when the stream ends (the next write after the browser leaves fails; keep-alive every 15 s). The JMX client reports notifications it cannot deserialize (application classes in user data, refused by the serial filter) as `NOTIFS_LOST`: shown as `lost`, and `Main` lowers the `javax.management.remote.misc` logger to SEVERE (held in a static field) or each one logs a warning. Never `toString()` a notification source: for this JVM it is the MBean object itself.
- **GC events (`GcEvents`) ride on the Overview stream**: listeners on the collectors for the stream's lifetime, `gcEvents` in each sample (null when the JVM sends none). `pause` is false for ZGC/Shenandoah "Cycles" (concurrent); a duration of 0 is below the JVM's 1 ms resolution (the page says `< 1 ms`). Read items with `containsKey` first: `CompositeData.get` throws for a missing key.
- **All JVMs (`Dashboard`) never attaches**: a local JVM is read only when `Targets.isOpen`; own `JmxCalls` pool, 5 s per JVM, stuck JVMs skipped, cached 3 s, one collection at a time (Prometheus' pattern; it reuses `Prometheus.attr/part/number/names/deadlocked`).
- **Watched attributes (`Watch`, `GET values?q=`)**: JSON list of {name, attribute, key?}, at most 32, one `getAttributes` per MBean, 10 s bound (polled by the page every interval). Charts live in the browser (`localStorage` per JVM id).
- **Snapshot (`Snapshot`, `GET snapshot`)**: `downloadFromThisApp` like JFR downloads, 2 at once, 90 s for all parts together; a part cut by that deadline does not run `onStuck`. Each part wraps checked exceptions itself: `JmxCalls` reports any non-IO checked exception as a lost connection. Redaction is by name (`SECRET_NAME`, not bare `auth`/`session`: `jmxremote.authenticate=false` must stay visible), plus URL passwords and `sun.java.command` arguments.
- **Basic auth creates no sessions** (a polling client without a cookie jar would grow the table); a verified header is cached 60 s by its hash.
- **Failed-login keys are per client address; behind a trusted proxy the address is the nearest untrusted `X-Forwarded-For` hop** (`Auth.clientAddress`), otherwise one attacker would lock out every user.
- **`pkill -f`/`pgrep -f` patterns match the shell that runs them** (exit 144 kills the command): use `[j]ava`-style patterns or PIDs.
- **A mutation that does not compile looks like a "missed" mutation**; check for compile errors when mutation-testing.
- **SBOM**: `cyclonedx-maven-plugin` (CycloneDX 1.6 JSON+XML) runs at `package`; the release job checks the tag equals the pom version (the file names carry it), checksums jar+SBOMs, attests them and binds the SBOM to the jar with `attest-sbom`.
- **Security tests fail without the fix.** Every auth/injection/resource-limit fix ships with a regression test that was seen failing first (the trusted-proxy, nonce and state-binding checks were mutation-tested).
- **Verify behaviour end to end, not just in unit tests.** Real server + a real browser (headless Chrome over CDP works) caught the clipped chart axis and the wrong MBean nesting that unit tests could not.
- **Library upgrades change semantics silently.** After a major bump, run the real program and compare behaviour, not just the test suite.
- **Don't trust a helper's name.** Read what a function does for the *invalid* case.
- Keep dependencies minimal; prefer a small in-repo helper over a new package.

- **Security tests fail without the fix.** Every auth/injection/resource-limit fix ships with a regression test that was seen failing first.
- **Verify behaviour end to end, not just in unit tests.** Several real bugs here (an auth bypass, inverted flag defaults, an error message split across chunks) passed the unit tests; they surfaced only when running the real binary/server and a browser.
- **Library upgrades change semantics silently.** After a major bump, run the real program and compare behaviour, not just the test suite.
- **Don't trust a helper's name.** E.g. a "signed cookie" parser returns unsigned values unchanged; read what a function does for the *invalid* case.
- Keep dependencies minimal; prefer a small in-repo helper over a new package.

## Security checks and GitHub config

- Explicit CodeQL (`.github/workflows/codeql.yml` + `.github/codeql/codeql-config.yml`: the project language plus the Actions workflows, `security-extended`). GitHub's *default setup* for code scanning must be switched off, because advanced and default setup can't coexist.
- Trivy (`.github/workflows/trivy.yml`, `.trivyignore.yaml`): exceptions need a written reason.
- OpenSSF Scorecard (`.github/workflows/scorecard.yml`). Process findings that don't apply to a solo-maintained repo (code review, fuzzing, best-practices badge) are dismissed with a comment, not left open.
- Every third-party GitHub Action is pinned to a **commit SHA** (version in a comment) and the repo enforces it (`sha_pinning_required`); Dependabot keeps them current. Workflow tokens are read-only by default; give a job write access only if it needs it, with a comment saying why.
- `SECURITY.md` policy; GitHub private vulnerability reporting enabled; issue and PR templates in `.github/`.
- **Always check open Dependabot and code-scanning alerts before and after releases:**

  ```sh
  gh api repos/hbenali/jconsole-web/dependabot/alerts -q '[.[]|select(.state=="open")]|length'
  gh api 'repos/hbenali/jconsole-web/code-scanning/alerts?state=open' -q length
  ```

## Releasing

See `RELEASING.md`. The bump commit also sets `info.version` in `web/openapi.json` (`OpenApiTest` checks it). Summary: signed tag (`git tag -s`); the tag workflow builds everything and creates a **draft** release (releases are immutable once published, so assets can't be added later); then publish it with notes: `gh release edit X.Y --title X.Y --notes-file notes.md --draft=false`.

Lessons: don't remove `contents: write` from a workflow job that pushes commits (a "least privilege" cleanup broke a release step); a workflow change that only runs on tags can't be tested without releasing, so keep such changes small and re-check them on the next release.

## Docs

`docs/wiki/` is the source of truth for the GitHub wiki (published by `.github/workflows/wiki.yml` on every change; edits made in the wiki UI are overwritten). GitHub only creates the wiki repository when its first page is created once in the web UI.

## UI notes
- `theme.js` is loaded from `<head>` (CSP forbids inline scripts) so the saved theme applies before first paint; `#theme` is filled with a System/Light/Dark radiogroup. Dark variables exist twice in `style.css` (media query for auto, `[data-theme=dark]` for the manual pick): change both.
- Header controls toggled by `/api/info` (`hidden`) and the `#theme`/`#who` chips reserve space via CSS (`:empty`, mobile `[hidden]` rule) to avoid layout shift; keep that when adding header items.
- Accessibility (WCAG 2.2 AA, axe-core clean on every tab in both themes at 320 to 1400 px): text uses `--t-ok/--t-warn/--t-info/--t-bad` (4.5:1 on the panel and on their own 14% tint), never the chart colours `--c1..--c4`; each tab panel starts with a `.sr-only` h2 so headings go h1 > h2 > h3; tables and `pre` that scroll get `tabindex=0` only while they overflow (`markScrollers`, MutationObserver); toggles keep a fixed name and carry their state in `aria-pressed` (with a visible pressed style); clickable rows and tree leaves are at least 24 px high (2.5.8). Content filled in after load reserves its space (state chips are static, status lines have a min-height, the footer starts below the fold) so CLS stays near 0.
- Lighthouse (desktop and mobile, every tab via its `#route`) is 100 for accessibility, best practices and SEO, performance 100 desktop / 99 mobile (simulated slow-4G first paint); the bf-cache audit fails on purpose (`Cache-Control: no-store`). Run it with `--extra-headers` `Authorization: Bearer <token>` or it audits the sign-in page.
- Coverage: `mvn package` writes `target/site/jacoco`.
- Docker: JVM flags come from `JCONSOLE_WEB_JAVA_OPTS` through a `sh -c` entrypoint.
- Fuzzing: `ParserFuzzTest` (Jazzer, test scope; its JUnit 5.9 transitives are excluded in the pom). `mvn test` only replays the seeds in `src/test/resources/.../ParserFuzzTestInputs`; `JAZZER_FUZZ=1 mvn test -Dtest=ParserFuzzTest` really fuzzes (CI job `fuzz`). A new parser of untrusted text gets a target.
- The `main` ruleset blocks deletion and force-push (never rewrite published history; fix forward).
- 0.3.1 fixes (AI scan findings, each with a regression test seen failing first): OIDC e-mail needs `email_verified: true` and is not an identity otherwise; a users-file sign-in is a `Principal` with a `credential` (the hash) and `Auth.fromSession` re-checks it; LDAP sign-ins honour an explicit file role; `Values.toJson` has a 20000-node budget; the token link uses the URL fragment (`login.js`), `/?token=` is gone. Alert #14 (X-Forwarded-For) is a docs matter: the proxy must append.
