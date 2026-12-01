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
