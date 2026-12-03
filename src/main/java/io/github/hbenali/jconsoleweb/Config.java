package io.github.hbenali.jconsoleweb;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Command-line options. */
final class Config {
    /** A fixed JMX target given with --target. */
    record Target(String name, String url) {}

    static final List<String> MODES = List.of("token", "none", "basic", "form", "header", "oidc");

    String host = "127.0.0.1";
    int port = 8080;
    boolean allowWrite;
    boolean allowConnect;
    boolean noLocal;
    boolean noSelf;
    int intervalMs = 2000;
    final List<String> allowedHosts = new ArrayList<>();
    final List<String> allowedOrigins = new ArrayList<>();
    final List<Target> targets = new ArrayList<>();
    String jmxUser;
    String jmxPassword;
    boolean help;
    boolean version;

    // authentication
    String auth = "token";
    String token;
    boolean tokenGenerated;
    String usersFile;
    String ldapUrl;
    String ldapDnTemplate;
    String authHeader = "X-Forwarded-User";
    final List<String> trustedProxies = new ArrayList<>();
    final Set<String> adminUsers = new HashSet<>();
    final Set<String> allowedUsers = new HashSet<>();
    final Set<String> allowedEmailDomains = new HashSet<>();
    final Set<String> allowedGroups = new HashSet<>();
    String publicUrl;
    /** URL prefix the app is served under: "" for the root, otherwise "/x/y" (no trailing slash). */
    String basePath = "";
    String oidcIssuer;
    String oidcClientId;
    String oidcClientSecret;
    String oidcScopes = "openid email profile";
    String oidcUserClaim = "preferred_username";
    String oidcGroupClaim = "groups";
    boolean oidcAllowAny;
    boolean insecureAnonymous;
    boolean noSerialFilter;
    final Set<String> connectAllowHosts = new HashSet<>();
    final List<String> allowOperations = new ArrayList<>();
    final List<String> allowAttributes = new ArrayList<>();
    String jmxPasswordFile;
    String oidcClientSecretFile;
    String tlsCert;
    String tlsKey;
    /** The loaded certificate and key, set by {@link #validate()} when --tls-cert/--tls-key are given. */
    Tls tls;
    /** Bearer token for /metrics; null = the endpoint is off. */
    String metricsToken;
    String metricsTokenFile;

