package io.github.hbenali.jconsoleweb;

import java.io.ObjectInputFilter;

/**
 * JMX and RMI deserialize whatever a monitored JVM sends back, so a hostile or compromised target could send gadget
 * objects. jconsole-web has no third-party classes on its class path, so the only legitimate payloads are JDK
 * management and RMI types; everything else is refused, with limits on depth, size and references.
 */
final class SerialFilter {
    static final String PATTERN = "maxdepth=20;maxrefs=200000;maxbytes=16777216;maxarray=1000000;"
            + "java.**;javax.management.**;javax.rmi.**;javax.security.auth.**;javax.net.**;"
            + "sun.rmi.**;sun.management.**;com.sun.jmx.**;com.sun.management.**;jdk.management.**;"
            + "com.sun.jndi.rmi.registry.**;!*";

    private SerialFilter() {}

    static ObjectInputFilter filter() {
        return ObjectInputFilter.Config.createFilter(PATTERN);
    }

    /** Installs the process-wide filter. Returns false when one is already set (for example with -Djdk.serialFilter). */
    static boolean install() {
        try {
            ObjectInputFilter.Config.setSerialFilter(filter());
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }
}
