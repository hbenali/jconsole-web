package io.github.hbenali.jconsoleweb;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import io.github.hbenali.jconsoleweb.Auth.AuthException;
import io.github.hbenali.jconsoleweb.Auth.Principal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.management.InstanceNotFoundException;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;

/** HTTP layer: static UI, sign-in for every auth mode, JSON API, server-sent events. */
final class WebServer {
    private static final String SESSION_NAME = "jcw_session";
    private static final String OIDC_NAME = "jcw_oidc";
    private static final int MAX_BODY = 64 * 1024;
    private static final int MAX_STREAMS = 16;
    private static final Set<String> STATIC = Set.of("app.js", "formats.js", "routes.js", "theme.js", "login.js", "style.css", "favicon.svg");

    private final Config cfg;
    private final Targets targets;
    private final Auth auth;
    private final Map<String, byte[]> assets = new ConcurrentHashMap<>();
    private final AtomicInteger streams = new AtomicInteger();
    /** Which writes --allow-write permits (--allow-operation / --allow-attribute). */
    private final WritePolicy policy;
    /** GET /metrics; null when no metrics token is configured (the path is then unknown, 404). */
    private final Prometheus prometheus;
    /** GET /api/dashboard: the vital signs of every JVM, cached and bounded on its own pool. */
    private final Dashboard dashboard;
    /** Snapshots being taken at a time: each reads a JVM for seconds (a thread dump among other things). */
    private final java.util.concurrent.Semaphore snapshots = new java.util.concurrent.Semaphore(2);
    /** Flight recording downloads at a time: each holds a worker and reads the JVM for as long as it takes. */
    private final java.util.concurrent.Semaphore jfrDownloads = new java.util.concurrent.Semaphore(2);
    /** Diagnostic commands running at a time, server-wide: some pause the JVM (a thread dump, a heap histogram). */
    private final java.util.concurrent.Semaphore dcmdRuns = new java.util.concurrent.Semaphore(MAX_DCMD_RUNS);
    static final int MAX_DCMD_RUNS = 4;
    /** Thread dump comparisons at a time: each holds a worker for up to {@link ThreadCompare#maxRequestMs}. */
    private final java.util.concurrent.Semaphore threadSamplers = new java.util.concurrent.Semaphore(2);
    /** Open live streams per user (or per client address where all share one identity), see {@link #streamOwner}. */
    private final Map<String, AtomicInteger> streamsPerUser = new ConcurrentHashMap<>();
    private static final int MAX_STREAMS_PER_USER = 4;
    private final Set<String> allowedHosts = new HashSet<>();
    private final Set<String> allowedOrigins = new HashSet<>();
    private final boolean enforceHost;
    private final boolean secureCookies;
    /** Built-in TLS (--tls-cert/--tls-key), or null for plain http. */
    private final Tls tls;
    /** __Host- cookies (Secure, Path=/, no Domain) cannot be set or overwritten by a sibling subdomain. */
    private final String sessionCookieName;
    private final String oidcCookieName;
    private HttpServer http;
    private ExecutorService pool;

    WebServer(Config cfg, Targets targets) {
        this.cfg = cfg;
        this.targets = targets;
        this.auth = new Auth(cfg);
        this.policy = WritePolicy.of(cfg.allowOperations, cfg.allowAttributes);
        this.prometheus = cfg.metricsToken == null ? null : new Prometheus(cfg, targets);
        this.dashboard = new Dashboard(targets);
        boolean loopback = Config.isLoopback(cfg.host);
        // DNS-rebinding guard: only when we are loopback-only or the operator listed names.
        this.enforceHost = loopback || !cfg.allowedHosts.isEmpty();
        allowedHosts.addAll(cfg.allowedHosts);
        allowedOrigins.addAll(cfg.allowedOrigins);
        if (cfg.tlsCert != null && cfg.tls == null) {
            cfg.validate(); // loads and checks the certificate and key
        }
        this.tls = cfg.tls;
        // served over TLS here, or (per the public URL) by a TLS proxy in front: either way the browser sees https
        boolean secure = tls != null;
        if (cfg.publicUrl != null) {
            URI u = URI.create(cfg.publicUrl);
            allowedHosts.add((u.getPort() >= 0 ? u.getHost() + ":" + u.getPort() : u.getHost()).toLowerCase(Locale.ROOT));
            allowedHosts.add(u.getHost().toLowerCase(Locale.ROOT));
            // an Origin header is scheme://host[:port], never a path: the public URL's path is not part of it
            // ... and a browser leaves out the scheme's default port
            boolean defaultPort = u.getPort() < 0 || (u.getPort() == 443 && "https".equalsIgnoreCase(u.getScheme()))
                    || (u.getPort() == 80 && "http".equalsIgnoreCase(u.getScheme()));
            allowedOrigins.add((u.getScheme() + "://" + u.getHost() + (defaultPort ? "" : ":" + u.getPort()))
                    .toLowerCase(Locale.ROOT));
            secure |= "https".equals(u.getScheme());
        }
        this.secureCookies = secure;
        // Over https the cookies are always __Host- (Path=/): a sibling subdomain can neither set nor overwrite them,
        // which a __Secure- cookie scoped to the base path would allow. The base path goes into the name instead, so
        // two instances under different prefixes of one host keep separate sessions.
        String suffix = cookieSuffix(cfg.basePath);
        String cp = secure ? "__Host-" : "";
        this.sessionCookieName = cp + SESSION_NAME + suffix;
        this.oidcCookieName = cp + OIDC_NAME + suffix;
        if (loopback) {
            allowedHosts.addAll(List.of("localhost", "127.0.0.1", "[::1]"));
        }
        allowedHosts.add(cfg.host.toLowerCase(Locale.ROOT));
    }

