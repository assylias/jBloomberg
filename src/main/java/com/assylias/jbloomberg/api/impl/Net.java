package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Connection;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;

/**
 * Whether a connection is to the Bloomberg terminal on this machine, which decides whether starting bbcomm is relevant
 * and whether a failed start is explained by the terminal. No name is looked up: a host is this machine when it is
 * {@code localhost} or one of its addresses written as such, so deciding costs nothing and cannot block.
 */
final class Net {

    private Net() {
    }

    /**
     * A connection to the terminal on this machine: every host is this machine, and it uses neither TLS, which the
     * terminal does not, nor Zero-Footprint, which names no host at all, nor the Server API alone, which the terminal
     * does not serve.
     */
    static boolean isDesktop(Connection connection) {
        return connection.zfp() == null && connection.tls() == null && !connection.hosts().isEmpty()
                && connection.api().orElse(Connection.Api.AUTO) != Connection.Api.SERVER
                && connection.hosts().stream().allMatch(host -> isLocalhost(host.host()));
    }

    static boolean isLocalhost(String host) {
        if (host.equalsIgnoreCase("localhost")) return true;
        if (!isAddress(host)) return false;
        try {
            return isLocalhost(InetAddress.getByName(host));
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * Whether a host is written as an IPv4 or IPv6 address, which {@link InetAddress#getByName} reads without a lookup.
     */
    private static boolean isAddress(String host) {
        return host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") || host.matches("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");
    }

    static boolean isLocalhost(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress()) return true;
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException e) {
            return false;
        }
    }
}
