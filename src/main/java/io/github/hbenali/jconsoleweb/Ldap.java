package io.github.hbenali.jconsoleweb;

import java.util.Hashtable;
import javax.naming.AuthenticationException;
import javax.naming.Context;
import javax.naming.NamingException;
import javax.naming.directory.InitialDirContext;

/** Password check by simple bind against an LDAP server: the DN is built from a template. */
class Ldap {
    private final String url;
    private final String dnTemplate;

    Ldap(String url, String dnTemplate) {
        this.url = url;
        this.dnTemplate = dnTemplate;
    }

    boolean configured() {
        return url != null;
    }

    static void validate(String url, String template) {
        if (url == null || template == null) {
            throw new IllegalArgumentException("--ldap-url and --ldap-dn-template go together");
        }
        if (url.chars().anyMatch(Character::isWhitespace)) {
            // JNDI reads a space-separated list and falls back to the next URL, which may be clear-text ldap://
            throw new IllegalArgumentException("--ldap-url takes one URL");
        }
        if (!url.startsWith("ldaps://") && !url.startsWith("ldap://")) {
            throw new IllegalArgumentException("--ldap-url must start with ldaps:// or ldap://");
        }
        if (url.startsWith("ldap://")) {
            String host = url.substring(7).split("[:/]", 2)[0];
            if (!host.equals("localhost") && !host.equals("127.0.0.1") && !host.equals("[::1]")) {
                throw new IllegalArgumentException("--ldap-url ldap:// would send passwords in clear text; use ldaps://");
            }
        }
        if (!template.contains("{0}")) {
            throw new IllegalArgumentException("--ldap-dn-template must contain {0} for the user name, e.g. uid={0},ou=people,dc=example,dc=org");
        }
    }

    /** RFC 4514 escaping of a value placed inside a DN, so a user name cannot add RDNs. */
    static String escapeDn(String v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            boolean special = c == ',' || c == '+' || c == '"' || c == '\\' || c == '<' || c == '>' || c == ';' || c == '=';
            if (special || (i == 0 && (c == '#' || c == ' ')) || (i == v.length() - 1 && c == ' ')) {
                sb.append('\\');
            }
            if (c == 0) {
                sb.append("\\00");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    boolean bind(String user, char[] password) {
        // an empty password makes many servers treat the bind as anonymous, which "succeeds"
        if (user.isEmpty() || password.length == 0 || user.length() > 128) {
            return false;
        }
        Hashtable<String, Object> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, url);
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, dnTemplate.replace("{0}", escapeDn(user)));
        env.put(Context.SECURITY_CREDENTIALS, new String(password));
        env.put("com.sun.jndi.ldap.connect.timeout", "5000");
        env.put("com.sun.jndi.ldap.read.timeout", "5000");
        try {
            new InitialDirContext(env).close();
            return true;
        } catch (AuthenticationException e) {
            return false;
        } catch (NamingException e) {
            return false; // unreachable server etc.: treated as a failed login, details are not shown
        }
    }
}