    void start() throws IOException {
        // Slow-client limits: give up on a request that is not fully received within 10 s (response time is left
        // unlimited on purpose, live streams are long responses). Read when the first server is created. A partial
        // request holds a worker until then, so a client opening ~64 of them stalls the server for that long: keep it
        // short, and put a request-buffering reverse proxy in front of any exposed deployment.
        System.setProperty("sun.net.httpserver.maxReqTime", "10");
        System.setProperty("sun.net.httpserver.idleInterval", "30");
        InetSocketAddress addr = new InetSocketAddress(cfg.host, cfg.port);
        if (tls != null) {
            HttpsServer https = HttpsServer.create(addr, 128);
            https.setHttpsConfigurator(new HttpsConfigurator(tls.context()) {
                @Override
                public void configure(HttpsParameters params) {
                    params.setSSLParameters(Tls.serverParameters(getSSLContext()));
                }
            });
            http = https;
        } else {
            http = HttpServer.create(addr, 128);
        }
        // A fixed pool with a bounded queue (a pool with a queue only grows past its core size once the queue is full):
        // a flood of slow connections cannot create unbounded threads; excess work is dropped.
        ThreadPoolExecutor tp = new ThreadPoolExecutor(64, 64, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(1024), r -> {
            Thread t = new Thread(r, "http");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.DiscardPolicy());
        tp.allowCoreThreadTimeOut(true);
        pool = tp;
        http.setExecutor(pool);
        http.createContext("/", this::handle);
        http.start();
    }

    int port() {
        return http.getAddress().getPort();
    }

    void stop() {
        if (http != null) {
            http.stop(0);
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    // ---- request entry ----------------------------------------------------

    private void handle(HttpExchange ex) throws IOException {
        boolean aborted = false;
        try {
            securityHeaders(ex.getResponseHeaders());
            if (tls != null) {
                // every response on this port went over TLS. No includeSubDomains/preload: other services on sibling
                // names are not ours to decide for.
                ex.getResponseHeaders().set("Strict-Transport-Security", "max-age=31536000");
            }
            if (ex.getRequestURI().getRawPath().equals("/healthz")) {
                // container health checks: no sign-in, no Host check, outside the base path; says nothing but "ok"
                if (ex.getRequestMethod().equals("GET") || ex.getRequestMethod().equals("HEAD")) {
                    send(ex, 200, "text/plain; charset=utf-8", "ok\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    text(ex, 405, "method not allowed");
                }
                return;
            }
            if (enforceHost && !hostAllowed(ex)) {
                text(ex, 421, "unknown Host header (use --allowed-host to add it)");
                return;
            }
            route(ex);
        } catch (AbortResponse a) {
            // no ex.close(): that would end the body properly. The server drops the connection instead.
            aborted = true;
            throw a;
        } catch (Throwable t) {
            try {
                text(ex, 500, "internal error");
            } catch (IOException | RuntimeException ignored) {
                // response already started
            }
        } finally {
            if (!aborted) {
                ex.close();
            }
        }
    }

    private String client(HttpExchange ex) {
        return auth.clientAddress(ex.getRemoteAddress().getAddress(), ex.getRequestHeaders());
    }

    private void route(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod();
        URI uri = ex.getRequestURI();
        String path = uri.getRawPath();
        boolean read = method.equals("GET") || method.equals("HEAD");
        String base = cfg.basePath;
        if (!base.isEmpty()) {
            if (path.equals(base)) {
                redirect(ex, 302, base + "/" + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
                return;
            }
            if (!path.startsWith(base + "/")) {
                text(ex, 404, "not found");
                return;
            }
            path = path.substring(base.length());
        }

        if (path.equals("/login") && method.equals("POST")) {
            login(ex);
            return;
        }
        if (path.equals("/logout") && method.equals("POST")) {
            if (!sameOrigin(ex)) {
                text(ex, 403, "cross-origin request refused");
                return;
            }
            auth.endSession(sessionCookie(ex, sessionCookieName));
            ex.getResponseHeaders().add("Set-Cookie", cookie(sessionCookieName, "", 0, "Strict"));
            redirect(ex, 303, cfg.basePath + "/");
            return;
        }
        if (auth.oidc != null && read && path.equals("/oidc/login")) {
            oidcLogin(ex);
            return;
        }
        if (auth.oidc != null && read && path.equals("/oidc/callback")) {
            oidcCallback(ex);
            return;
        }
        if (path.equals("/metrics") && prometheus != null) {
            metrics(ex, read);
            return;
        }
        if (path.startsWith("/api/")) {
            Principal who;
            try {
                who = principal(ex);
            } catch (AuthException e) {
                json(ex, e.status, Json.obj("error", e.getMessage()));
                return;
            }
            if (who == null) {
                if (auth.mode.equals("basic")) {
                    ex.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"jconsole-web\", charset=\"UTF-8\"");
                }
                json(ex, 401, Json.obj("error", "sign in required"));
                return;
            }
            if (!read && !sameOrigin(ex)) {
                json(ex, 403, Json.obj("error", "cross-origin request refused"));
                return;
            }
            api(ex, path.substring(5), method, who);
            return;
        }
        if (!read) {
            text(ex, 405, "method not allowed");
            return;
        }
        if (path.equals("/")) {
            index(ex);
            return;
        }
        String name = path.substring(1);
        if (STATIC.contains(name)) {
            asset(ex, name, 200);
            return;
        }
        text(ex, 404, "not found");
    }

    /** The page at "/": the app when signed in, otherwise whatever the mode needs to sign in. */
    private void index(HttpExchange ex) throws Exception {
        Principal who;
        try {
            who = principal(ex);
        } catch (AuthException e) {
            text(ex, e.status, e.getMessage());
            return;
        }
        if (who != null) {
            asset(ex, "index.html", 200);
            return;
        }
        switch (auth.mode) {
            case "basic" -> {
                ex.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"jconsole-web\", charset=\"UTF-8\"");
                text(ex, 401, "sign in required");
            }
            case "oidc" -> redirect(ex, 302, cfg.basePath + "/oidc/login");
            default -> loginPage(ex, 200, "");
        }
    }

    // ---- who is calling -----------------------------------------------------

    /** The signed-in user, or null. Throws for failures that deserve their own status (proxy mode, throttling). */
    private Principal principal(HttpExchange ex) throws AuthException {
        switch (auth.mode) {
            case "none":
                return new Principal("anonymous", auth.isAdmin("anonymous", null));
            case "header":
                return auth.fromHeader(ex.getRemoteAddress().getAddress(), ex.getRequestHeaders());
            default:
                break;
        }
        Principal p = auth.fromSession(sessionCookie(ex, sessionCookieName));
        if (p != null) {
            return p;
        }
        String authz = ex.getRequestHeaders().getFirst("Authorization");
        if (auth.mode.equals("token") && authz != null && authz.regionMatches(true, 0, "Bearer ", 0, 7)
                && auth.bearerOk(authz.substring(7).strip(), client(ex))) {
            return new Principal("token", auth.isAdmin("token", null));
        }
        if (auth.mode.equals("basic")) {
            return auth.verifyBasic(authz, client(ex));
        }
        return null;
    }

    // ---- security ---------------------------------------------------------

    private static void securityHeaders(Headers h) {
        h.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; "
                + "img-src 'self' data:; connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Cross-Origin-Opener-Policy", "same-origin");
        h.set("Cross-Origin-Resource-Policy", "same-origin");
        h.set("Cache-Control", "no-store");
    }

    private boolean hostAllowed(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null) {
            return false;
        }
        h = h.toLowerCase(Locale.ROOT);
        if (allowedHosts.contains(h)) {
            return true;
        }
        int colon = h.lastIndexOf(':');
        if (colon > 0 && h.indexOf(']') < colon) {
            h = h.substring(0, colon);
        }
        return allowedHosts.contains(h);
    }

    /** CSRF guard for state-changing requests: Origin must match Host (or a configured origin). */
    private boolean sameOrigin(HttpExchange ex) {
        Headers h = ex.getRequestHeaders();
        String origin = h.getFirst("Origin");
        if (origin != null) {
            if (origin.equals("null")) {
                // Browsers send "Origin: null" for form posts made under Referrer-Policy: no-referrer. Only the
                // browser-set Sec-Fetch-Site tells those apart from a post by another site (sandboxed iframe, data: page).
                return "same-origin".equals(h.getFirst("Sec-Fetch-Site"));
            }
            if (allowedOrigins.contains(origin.toLowerCase(Locale.ROOT))) {
                return true;
            }
            try {
                URI o = URI.create(origin);
                if (tls != null && !"https".equalsIgnoreCase(o.getScheme())) {
                    return false; // this port speaks only https: an http origin with the same host:port is another site
                }
                String host = o.getHost() == null ? "" : o.getHost();
                String authority = o.getPort() >= 0 ? host + ":" + o.getPort() : host;
                if (host.contains(":")) {
                    authority = "[" + host + "]" + (o.getPort() >= 0 ? ":" + o.getPort() : "");
                }
                String reqHost = h.getFirst("Host");
                return reqHost != null && authority.equalsIgnoreCase(reqHost);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        String site = h.getFirst("Sec-Fetch-Site");
        return site == null || site.equals("same-origin") || site.equals("none");
    }

    private String sessionCookie(HttpExchange ex, String name) {
        List<String> cookies = ex.getRequestHeaders().get("Cookie");
        if (cookies == null) {
            return null;
        }
        for (String line : cookies) {
            for (String part : line.split(";")) {
                String p = part.strip();
                if (p.startsWith(name + "=")) {
                    return p.substring(name.length() + 1);
                }
            }
        }
        return null;
    }

    private String cookie(String name, String value, long maxAge, String sameSite) {
        String path = secureCookies || cfg.basePath.isEmpty() ? "/" : cfg.basePath; // __Host- requires Path=/
        return name + "=" + value + "; Path=" + path + "; HttpOnly; SameSite=" + sameSite + "; Max-Age=" + maxAge
                + (secureCookies ? "; Secure" : "");
    }

    // ---- sign-in ------------------------------------------------------------

    private void login(HttpExchange ex) throws IOException {
        if (!auth.mode.equals("token") && !auth.mode.equals("form")) {
            text(ex, 404, "not found");
            return;
        }
        if (!sameOrigin(ex)) {
            text(ex, 403, "cross-origin request refused");
            return;
        }
        String ct = mediaType(ex);
        String body = readBody(ex);
        Map<String, String> in = new LinkedHashMap<>();
        boolean form = ct.equals("application/x-www-form-urlencoded");
        if (form) {
            for (String k : List.of("token", "username", "password")) {
                String v = formParam(body, k);
                if (v != null) {
                    in.put(k, v);
                }
            }
        } else if (ct.equals("application/json")) {
            try {
                if (Json.parse(body) instanceof Map<?, ?> m) {
                    for (String k : List.of("token", "username", "password")) {
                        if (m.get(k) instanceof String s) {
                            in.put(k, s);
                        }
                    }
                }
            } catch (Json.ParseException e) {
                // treated as missing credentials
            }
        }
        Principal p = null;
        String error = "Wrong token.";
        try {
            if (auth.mode.equals("token")) {
                p = auth.verifyToken(in.get("token"), client(ex));
            } else {
                error = "Wrong user name or password.";
                p = auth.verifyPassword(in.get("username"), in.get("password"), client(ex));
            }
        } catch (AuthException e) {
            if (e.status == 429) {
                ex.getResponseHeaders().set("Retry-After", "60");
            }
            if (form) {
                loginPage(ex, e.status, e.getMessage());
            } else {
                json(ex, e.status, Json.obj("error", e.getMessage()));
            }
            return;
        }
        if (p == null) {
            if (form) {
                loginPage(ex, 401, error);
            } else {
                json(ex, 401, Json.obj("error", error.toLowerCase(Locale.ROOT)));
            }
            return;
        }
        ex.getResponseHeaders().add("Set-Cookie", cookie(sessionCookieName, auth.newSession(p), Auth.SESSION_MS / 1000, "Strict"));
        if (form) {
            redirect(ex, 303, cfg.basePath + "/");
        } else {
            json(ex, 200, Json.obj("ok", true));
        }
    }

    private void loginPage(HttpExchange ex, int status, String error) throws IOException {
        String fields;
        String hint;
        if (auth.mode.equals("token")) {
            hint = "Enter the access token printed in the terminal where the server was started.";
            fields = "<label for=\"token\">Access token</label>"
                    + "<input id=\"token\" name=\"token\" type=\"password\" autofocus required minlength=\"8\" autocomplete=\"off\">";
        } else {
            hint = "Sign in with your account.";
            fields = "<label for=\"username\">User name</label>"
                    + "<input id=\"username\" name=\"username\" type=\"text\" autofocus required autocomplete=\"username\">"
                    + "<label for=\"password\">Password</label>"
                    + "<input id=\"password\" name=\"password\" type=\"password\" required autocomplete=\"current-password\">";
        }
        String page = new String(resource("login.html"), StandardCharsets.UTF_8)
                .replace("@@HINT@@", hint).replace("@@FIELDS@@", fields).replace("@@ERROR@@", escape(sentence(error)));
        send(ex, status, "text/html; charset=utf-8", page.getBytes(StandardCharsets.UTF_8));
    }

    /** "wrong token" -> "Wrong token." for display on the sign-in page. */
    private static String sentence(String s) {
        if (s.isEmpty()) {
            return s;
        }
        String t = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        return t.endsWith(".") ? t : t + ".";
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void oidcLogin(HttpExchange ex) throws IOException {
        // each start stores a pending login: count them per client so one client cannot fill the table
        String ip = "oidc:" + Auth.throttleAddress(client(ex));
        if (auth.throttle.blocked(ip)) {
            ex.getResponseHeaders().set("Retry-After", "60");
            text(ex, 429, "too many sign-in attempts, wait a minute");
            return;
        }
        auth.throttle.fail(ip);
        try {
            Oidc.Login l = auth.oidc.begin();
            // Lax so the browser sends it back on the redirect from the identity provider
            ex.getResponseHeaders().add("Set-Cookie", cookie(oidcCookieName, l.state(), 600, "Lax"));
            redirect(ex, 302, l.redirectUrl());
        } catch (Oidc.OidcException e) {
            text(ex, 502, "sign-in is unavailable: " + e.getMessage());
        }
    }

    private void oidcCallback(HttpExchange ex) throws IOException {
        URI uri = ex.getRequestURI();
        String state = queryParam(uri, "state");
        String code = queryParam(uri, "code");
        String bound = sessionCookie(ex, oidcCookieName);
        ex.getResponseHeaders().add("Set-Cookie", cookie(oidcCookieName, "", 0, "Lax"));
        if (queryParam(uri, "error") != null) {
            text(ex, 403, "the identity provider refused the sign-in");
            return;
        }
        if (state == null || code == null || bound == null
                || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8), bound.getBytes(StandardCharsets.UTF_8))) {
            text(ex, 400, "invalid sign-in response, start again at /");
            return;
        }
        try {
            String name = auth.oidc.authorize(auth.oidc.complete(code, state));
            Audit.event("login", name, client(ex), "mode=oidc");
            Principal p = new Principal(name, auth.isAdmin(name, null));
            ex.getResponseHeaders().add("Set-Cookie", cookie(sessionCookieName, auth.newSession(p), Auth.SESSION_MS / 1000, "Strict"));
            // A page that navigates by itself, instead of a redirect: the session cookie is Strict and
            // a redirect chain that began on the identity provider's site would not carry it.
            send(ex, 200, "text/html; charset=utf-8",
                    ("<!doctype html><meta charset=\"utf-8\"><meta http-equiv=\"refresh\" content=\"0;url=" + cfg.basePath + "/\">"
                            + "<title>Signing in</title><a href=\"" + cfg.basePath + "/\">Continue</a>").getBytes(StandardCharsets.UTF_8));
        } catch (Oidc.OidcException e) {
            Audit.event("login-failed", "-", client(ex), "mode=oidc reason=" + e.getMessage());
            text(ex, 403, e.getMessage());
        }
    }

    // ---- Prometheus ---------------------------------------------------------

    /**
     * GET /metrics: Prometheus text format for this JVM and the --target JVMs. Only the metrics bearer token opens it
     * (never a session cookie or Basic credentials, so a page in a signed-in browser cannot read it). Successful
     * scrapes are not audited (one every few seconds); wrong tokens are, and count like failed sign-ins.
     */
    private void metrics(HttpExchange ex, boolean read) throws IOException {
        if (!read) {
            ex.getResponseHeaders().set("Allow", "GET, HEAD");
            text(ex, 405, "method not allowed");
            return;
        }
        boolean ok;
        try {
            ok = auth.metricsBearerOk(ex.getRequestHeaders().getFirst("Authorization"), client(ex));
        } catch (AuthException e) {
            if (e.status == 429) {
                ex.getResponseHeaders().set("Retry-After", "60");
            }
            text(ex, e.status, e.getMessage());
            return;
        }
        if (!ok) {
            ex.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"jconsole-web metrics\"");
            text(ex, 401, "metrics token required");
            return;
        }
        send(ex, 200, Prometheus.CONTENT_TYPE, prometheus.scrape());
    }

    // ---- API --------------------------------------------------------------

    private void api(HttpExchange ex, String rest, String method, Principal who) throws Exception {
        String[] seg = rest.split("/");
        for (int i = 0; i < seg.length; i++) {
            seg[i] = URLDecoder.decode(seg[i].replace("+", "%2B"), StandardCharsets.UTF_8);
        }
        try {
            if (seg.length == 1 && seg[0].equals("info") && method.equals("GET")) {
                json(ex, 200, Json.obj("version", Main.version(), "allowWrite", cfg.allowWrite && who.admin(),
                        "allowGc", cfg.allowWrite && who.admin() && policy.mayInvoke(MEMORY, "gc"),
                        "allowConnect", cfg.allowConnect && who.admin(), "intervalMs", cfg.intervalMs,
                        "user", who.name(), "auth", auth.mode, "canSignOut", auth.canSignOut()));
                return;
            }
            if (seg.length == 1 && seg[0].equals("vms") && method.equals("GET")) {
                List<Object> out = new java.util.ArrayList<>();
                for (Targets.Vm v : targets.list()) {
                    out.add(targets.describe(v));
                }
                json(ex, 200, out);
                return;
            }
            if (seg.length == 1 && seg[0].equals("openapi.json") && method.equals("GET")) {
                // the API description (src/main/resources/web/openapi.json; OpenApiTest keeps it in step with this router)
                send(ex, 200, "application/json; charset=utf-8", resource("openapi.json"));
                return;
            }
            if (seg.length == 1 && seg[0].equals("dashboard") && method.equals("GET")) {
                json(ex, 200, Json.obj("vms", dashboard.rows()));
                return;
            }
            if (seg.length == 2 && seg[0].equals("vms") && seg[1].equals("connect") && method.equals("POST")) {
                connectDynamic(ex, who);
                return;
            }
            if (seg.length >= 2 && seg[0].equals("vms") && seg[1].matches("[A-Za-z0-9]{1,24}")) {
                vm(ex, seg, method, who);
                return;
            }
            json(ex, 404, Json.obj("error", "not found"));
        } catch (Targets.TargetException e) {
            json(ex, e.status, Json.obj("error", e.getMessage()));
        } catch (IllegalArgumentException | Json.ParseException e) {
            json(ex, 400, Json.obj("error", e.getMessage()));
        }
    }

    private void connectDynamic(HttpExchange ex, Principal who) throws Exception {
        requireAdmin(who);
        requireJson(ex);
        Map<String, Object> body = jsonBody(ex);
        audit(ex, who, "connect", "url=" + str(body, "url"));
        String id = targets.addDynamic(str(body, "name"), str(body, "url"));
        try {
            targets.getWithCredentials(id, str(body, "user"), str(body, "password"));
        } catch (Targets.TargetException e) {
            targets.close(id);
            throw e;
        }
        json(ex, 200, Json.obj("id", id));
    }

    private void vm(HttpExchange ex, String[] seg, String method, Principal who) throws Exception {
        String id = seg[1];
        if (seg.length == 2 && method.equals("DELETE")) {
            requireAdmin(who);
            targets.close(id);
            json(ex, 200, Json.obj("ok", true));
            return;
        }
        if (seg.length < 3) {
            json(ex, 404, Json.obj("error", "not found"));
            return;
        }
        String what = seg[2];
        boolean get = method.equals("GET");
        boolean post = method.equals("POST");
        if (!get && !post) {
            json(ex, 405, Json.obj("error", "method not allowed"));
            return;
        }
        // A diagnostic command POST checks for itself: the safe ones are reads that every user may run (the same-origin
        // check in route() still applies to them), the others are writes. Every other POST is a write.
        if (post && !what.equals("dcmd")) {
            try {
                requireWrite(ex, who);
            } catch (Targets.TargetException e) {
                audit(ex, who, "write-denied", "vm=" + id + " action=" + what + " reason=" + e.getMessage());
                throw e;
            }
        }
        Targets.Conn c = targets.get(id);
        try {
            if (get && what.equals("stream") && seg.length == 3) {
                stream(ex, c, who);
            } else if (get && what.equals("summary")) {
                json(ex, 200, Metrics.summary(c.mbs));
            } else if (get && what.equals("sample")) {
                json(ex, 200, Metrics.sample(c.mbs));
            } else if (get && what.equals("memory")) {
                json(ex, 200, Metrics.memoryPools(c.mbs));
            } else if (get && what.equals("threads") && seg.length == 3) {
                json(ex, 200, Metrics.threads(c.mbs));
            } else if (get && what.equals("threads") && seg.length == 4 && seg[3].equals("dump")) {
                send(ex, 200, "text/plain; charset=utf-8", Metrics.threadDump(c.mbs).getBytes(StandardCharsets.UTF_8));
            } else if (get && what.equals("threads") && seg.length == 4 && seg[3].equals("samples")) {
                threadSamples(ex, id, c);
            } else if (get && what.equals("threads") && seg.length == 4 && seg[3].matches("\\d{1,18}")) {
                Map<String, Object> t = Metrics.thread(c.mbs, Long.parseLong(seg[3]), 100);
                if (t == null) {
                    json(ex, 404, Json.obj("error", "thread has ended"));
                } else {
                    json(ex, 200, t);
                }
            } else if (get && what.equals("mbeans")) {
                json(ex, 200, MBeans.tree(c.mbs));
            } else if (get && what.equals("mbean")) {
                json(ex, 200, MBeans.detail(c.mbs, objectName(queryParam(ex.getRequestURI(), "name")), policy));
            } else if (get && what.equals("notifications") && seg.length == 3) {
                notificationStream(ex, id, c, who, objectName(queryParam(ex.getRequestURI(), "name")));
            } else if (get && what.equals("values") && seg.length == 3) {
                List<Watch.Item> items = Watch.parse(queryParam(ex.getRequestURI(), "q"));
                // polled every few seconds, so bounded well below the stuck limit: a slow getter (the user picks the
                // attribute) times out this poll only and never drops the connection everyone shares
                json(ex, 200, JmxCalls.bounded(id, () -> Watch.read(c.mbs, items), Watch.CALL_MS, () -> { }));
            } else if (get && what.equals("snapshot") && seg.length == 3) {
                snapshot(ex, id, c);
            } else if (what.equals("jfr")) {
                try {
                    jfr(ex, seg, get, c, who);
                } catch (NoClassDefFoundError e) {
                    // a jlink'ed runtime without the jdk.management.jfr module
                    json(ex, 501, Json.obj("error", "this jconsole-web runs on a Java without the jdk.management.jfr module"));
                }
            } else if (what.equals("dcmd") && seg.length == 3) {
                dcmd(ex, post, c, id, who);
            } else if (post && what.equals("gc")) {
                requireListed(ex, who, id, policy.mayInvoke(MEMORY, "gc"), "--allow-operation", "java.lang:type=Memory#gc");
                audit(ex, who, "write", "vm=" + id + " action=gc");
                Metrics.gc(c.mbs);
                json(ex, 200, Json.obj("ok", true));
            } else if (post && what.equals("attribute")) {
                Map<String, Object> b = jsonBody(ex);
                requireListed(ex, who, id, policy.maySet(objectName(str(b, "name")), String.valueOf(str(b, "attribute"))),
                        "--allow-attribute", str(b, "name") + "#" + str(b, "attribute"));
                audit(ex, who, "write", "vm=" + id + " action=set-attribute mbean=" + str(b, "name") + " attribute=" + str(b, "attribute"));
                Object v = MBeans.setAttribute(c.mbs, objectName(str(b, "name")), str(b, "attribute"), b.get("value"));
                json(ex, 200, Json.obj("value", v));
            } else if (post && what.equals("invoke")) {
                Map<String, Object> b = jsonBody(ex);
                requireListed(ex, who, id, policy.mayInvoke(objectName(str(b, "name")), String.valueOf(str(b, "operation"))),
                        "--allow-operation", str(b, "name") + "#" + str(b, "operation"));
                audit(ex, who, "write", "vm=" + id + " action=invoke mbean=" + str(b, "name") + " operation=" + str(b, "operation"));
                Object r = MBeans.invoke(c.mbs, objectName(str(b, "name")), str(b, "operation"),
                        b.get("signature") instanceof List<?> l ? l : null, b.get("params") instanceof List<?> l ? l : null);
                json(ex, 200, Json.obj("result", r));
            } else {
                json(ex, 404, Json.obj("error", "not found"));
            }
        } catch (InstanceNotFoundException e) {
            json(ex, 404, Json.obj("error", "no such MBean"));
        } catch (SecurityException e) {
            json(ex, 403, Json.obj("error", "the JVM denied this: " + e.getMessage()));
        } catch (IOException e) {
            targets.drop(id, c); // this connection: a newer one made meanwhile stays
            json(ex, 502, Json.obj("error", "connection to the JVM lost: " + Targets.rootMessage(e)));
        } catch (IllegalArgumentException | Json.ParseException | Targets.TargetException | AbortResponse e) {
            throw e; // 400, or the status the check chose (403, 404, 409, 413, 429); an abort drops the connection
        } catch (java.lang.reflect.UndeclaredThrowableException e) {
            IOException io = JmxCalls.ioCause(e);
            if (io != null) { // an MXBean proxy method without "throws IOException"
                targets.drop(id, c);
                json(ex, 502, Json.obj("error", "connection to the JVM lost: " + Targets.rootMessage(io)));
            } else {
                json(ex, 500, Json.obj("error", Targets.rootMessage(e)));
            }
        } catch (Exception e) {
            json(ex, 500, Json.obj("error", Targets.rootMessage(e)));
        }
    }

    private static final ObjectName MEMORY = objectName("java.lang:type=Memory");

    /**
     * GET threads/samples?count=N&intervalMs=M: N thread samples M ms apart and what stayed the same (stuck, blocked
     * and hot threads). A read, so viewers may; at most two run at once server-wide, each holds a worker for seconds.
     */
    private void threadSamples(HttpExchange ex, String id, Targets.Conn c) throws Exception {
        URI uri = ex.getRequestURI();
        int count = ThreadCompare.param(queryParam(uri, "count"), "count", ThreadCompare.MIN_COUNT, ThreadCompare.MAX_COUNT,
                ThreadCompare.DEFAULT_COUNT);
        int interval = ThreadCompare.param(queryParam(uri, "intervalMs"), "intervalMs", ThreadCompare.MIN_INTERVAL_MS,
                ThreadCompare.MAX_INTERVAL_MS, ThreadCompare.DEFAULT_INTERVAL_MS);
        if (!threadSamplers.tryAcquire()) {
            throw new Targets.TargetException(429, "too many thread dump comparisons at once; try again in a few seconds", null);
        }
        try {
            json(ex, 200, ThreadCompare.toJson(ThreadCompare.take(c.mbs, id, count, interval, () -> targets.drop(id, c))));
        } finally {
            threadSamplers.release();
        }
    }

    /** Refuses (403, audited) a write that --allow-operation / --allow-attribute does not list. */
    private void requireListed(HttpExchange ex, Principal who, String vm, boolean listed, String option, String what)
            throws Targets.TargetException {
        if (!listed) {
            audit(ex, who, "write-denied", "vm=" + vm + " target=" + what + " reason=not in " + option);
            throw new Targets.TargetException(403, what + " is not in " + option, null);
        }
    }

    /**
     * Flight Recorder: GET jfr (list), POST jfr {action: start|stop|close}, GET jfr/ID/download. Admins only, and only
     * with --allow-write: recordings are actions on the JVM, and their data (environment, arguments, stack traces) is
     * more than a viewer sees. Each action is checked against --allow-operation as the MBean operation it ends in.
     */
    private void jfr(HttpExchange ex, String[] seg, boolean get, Targets.Conn c, Principal who) throws Exception {
        if (!cfg.allowWrite) {
            throw new Targets.TargetException(403, "Flight Recorder needs --allow-write", null);
        }
        requireAdmin(who);
        String vm = seg[1];
        Runnable stuck = () -> targets.drop(vm, c); // a JVM that stopped answering: the next request reconnects
        if (get && seg.length == 3) {
            Map<String, Object> out = new LinkedHashMap<>(JmxCalls.bounded(vm, () -> Jfr.list(c.mbs), stuck));
            // what --allow-operation permits here, so the page shows only the controls that will work
            out.put("allowed", Json.obj("start", policy.mayInvoke(Jfr.NAME, "startRecording"),
                    "stop", policy.mayInvoke(Jfr.NAME, "stopRecording"), "close", policy.mayInvoke(Jfr.NAME, "closeRecording"),
                    "download", policy.mayInvoke(Jfr.NAME, "openStream")));
            json(ex, 200, out);
            return;
        }
        if (get && seg.length == 5 && seg[3].matches("\\d{1,18}") && seg[4].equals("download")) {
            jfrDownload(ex, vm, Long.parseLong(seg[3]), c, who);
            return;
        }
        if (get || seg.length != 3) {
            json(ex, 404, Json.obj("error", "not found"));
            return;
        }
        Map<String, Object> b = jsonBody(ex);
        String action = String.valueOf(b.get("action"));
        String op = switch (action) {
            case "start" -> "startRecording";
            case "stop" -> "stopRecording";
            case "close" -> "closeRecording";
            default -> throw new IllegalArgumentException("action: start, stop or close");
        };
        requireListed(ex, who, vm, policy.mayInvoke(Jfr.NAME, op), "--allow-operation", Jfr.MBEAN + "#" + op);
        if (action.equals("start")) {
            String name = str(b, "name");
            String config = str(b, "configuration");
            long duration = longIn(b, "durationSeconds", 0);
            long maxMb = longIn(b, "maxSizeMb", Jfr.DEFAULT_MAX_MB);
            long rid;
            try {
                rid = JmxCalls.bounded(vm, () -> Jfr.start(c.mbs, name, config, duration, maxMb), stuck); // validates first
            } catch (IOException e) {
                // timed out or cut off: the JVM may have started the recording all the same (it shows in the list)
                audit(ex, who, "write", "vm=" + vm + " action=jfr-start outcome=unknown reason=" + Targets.rootMessage(e));
                throw e;
            }
            audit(ex, who, "write", "vm=" + vm + " action=jfr-start recording=" + rid + " configuration=" + config
                    + " duration=" + duration + "s maxSize=" + maxMb + "MB");
            json(ex, 200, Json.obj("id", rid));
            return;
        }
        if (b.get("id") == null) {
            throw new IllegalArgumentException("id: the recording");
        }
        long rid = longIn(b, "id", -1);
        audit(ex, who, "write", "vm=" + vm + " action=jfr-" + action + " recording=" + rid);
        JmxCalls.bounded(vm, () -> {
            if (action.equals("stop")) {
                Jfr.stop(c.mbs, rid);
            } else {
                Jfr.close(c.mbs, rid);
            }
            return null;
        }, stuck);
        json(ex, 200, Json.obj("ok", true));
    }

    /**
     * Diagnostic commands: GET dcmd lists what the JVM offers, POST dcmd {command, arguments} runs one. Safe commands
     * ({@link Dcmd#isSafe}) are reads for every signed-in user, but still JSON only (with the same-origin check in
     * route(), no other site can make a browser post one); every other command is a write: --allow-write, an admin, and
     * --allow-operation naming the operation it runs. Every call is bounded and at most a few run at once.
     */
    private void dcmd(HttpExchange ex, boolean post, Targets.Conn c, String vm, Principal who) throws Exception {
        Runnable stuck = () -> targets.drop(vm, c); // a JVM that stopped answering: the next request reconnects
        if (!post) {
            List<Dcmd.Command> cmds = JmxCalls.bounded(vm, () -> Dcmd.list(c.mbs), stuck);
            List<Object> out = new java.util.ArrayList<>();
            for (Dcmd.Command cmd : cmds) {
                out.add(Json.obj("name", cmd.name(), "operation", cmd.operation(), "description", cmd.description(),
                        "safe", cmd.safe(), "allowed", dcmdAllowed(cmd, who), "takesArguments", cmd.takesArguments(),
                        "choices", cmd.choices()));
            }
            json(ex, 200, Json.obj("available", !cmds.isEmpty(), "commands", out));
            return;
        }
        requireJson(ex); // for every caller: a cross-site form cannot send JSON without a preflight
        Map<String, Object> b = jsonBody(ex);
        String name = str(b, "command");
        if (!Dcmd.validName(name)) {
            throw new IllegalArgumentException("command: a diagnostic command name such as VM.flags");
        }
        if (b.get("arguments") != null && !(b.get("arguments") instanceof String)) {
            throw new IllegalArgumentException("arguments: a string");
        }
        String what = Dcmd.MBEAN + "#";
        if (!Dcmd.isSafe(name)) {
            // checked before the JVM is asked anything: a viewer learns nothing more by trying
            String denied = !cfg.allowWrite ? "diagnostic commands other than the safe ones need --allow-write"
                    : !who.admin() ? "your account is read-only" : null;
            if (denied != null) {
                audit(ex, who, "write-denied", "vm=" + vm + " action=dcmd command=" + name + " reason=" + denied);
                throw new Targets.TargetException(403, denied, null);
            }
        }
        Dcmd.Command cmd = Dcmd.find(JmxCalls.bounded(vm, () -> Dcmd.list(c.mbs), stuck), name);
        if (cmd == null) {
            throw new Targets.TargetException(404, "this JVM has no diagnostic command " + name, null);
        }
        if (!cmd.safe()) {
            requireListed(ex, who, vm, policy.mayInvoke(Dcmd.NAME, cmd.operation()), "--allow-operation", what + cmd.operation());
        }
        String[] args = Dcmd.arguments(cmd, str(b, "arguments"));
        if (!dcmdRuns.tryAcquire()) {
            throw new Targets.TargetException(429, "too many diagnostic commands running, try again shortly", null);
        }
        try {
            // the command and how many options, never their values (VM.set_flag and the like carry written values)
            audit(ex, who, cmd.safe() ? "dcmd" : "write", "vm=" + vm + " action=dcmd command=" + cmd.name() + " operation=" + cmd.operation()
                    + " arguments=" + args.length);
            long t0 = System.nanoTime();
            Dcmd.Output o;
            try {
                o = JmxCalls.bounded(vm, () -> Dcmd.run(c.mbs, cmd, args), stuck);
            } catch (IOException e) {
                if (!cmd.safe()) {
                    // timed out or cut off: the JVM may have run it all the same
                    audit(ex, who, "write", "vm=" + vm + " action=dcmd command=" + cmd.name() + " operation=" + cmd.operation()
                            + " outcome=unknown reason="
                            + Targets.rootMessage(e));
                }
                throw e;
            }
            json(ex, 200, Json.obj("output", o.text(), "truncated", o.truncated(),
                    "elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)));
        } finally {
            dcmdRuns.release();
        }
    }

    /** Whether this user may run the command here; what the page offers. */
    private boolean dcmdAllowed(Dcmd.Command cmd, Principal who) {
        return cmd.safe() || (cfg.allowWrite && who.admin() && policy.mayInvoke(Dcmd.NAME, cmd.operation()));
    }

    /**
     * Whether a download request comes from this app. A download is a GET with an effect on the JVM (it copies a
     * running recording), so a link or an image on another site must not start one: browsers say where a request
     * comes from with Sec-Fetch-Site; a request without it is accepted only with a bearer token, which browsers never
     * add on their own (Basic credentials and cookies they do).
     */
    private boolean downloadFromThisApp(HttpExchange ex) {
        if (!sameOrigin(ex)) {
            return false;
        }
        String site = ex.getRequestHeaders().getFirst("Sec-Fetch-Site");
        if (site != null) {
            return site.equals("same-origin") || site.equals("none");
        }
        String a = ex.getRequestHeaders().getFirst("Authorization");
        return a != null && a.regionMatches(true, 0, "Bearer ", 0, 7);
    }

    /** Thrown after the status is sent: the connection is dropped so the client sees a broken, not a short, body. */
    static final class AbortResponse extends RuntimeException {
        private static final long serialVersionUID = 1L;

        AbortResponse(Throwable cause) {
            super(cause);
        }
    }

    private void jfrDownload(HttpExchange ex, String vm, long rid, Targets.Conn c, Principal who) throws Exception {
        if (!downloadFromThisApp(ex)) {
            audit(ex, who, "write-denied", "vm=" + vm + " action=jfr-download reason=cross-site");
            throw new Targets.TargetException(403, "downloads start from the page itself", null);
        }
        requireListed(ex, who, vm, policy.mayInvoke(Jfr.NAME, "openStream"), "--allow-operation", Jfr.MBEAN + "#openStream");
        if (!jfrDownloads.tryAcquire()) {
            throw new Targets.TargetException(429, "too many recording downloads at once", null);
        }
        try (Jfr.Download d = Jfr.open(c.mbs, vm, rid, () -> targets.drop(vm, c))) {
            audit(ex, who, "jfr-download", "vm=" + vm + " recording=" + rid);
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + vm + "-" + rid + ".jfr\"");
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            try {
                for (byte[] b = d.next(); b != null; b = d.next()) {
                    out.write(b);
                }
                out.close(); // the end of the body: only after the whole recording
            } catch (IOException | RuntimeException e) {
                audit(ex, who, "jfr-download-failed", "vm=" + vm + " recording=" + rid + " reason=" + Targets.rootMessage(e));
                throw new AbortResponse(e);
            }
        } finally {
            jfrDownloads.release();
        }
    }

    /** A whole number from a JSON body, or the default when absent; anything else is a 400. */
    private static long longIn(Map<String, Object> b, String key, long dflt) {
        Object v = b.get(key);
        if (v == null) {
            return dflt;
        }
        if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue()) && Math.abs(n.doubleValue()) < 1e15) {
            return n.longValue();
        }
        throw new IllegalArgumentException(key + ": a whole number");
    }