    static final String USAGE = """
            Usage: jconsole-web [options]
                   jconsole-web hash-password        print a password hash for --users-file

            Server
              -H, --host ADDR          address to listen on (default 127.0.0.1)
              -p, --port PORT          port to listen on, 0 = any (default 8080)
                  --interval MS        sampling interval of live charts, 500-10000 (default 2000)
                  --allowed-host H     extra Host header value to accept (repeatable)
                  --allowed-origin O   extra Origin accepted for state-changing requests (repeatable)
                  --public-url URL     external URL of the console (needed for oidc; sets Secure cookies for https)
                  --base-path PATH     serve under a URL prefix such as /jconsole (default /; for a proxy that keeps the prefix)
                  --tls-cert FILE      serve https: PEM certificate chain, the server's certificate first
                  --tls-key FILE       its PEM private key, unencrypted PKCS#8 (BEGIN PRIVATE KEY); read at start
                                       only, restart after renewing (both options or neither)

            JVMs
              -t, --target NAME=URL    add a remote JMX target, e.g.
                                       app=service:jmx:rmi:///jndi/rmi://host:9010/jmxrmi (repeatable)
                  --jmx-user USER      user for the --target connections
                                       (password: env JCONSOLE_WEB_JMX_PASSWORD or --jmx-password-file)
                  --jmx-password-file F  read that password from a file (Docker/Kubernetes secret)
                  --no-local           do not list JVMs of the same user on this machine
                  --no-self            do not list jconsole-web's own JVM
                  --allow-connect      let admins open arbitrary JMX service URLs (rmi over jndi/rmi only)
                  --connect-allow-host H  with --allow-connect: only these target hosts (repeatable)
                  --no-serial-filter   do not restrict Java deserialization of data from monitored JVMs
                  --allow-write        allow setting attributes, invoking operations, running GC, Flight Recorder,
                                       diagnostic commands beyond the read-only ones
                  --allow-operation P  with --allow-write: only these operations, P = OBJECT-NAME-PATTERN#NAME,
                                       e.g. java.lang:type=Memory#gc, com.example:type=Cache,*#clear*
                                       (repeatable; in the environment one per line). Flight Recorder:
                                       jdk.management.jfr:type=FlightRecorder#startRecording, ...#stopRecording,
                                       ...#closeRecording, ...#openStream (download). Avoid FlightRecorder#*: it
                                       includes copyTo, which writes files on the JVM's host. Diagnostic
                                       commands: com.sun.management:type=DiagnosticCommand#OPERATION, e.g.
                                       ...#gcClassHistogram (GC.class_histogram); avoid DiagnosticCommand#*
                  --allow-attribute P  with --allow-write: only these attributes can be set (same form)
                                       Either list makes the other strict too: with an operation list and
                                       no attribute list, no attribute can be set.

            Authentication: --auth MODE (default token)
              token    one shared access token (--token, --token-file or env JCONSOLE_WEB_TOKEN;
                       generated and printed when not given)
              none     no sign-in; only on loopback unless --insecure-allow-anonymous
              basic    HTTP Basic against --users-file and/or LDAP
              form     sign-in page, same user sources as basic
              header   trust a user name header set by a reverse proxy (--trusted-proxy required);
                       use this behind SAML, Kerberos, oauth2-proxy, ... proxies
              oidc     OpenID Connect authorization code flow with PKCE
                  --users-file FILE    name:hash[:admin|viewer] lines (hashes from 'hash-password')
                  --ldap-url URL       ldaps://host:636 (with --ldap-dn-template uid={0},ou=people,dc=x)
                  --ldap-dn-template T DN of a user, {0} is the escaped user name
                  --auth-header NAME   header carrying the user (default X-Forwarded-User)
                  --trusted-proxy ADDR address or CIDR of a trusted proxy (repeatable)
                  --oidc-issuer URL    issuer, e.g. https://keycloak.example.com/realms/main
                  --oidc-client-id ID  client id (secret: env JCONSOLE_WEB_OIDC_CLIENT_SECRET
                                       or --oidc-client-secret-file)
                  --oidc-client-secret-file F  read the client secret from a file
                  --oidc-scopes S      default "openid email profile"
                  --oidc-user-claim C  claim used as user name (default preferred_username, then
                                       verified email, then sub; a chosen claim has no fallback)
                  --oidc-group-claim C claim listing groups (default groups)
                  --allowed-user U     header/oidc: this user may sign in (repeatable; oidc: name or email)
                  --allowed-email-domain D   oidc: any verified e-mail of this domain (repeatable)
                  --allowed-group G    oidc: members of this group (repeatable)
                  --oidc-allow-any     oidc: any account of the identity provider (be sure that is what you want)
                  --admin-user U       with --allow-write, only these users may write (repeatable;
                                       an explicit admin/viewer role in --users-file wins)
                  --token TOKEN / --token-file FILE   for --auth token

            Prometheus metrics: GET /metrics (under --base-path), off unless a metrics token is set
                  --metrics-token-file F  bearer token Prometheus sends (or env JCONSOLE_WEB_METRICS_TOKEN;
                                       at least 8 characters, not the --token). Only that token opens /metrics,
                                       in every --auth mode; covers this JVM and the --target JVMs

              -h, --help               show this help
              -v, --version            show the version

            Every option can also be set with an environment variable: JCONSOLE_WEB_ + the option name in
            capitals with _ for - (JCONSOLE_WEB_PORT=9000, JCONSOLE_WEB_ALLOW_WRITE=true). Repeatable options
            take a comma- or newline-separated list. Command-line options win over the environment.
            Secrets: use the *_FILE variants (JCONSOLE_WEB_TOKEN_FILE=/run/secrets/token, ...) so they are not
            in the environment or the process list; setting both a secret and its file is an error.
            """;

