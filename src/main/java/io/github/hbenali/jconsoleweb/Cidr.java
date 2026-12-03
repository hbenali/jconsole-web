package io.github.hbenali.jconsoleweb;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** An address or CIDR block, for the --trusted-proxy list. */
final class Cidr {
    private final byte[] net;
    private final int bits;

    private Cidr(byte[] net, int bits) {
        this.net = net;
        this.bits = bits;
    }

    static Cidr parse(String s) {
        try {
            int slash = s.indexOf('/');
            String addr = slash < 0 ? s : s.substring(0, slash);
            if (!addr.matches("[0-9a-fA-F:.]+")) {
                throw new IllegalArgumentException("--trusted-proxy takes IP addresses or CIDR blocks, not names: " + s);
            }
            byte[] b = InetAddress.getByName(addr).getAddress();
            int bits = slash < 0 ? b.length * 8 : Integer.parseInt(s.substring(slash + 1));
            if (bits < 0 || bits > b.length * 8) {
                throw new IllegalArgumentException("bad prefix length in " + s);
            }
            return new Cidr(b, bits);
        } catch (UnknownHostException | NumberFormatException e) {
            throw new IllegalArgumentException("bad --trusted-proxy value: " + s);
        }
    }

    /** Private, loopback and link-local space: a proxy's network may be as wide as these blocks. */
    private static final Cidr[] PRIVATE = {
        parse("10.0.0.0/8"), parse("172.16.0.0/12"), parse("192.168.0.0/16"), parse("100.64.0.0/10"),
        parse("127.0.0.0/8"), parse("169.254.0.0/16"), parse("fc00::/7"), parse("fe80::/10"), parse("::1/128"),
    };

    /** This block lies entirely inside {@code outer}. */
    private boolean within(Cidr outer) {
        if (net.length != outer.net.length || bits < outer.bits) {
            return false;
        }
        try {
            return outer.contains(InetAddress.getByAddress(net));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * True for blocks too wide to be "the proxy's network": in public space wider than an IPv4 /16 or an IPv6 /48
     * (one site); in private space wider than the private block itself (10/8, 172.16/12, fc00::/7, ...).
     */
    boolean tooWide() {
        for (Cidr p : PRIVATE) {
            if (within(p)) {
                return false;
            }
        }
        return bits < (net.length == 4 ? 16 : 48);
    }

    boolean contains(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length != net.length) {
            return false;
        }
        int full = bits / 8;
        for (int i = 0; i < full; i++) {
            if (b[i] != net[i]) {
                return false;
            }
        }
        int rem = bits % 8;
        if (rem == 0) {
            return true;
        }
        int mask = 0xFF << (8 - rem);
        return (b[full] & mask) == (net[full] & mask);
    }
}