    private void requireAdmin(Principal who) throws Targets.TargetException {
        if (!who.admin()) {
            throw new Targets.TargetException(403, "your account is read-only", null);
        }
    }

    private void audit(HttpExchange ex, Principal who, String type, String detail) {
        Audit.event(type, who.name(), client(ex), detail);
    }

    /**
     * The base path as a cookie-name suffix, one-to-one: letters and digits stay, every other character becomes
     * {@code _} and its two hex digits, so /a-b, /a_b and /a/b give three different names.
     */
    static String cookieSuffix(String basePath) {
        if (basePath.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("_");
        for (char ch : basePath.substring(1).toCharArray()) {
            if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) {
                sb.append(ch);
            } else {
                sb.append('_').append(String.format("%02x", (int) ch)); // base paths are ASCII (validated)
            }
        }
        return sb.toString();
    }

    /** The media type of the request, lower case, without parameters ("application/json; charset=utf-8"). */
    private static String mediaType(HttpExchange ex) {
        String ct = ex.getRequestHeaders().getFirst("Content-Type");
        return ct == null ? "" : ct.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    }

    private void requireJson(HttpExchange ex) throws Targets.TargetException {
        if (!mediaType(ex).equals("application/json")) {
            throw new Targets.TargetException(415, "Content-Type must be application/json", null);
        }
    }