    private static final String ENV_PREFIX = "JCONSOLE_WEB_";
    private static final List<String> ENV_FLAGS = List.of("no-local", "no-self", "allow-connect", "allow-write",
            "oidc-allow-any", "insecure-allow-anonymous", "no-serial-filter");
    private static final List<String> ENV_VALUES = List.of("host", "port", "interval", "token", "token-file", "jmx-user",
            "jmx-password-file", "metrics-token-file", "public-url", "base-path", "auth", "users-file", "ldap-url", "ldap-dn-template", "auth-header",
            "oidc-issuer", "oidc-client-id", "oidc-client-secret-file", "oidc-scopes", "oidc-user-claim", "oidc-group-claim",
            "tls-cert", "tls-key");
    private static final List<String> ENV_LISTS = List.of("allowed-host", "allowed-origin", "target", "trusted-proxy",
            "admin-user", "allowed-user", "allowed-email-domain", "allowed-group", "connect-allow-host");
    /** Lists whose items contain commas themselves (ObjectName patterns): one item per line. */
    private static final List<String> ENV_LINE_LISTS = List.of("allow-operation", "allow-attribute");

    /** "/" or "" means the root; otherwise a clean "/a/b" prefix. Refuses anything that could break a URL or cookie. */
    static String normalizeBasePath(String v) {
        String p = v.strip();
        if (!p.matches("/*[A-Za-z0-9._~-]+(/+[A-Za-z0-9._~-]+)*/*|/*")) {
            throw new IllegalArgumentException("--base-path must be a plain path such as /jconsole (letters, digits, . _ ~ -)");
        }
        p = "/" + p.replaceAll("^/+|/+$", "").replaceAll("/+", "/");
        if (p.equals("/") || p.contains("/../") || p.endsWith("/..") || p.endsWith("/.") || p.contains("/./")) {
            if (p.equals("/")) {
                return "";
            }
            throw new IllegalArgumentException("--base-path must not contain . or .. segments");
        }
        return p;
    }

    static String envName(String option) {
        return ENV_PREFIX + option.toUpperCase(Locale.ROOT).replace('-', '_');
    }

    /** The environment as synthetic options; real command-line options come after and win. */
    private static List<String> envArgs(Map<String, String> env) {
        List<String> out = new ArrayList<>();
        for (String o : ENV_FLAGS) {
            String v = env.get(envName(o));
            if (v == null || v.isBlank()) {
                continue;
            }
            switch (v.strip().toLowerCase(Locale.ROOT)) {
                case "1", "true", "yes", "on" -> out.add("--" + o);
                case "0", "false", "no", "off" -> { }
                default -> throw new IllegalArgumentException(envName(o) + " must be true or false");
            }
        }
        for (String o : ENV_VALUES) {
            String v = env.get(envName(o));
            if (v != null && !v.isBlank()) {
                out.add("--" + o + "=" + v.strip());
            }
        }
        for (String o : ENV_LISTS) {
            String v = env.get(envName(o));
            if (v != null) {
                for (String item : v.split("[,\\n]")) {
                    if (!item.isBlank()) {
                        out.add("--" + o + "=" + item.strip());
                    }
                }
            }
        }
        for (String o : ENV_LINE_LISTS) {
            String v = env.get(envName(o));
            if (v != null) {
                if (v.isBlank()) {
                    // an empty allowlist would mean "no list": every write allowed. Say so instead.
                    throw new IllegalArgumentException(envName(o) + " is set but empty");
                }
                for (String item : v.split("\\n")) {
                    if (!item.isBlank()) {
                        out.add("--" + o + "=" + item.strip());
                    }
                }
            }
        }
        return out;
    }