    private void requireWrite(HttpExchange ex, Principal who) throws IOException, Targets.TargetException {
        if (!cfg.allowWrite) {
            throw new Targets.TargetException(403, "write operations are disabled (start with --allow-write)", null);
        }
        requireAdmin(who);
        requireJson(ex);
    }

    static ObjectName objectName(String s) {
        if (s == null || s.isEmpty() || s.length() > 2000) {
            throw new IllegalArgumentException("a valid MBean name is required");
        }
        try {
            ObjectName n = new ObjectName(s);
            if (n.isPattern()) {
                throw new IllegalArgumentException("patterns are not allowed");
            }
            return n;
        } catch (MalformedObjectNameException e) {
            throw new IllegalArgumentException("malformed MBean name");
        }
    }

    /**
     * GET snapshot: a JSON file about the JVM to attach to a ticket, secrets replaced ({@link Snapshot}). A read, so
     * viewers may (they see all of it on the other tabs); at most two are taken at once, each within
     * {@link Snapshot#maxRequestMs}, and only from this app (same rule as a recording download).
     */
    private void snapshot(HttpExchange ex, String id, Targets.Conn c) throws Exception {
        if (!downloadFromThisApp(ex)) {
            // a GET that makes the JVM work for seconds (a thread dump pauses it): not for links on other sites
            throw new Targets.TargetException(403, "snapshots start from the page itself", null);
        }
        if (!snapshots.tryAcquire()) {
            throw new Targets.TargetException(429, "too many snapshots being taken; try again in a few seconds", null);
        }
        try {
            Map<String, Object> vm = null;
            for (Targets.Vm v : targets.list()) {
                if (v.id().equals(id)) {
                    vm = targets.describe(v);
                }
            }
            Map<String, Object> snap = Snapshot.take(c, id, vm, () -> targets.drop(id, c));
            byte[] body = Json.write(snap).getBytes(StandardCharsets.UTF_8);
            String stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"jvm-" + id + "-" + stamp + ".json\"");
            send(ex, 200, "application/json; charset=utf-8", body);
        } finally {
            snapshots.release();
        }
    }

    /**
     * GET notifications?name=...: a live stream of one MBean's notifications. A read (viewers may): one listener on
     * the MBean for as long as the stream is open, removed when it ends. It takes one of the user's live stream slots.
     * Events: {@code subscribed} once, then data events {notifications: [...], dropped: n, lost: n} and keep-alive comments;
     * {@code lost} when the connection to the JVM goes.
     */
    private void notificationStream(HttpExchange ex, String id, Targets.Conn c, Principal who, ObjectName name) throws Exception {
        if (!downloadFromThisApp(ex)) {
            // it registers a listener on the JVM and takes one of the user's streams: not for links on other sites
            throw new Targets.TargetException(403, "subscriptions start from the page itself", null);
        }
        Runnable stuck = () -> targets.drop(id, c);
        Notifications.Subscription sub = new Notifications.Subscription();
        String owner = takeStream(ex, who);
        if (owner == null) {
            return;
        }
        boolean subscribed = false;
        javax.management.NotificationListener connListener = null;
        try {
            JmxCalls.bounded(id, () -> {
                try {
                    if (!c.mbs.isInstanceOf(name, javax.management.NotificationBroadcaster.class.getName())) {
                        throw new Targets.TargetException(409, "this MBean sends no notifications", null);
                    }
                    c.mbs.addNotificationListener(name, sub, null, null);
                } catch (InstanceNotFoundException e) {
                    throw new Targets.TargetException(404, "no such MBean", null);
                }
                return null;
            }, GcEvents.CALL_MS, stuck);
            subscribed = true;
            if (c.connector != null) {
                connListener = sub.connectionListener();
                c.connector.addConnectionNotificationListener(connListener, null, null);
            }
            sseHeaders(ex);
            OutputStream out = ex.getResponseBody();
            out.write(("event: subscribed\ndata: " + Json.write(Json.obj("name", name.getCanonicalName())) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            long lastWrite = System.nanoTime();
            long reported = 0;
            while (true) {
                List<String> batch;
                try {
                    batch = sub.next(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (sub.closed() || !targets.isCurrent(id, c)) {
                    out.write(("event: lost\ndata: " + Json.write(Json.obj("error", "the connection to the JVM was closed"))
                            + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    return;
                }
                long dropped = sub.dropped();
                long lost = sub.lost();
                String event = null;
                if (!batch.isEmpty() || dropped + lost != reported) {
                    // the notifications are JSON already (converted when they arrived, bounded per batch)
                    event = "data: {\"notifications\":[" + String.join(",", batch) + "],\"dropped\":" + dropped
                            + ",\"lost\":" + lost + "}\n\n";
                    reported = dropped + lost;
                } else if (System.nanoTime() - lastWrite > TimeUnit.SECONDS.toNanos(15)) {
                    event = ": keep-alive\n\n"; // finds a browser that went away, keeps proxies from timing out
                }
                if (event != null) {
                    out.write(event.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    lastWrite = System.nanoTime();
                }
            }
        } catch (IOException e) {
            if (!subscribed) {
                throw e; // the subscribe call failed: an answer (502), not a stream
            }
            // browser went away
        } finally {
            if (connListener != null) {
                try {
                    c.connector.removeConnectionNotificationListener(connListener);
                } catch (javax.management.ListenerNotFoundException ignored) {
                    // never added
                }
            }
            sub.stop();
            if (subscribed) {
                Notifications.removeLater(() -> c.mbs.removeNotificationListener(name, sub));
            }
            releaseStream(owner);
        }
    }

    // ---- SSE --------------------------------------------------------------

    /**
     * Whose share of the live streams a request uses: the signed-in user, or, where everyone signs in alike (one shared
     * token, no sign-in), the client address (an IPv6 client by its /64).
     */
    private String streamOwner(HttpExchange ex, Principal who) {
        boolean shared = cfg.auth.equals("token") || cfg.auth.equals("none");
        return shared ? "addr:" + Auth.throttleAddress(client(ex)) : "user:" + who.name();
    }

    /** Takes one of the owner's stream slots; false when the owner has them all. */
    private boolean takeStreamSlot(String owner) {
        AtomicInteger n = streamsPerUser.compute(owner, (k, v) -> {
            AtomicInteger c = v == null ? new AtomicInteger() : v;
            c.incrementAndGet();
            return c;
        });
        if (n.get() > MAX_STREAMS_PER_USER) {
            releaseStreamSlot(owner);
            return false;
        }
        return true;
    }

    /** Gives a slot back; the entry goes when its last stream does, so the map only holds owners with open streams. */
    private void releaseStreamSlot(String owner) {
        streamsPerUser.computeIfPresent(owner, (k, v) -> v.decrementAndGet() <= 0 ? null : v);
    }

    /**
     * Takes a live stream slot (the user's share and the server-wide limit) and returns its owner, or answers 429 and
     * returns null. Give it back with {@link #releaseStream}.
     */
    private String takeStream(HttpExchange ex, Principal who) throws IOException {
        String owner = streamOwner(ex, who);
        if (!takeStreamSlot(owner)) {
            json(ex, 429, Json.obj("error", "too many open live streams for you (" + MAX_STREAMS_PER_USER
                    + "): close a notification subscription or another tab"));
            return null;
        }
        if (streams.incrementAndGet() > MAX_STREAMS) {
            streams.decrementAndGet();
            releaseStreamSlot(owner);
            json(ex, 429, Json.obj("error", "too many open live streams"));
            return null;
        }
        return owner;
    }

    private void releaseStream(String owner) {
        streams.decrementAndGet();
        releaseStreamSlot(owner);
    }

    private static void sseHeaders(HttpExchange ex) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        h.set("X-Accel-Buffering", "no");
        ex.sendResponseHeaders(200, 0);
    }

    private void stream(HttpExchange ex, Targets.Conn c, Principal who) throws IOException {
        String owner = takeStream(ex, who);
        if (owner == null) {
            return;
        }
        GcEvents gc = null;
        try {
            int interval = cfg.intervalMs;
            String q = queryParam(ex.getRequestURI(), "interval");
            if (q != null && q.matches("\\d{3,5}")) {
                interval = Math.max(500, Math.min(10_000, Integer.parseInt(q)));
            }
            sseHeaders(ex);
            OutputStream out = ex.getResponseBody();
            // garbage collections as they happen, for the GC chart; without them (not HotSpot) the chart has GC time only
            gc = GcEvents.subscribe(c, c.id, () -> targets.drop(c.id, c));
            while (true) {
                String event;
                boolean fatal = false;
                try {
                    Map<String, Object> sample = Metrics.sample(c.mbs);
                    sample.put("gcEvents", gc == null ? null : gc.drain());
                    event = "data: " + Json.write(sample) + "\n\n";
                } catch (Exception e) {
                    event = "event: lost\ndata: " + Json.write(Json.obj("error", Targets.rootMessage(e))) + "\n\n";
                    fatal = true;
                    targets.drop(c.id, c);
                }
                out.write(event.getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (fatal) {
                    return;
                }
                try {
                    Thread.sleep(interval);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (IOException e) {
            // browser went away
        } finally {
            if (gc != null) {
                gc.close(c, c.id);
            }
            releaseStream(owner);
        }
    }

    // ---- helpers ----------------------------------------------------------

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
                if (bo.size() > MAX_BODY) {
                    throw new IllegalArgumentException("request body too large");
                }
            }
            return bo.toString(StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> jsonBody(HttpExchange ex) throws IOException {
        Object o = Json.parse(readBody(ex));
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        throw new IllegalArgumentException("a JSON object is required");
    }

    private static String str(Map<String, Object> m, String k) {
        return m.get(k) instanceof String s ? s : null;
    }

    private static String queryParam(URI uri, String name) {
        String q = uri.getRawQuery();
        if (q == null) {
            return null;
        }
        return formParam(q, name);
    }

    private static String formParam(String body, String name) {
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (URLDecoder.decode(k, StandardCharsets.UTF_8).equals(name)) {
                return eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private byte[] resource(String name) throws IOException {
        byte[] data = assets.get(name);
        if (data == null) {
            try (InputStream in = WebServer.class.getResourceAsStream("/web/" + name)) {
                if (in == null) {
                    throw new IOException("missing resource " + name);
                }
                data = in.readAllBytes();
                assets.put(name, data);
            }
        }
        return data;
    }

    private void asset(HttpExchange ex, String name, int status) throws IOException {
        byte[] data;
        try {
            data = resource(name);
        } catch (IOException e) {
            text(ex, 404, "not found");
            return;
        }
        String type = name.endsWith(".js") ? "text/javascript; charset=utf-8"
                : name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".svg") ? "image/svg+xml" : "text/html; charset=utf-8";
        send(ex, status, type, data);
    }

    private static void redirect(HttpExchange ex, int status, String to) throws IOException {
        ex.getResponseHeaders().set("Location", to);
        send(ex, status, "text/plain; charset=utf-8", new byte[0]);
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        send(ex, status, "application/json; charset=utf-8", Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    private static void text(HttpExchange ex, int status, String body) throws IOException {
        send(ex, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        boolean head = ex.getRequestMethod().equals("HEAD");
        if (body.length == 0 || head) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }
}