    /** A secret from a file (Docker/Kubernetes secrets): small, one value, trailing newline removed. */
    static String readSecretFile(String what, String file) {
        try {
            Path p = Path.of(file);
            if (!Files.isRegularFile(p) || Files.size(p) > 4096) {
                throw new IllegalArgumentException(what + ": " + file + " must be a regular file of at most 4 KiB");
            }
            String v = Files.readString(p, StandardCharsets.UTF_8).replaceAll("[\\r\\n]+$", "");
            if (v.isEmpty()) {
                throw new IllegalArgumentException(what + ": " + file + " is empty");
            }
            return v;
        } catch (IOException e) {
            throw new IllegalArgumentException(what + ": cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    static Config parse(String[] args, Map<String, String> env) {
        Config c = new Config();
        List<String> merged = new ArrayList<>(envArgs(env));
        merged.addAll(List.of(args));
        args = merged.toArray(new String[0]);
        String tokenFile = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String inline = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) {
                inline = a.substring(eq + 1);
                a = a.substring(0, eq);
            }
            final String arg = a;
            switch (arg) {
                case "-h", "--help" -> c.help = true;
                case "-v", "--version" -> c.version = true;
                case "--no-local" -> c.noLocal = true;
                case "--no-self" -> c.noSelf = true;
                case "--allow-connect" -> c.allowConnect = true;
                case "--allow-write" -> c.allowWrite = true;
                case "--oidc-allow-any" -> c.oidcAllowAny = true;
                case "--insecure-allow-anonymous" -> c.insecureAnonymous = true;
                case "--no-serial-filter" -> c.noSerialFilter = true;
                default -> {
                    String val = inline != null ? inline : (i + 1 < args.length ? args[i + 1] : null);
                    if (val == null) {
                        throw new IllegalArgumentException("missing value for " + arg);
                    }
                    if (inline == null) {
                        i++;
                    }
                    switch (arg) {
                        case "-H", "--host" -> c.host = val;
                        case "-p", "--port" -> c.port = intIn(arg, val, 0, 65535);
                        case "--interval" -> c.intervalMs = intIn(arg, val, 500, 10000);
                        case "--token" -> c.token = val;
                        case "--token-file" -> tokenFile = val;
                        case "--jmx-user" -> c.jmxUser = val;
                        case "--jmx-password-file" -> c.jmxPasswordFile = val;
                        case "--oidc-client-secret-file" -> c.oidcClientSecretFile = val;
                        case "--metrics-token-file" -> c.metricsTokenFile = val;
                        case "--connect-allow-host" -> c.connectAllowHosts.add(val.toLowerCase(Locale.ROOT));
                        case "--allowed-host" -> c.allowedHosts.add(val.toLowerCase(Locale.ROOT));
                        case "--allowed-origin" -> c.allowedOrigins.add(val.replaceAll("/+$", "").toLowerCase(Locale.ROOT));
                        case "--public-url" -> c.publicUrl = val;
                        case "--base-path" -> c.basePath = normalizeBasePath(val);
                        case "--tls-cert" -> c.tlsCert = val;
                        case "--tls-key" -> c.tlsKey = val;
                        case "--auth" -> c.auth = val.toLowerCase(Locale.ROOT);
                        case "--users-file" -> c.usersFile = val;
                        case "--ldap-url" -> c.ldapUrl = val;
                        case "--ldap-dn-template" -> c.ldapDnTemplate = val;
                        case "--auth-header" -> c.authHeader = val;
                        case "--trusted-proxy" -> c.trustedProxies.add(val);
                        case "--allow-operation" -> c.allowOperations.add(val.strip());
                        case "--allow-attribute" -> c.allowAttributes.add(val.strip());
                        case "--admin-user" -> c.adminUsers.add(val);
                        case "--allowed-user" -> c.allowedUsers.add(Auth.foldAscii(val));
                        case "--allowed-email-domain" -> c.allowedEmailDomains.add(val.toLowerCase(Locale.ROOT));
                        case "--allowed-group" -> c.allowedGroups.add(val);
                        case "--oidc-issuer" -> c.oidcIssuer = val;
                        case "--oidc-client-id" -> c.oidcClientId = val;
                        case "--oidc-scopes" -> c.oidcScopes = val;
                        case "--oidc-user-claim" -> c.oidcUserClaim = val;
                        case "--oidc-group-claim" -> c.oidcGroupClaim = val;
                        case "-t", "--target" -> {
                            int e = val.indexOf('=');
                            if (e <= 0 || e == val.length() - 1) {
                                throw new IllegalArgumentException("--target expects NAME=URL");
                            }
                            String url = val.substring(e + 1);
                            if (!url.startsWith("service:jmx:")) {
                                throw new IllegalArgumentException("--target URL must start with service:jmx:");
                            }
                            c.targets.add(new Target(val.substring(0, e), url));
                        }
                        default -> throw new IllegalArgumentException("unknown option " + arg);
                    }
                }
            }
        }
        if (tokenFile != null && c.token != null) {
            throw new IllegalArgumentException("use only one of the token and the token file (--token / --token-file, "
                    + envName("token") + " / " + envName("token-file") + ")");
        }
        if (tokenFile != null) {
            c.token = readSecretFile("token file", tokenFile).strip();
        }
        // plain-environment secrets (no command-line option on purpose: argv shows up in the process list)
        String jmxPw = env.get("JCONSOLE_WEB_JMX_PASSWORD");
        if (c.jmxPasswordFile != null && jmxPw != null && !jmxPw.isEmpty()) {
            throw new IllegalArgumentException("set either JCONSOLE_WEB_JMX_PASSWORD or the JMX password file, not both");
        }
        c.jmxPassword = c.jmxPasswordFile != null ? readSecretFile("JMX password file", c.jmxPasswordFile) : jmxPw;
        String secret = env.get("JCONSOLE_WEB_OIDC_CLIENT_SECRET");
        if (c.oidcClientSecretFile != null && secret != null && !secret.isEmpty()) {
            throw new IllegalArgumentException("set either JCONSOLE_WEB_OIDC_CLIENT_SECRET or the client secret file, not both");
        }
        c.oidcClientSecret = c.oidcClientSecretFile != null
                ? readSecretFile("OIDC client secret file", c.oidcClientSecretFile) : secret;
        if (c.token != null && c.token.length() < 8) {
            throw new IllegalArgumentException("the token must be at least 8 characters");
        }
        String metrics = env.get("JCONSOLE_WEB_METRICS_TOKEN");
        if (c.metricsTokenFile != null && metrics != null && !metrics.isEmpty()) {
            throw new IllegalArgumentException("set either JCONSOLE_WEB_METRICS_TOKEN or the metrics token file, not both");
        }
        c.metricsToken = c.metricsTokenFile != null ? readSecretFile("metrics token file", c.metricsTokenFile).strip()
                : metrics == null || metrics.isBlank() ? null : metrics.strip();
        if (c.metricsToken != null && c.metricsToken.length() < 8) {
            throw new IllegalArgumentException("the metrics token must be at least 8 characters");
        }
        return c;
    }

    /**
     * A warning when passwords or tokens would cross the network in clear: a non-loopback bind with a secret-based
     * mode, no built-in TLS and no https --public-url. Not refused, because TLS is often terminated by a proxy in front; that proxy then
     * has to be reached over a network the operator trusts.
     */
    String plainTextSecretsWarning() {
        boolean secrets = auth.equals("token") || auth.equals("basic") || auth.equals("form");
        boolean https = tlsCert != null || publicUrl != null && publicUrl.regionMatches(true, 0, "https://", 0, 8);
        if (!secrets || https || isLoopback(host)) {
            return null;
        }
        return "--auth " + auth + " on " + host + " over plain http: passwords and tokens cross the network in clear. "
                + "Use --tls-cert/--tls-key, or terminate TLS in a reverse proxy and set --public-url https://...";
    }

    static boolean isLoopback(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    /** Refuses combinations that would leave the console open or half-configured. */
    void validate() {
        if (auth.equals("saml")) {
            throw new IllegalArgumentException("SAML is not built in (signature validation is easy to get wrong). "
                    + "Put a SAML-aware proxy in front (Shibboleth, mod_auth_mellon, Keycloak + oauth2-proxy) "
                    + "and use --auth header --trusted-proxy ...");
        }
        if (!MODES.contains(auth)) {
            throw new IllegalArgumentException("--auth must be one of " + String.join(", ", MODES));
        }
        if (ldapUrl != null || ldapDnTemplate != null) {
            Ldap.validate(ldapUrl, ldapDnTemplate);
        }
        if ((!allowOperations.isEmpty() || !allowAttributes.isEmpty()) && !allowWrite) {
            throw new IllegalArgumentException("--allow-operation and --allow-attribute need --allow-write: they choose "
                    + "which writes it permits");
        }
        WritePolicy.of(allowOperations, allowAttributes); // refuses bad entries at start
        if ((tlsCert == null) != (tlsKey == null)) {
            throw new IllegalArgumentException("--tls-cert and --tls-key go together: give both (" + envName("tls-cert")
                    + " / " + envName("tls-key") + ") or neither");
        }
        if (tlsCert != null) {
            if (publicUrl != null && !publicUrl.regionMatches(true, 0, "https://", 0, 8)) {
                // the origin check and OIDC redirect would trust plain http for this host and port
                throw new IllegalArgumentException("--public-url must be https:// with --tls-cert: the server only "
                        + "speaks https");
            }
            tls = Tls.load(Path.of(tlsCert), Path.of(tlsKey), java.time.Instant.now());
        }
        if (metricsToken != null && metricsToken.equals(token)) {
            // a leaked scrape config would otherwise open the console, and the console token would read /metrics
            throw new IllegalArgumentException("the metrics token must differ from the access token");
        }
        for (String p : trustedProxies) {
            // every mode: a trusted proxy's X-Forwarded-For picks the throttle key, in header mode also the user
            if (Cidr.parse(p).tooWide()) {
                throw new IllegalArgumentException("--trusted-proxy " + p + " is wider than a proxy's network (public "
                        + "space: at most /16 for IPv4, /48 for IPv6); list the proxy's own address or network");
            }
        }
        switch (auth) {
            case "none" -> {
                if (!isLoopback(host) && !insecureAnonymous) {
                    throw new IllegalArgumentException("--auth none on " + host
                            + " would give everyone access; bind to loopback or add --insecure-allow-anonymous");
                }
            }
            case "basic", "form" -> {
                if (usersFile == null && ldapUrl == null) {
                    throw new IllegalArgumentException("--auth " + auth + " needs --users-file and/or --ldap-url");
                }
                for (String a : adminUsers) {
                    if (UserStore.canonical(a) == null) {
                        throw new IllegalArgumentException("--admin-user '" + a + "' can never match a sign-in name"
                                + " (letters, digits, . _ @ + - only)");
                    }
                }
            }
            case "header" -> {
                if (trustedProxies.isEmpty()) {
                    throw new IllegalArgumentException("--auth header needs --trusted-proxy: without it anyone could send the header");
                }
                if (!authHeader.matches("[A-Za-z0-9-]{1,64}")) {
                    throw new IllegalArgumentException("--auth-header is not a valid header name");
                }
            }
            case "oidc" -> {
                if (oidcIssuer == null || oidcClientId == null || publicUrl == null) {
                    throw new IllegalArgumentException("--auth oidc needs --oidc-issuer, --oidc-client-id and --public-url");
                }
                if (!Oidc.secureOrLoopback(oidcIssuer)) {
                    throw new IllegalArgumentException("--oidc-issuer must be https (http only on localhost)");
                }
                if (!Oidc.secureOrLoopback(publicUrl)) {
                    throw new IllegalArgumentException("--public-url must be https (http only on localhost)");
                }
                String pubPath = java.net.URI.create(publicUrl).getPath();
                pubPath = pubPath == null ? "" : pubPath.replaceAll("/+$", "");
                if (!basePath.isEmpty() && !pubPath.endsWith(basePath)) {
                    // the identity provider sends the browser to <public-url>/oidc/callback, which must be served here
                    // (without a base path, a proxy may strip a prefix of the public URL: that stays allowed)
                    throw new IllegalArgumentException("with --auth oidc and --base-path " + basePath
                            + ", --public-url must end with it, e.g. https://host" + basePath);
                }
                if (allowedUsers.isEmpty() && allowedEmailDomains.isEmpty() && allowedGroups.isEmpty() && !oidcAllowAny) {
                    throw new IllegalArgumentException("oidc needs --allowed-user, --allowed-email-domain or --allowed-group "
                            + "(or --oidc-allow-any): otherwise every account of the identity provider gets in");
                }
            }
            default -> { }
        }
    }

    private static int intIn(String opt, String v, int min, int max) {
        try {
            int n = Integer.parseInt(v);
            if (n >= min && n <= max) {
                return n;
            }
        } catch (NumberFormatException ignored) {
            // fall through
        }
        throw new IllegalArgumentException(opt + " must be an integer between " + min + " and " + max);
    }
}
