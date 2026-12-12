package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Connection;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether a host is this machine, decided without looking up a name, and whether a connection is to the terminal on
 * this machine, which decides whether bbcomm is started and whether a failed start is explained by the terminal.
 */
@Tag("unit")
public class NetTest {

    @Test
    public void loopbackAndWildcardAreLocal() throws Exception {
        assertTrue(Net.isLocalhost("localhost"));
        assertTrue(Net.isLocalhost("127.0.0.1"));
        assertTrue(Net.isLocalhost("0.0.0.0"));
        assertTrue(Net.isLocalhost(InetAddress.getLoopbackAddress()));
    }

    @Test
    public void remoteAddressIsNotLocal() throws Exception {
        assertFalse(Net.isLocalhost(InetAddress.getByAddress(new byte[] {(byte) 192, 0, 2, 1}))); // TEST-NET-1
        assertFalse(Net.isLocalhost("192.0.2.1"));
    }

    @Test
    public void unknownHostIsNotLocal() {
        assertFalse(Net.isLocalhost("no-such-host.invalid"));
    }

    @Test
    public void localhostIsLocalWhateverItsCase() {
        assertTrue(Net.isLocalhost("LocalHost"));
        assertTrue(Net.isLocalhost("::1"));
    }

    /**
     * A name other than localhost is not looked up, so it never counts as this machine, even this machine's own name.
     */
    @Test
    public void namesAreNotLookedUp() throws Exception {
        String ownName = InetAddress.getLocalHost().getHostName();
        assertTrue(Net.isLocalhost(InetAddress.getByName(ownName)), "the test needs a name that is this machine");

        assertFalse(Net.isLocalhost(ownName));
    }

    // ---- the terminal on this machine -------------------------------------------------------------------------------

    private static final Connection.Tls TLS = Connection.Tls.of(Path.of("client.p12"), "password", Path.of("trust.p7"));

    @Test
    public void theDesktopConnectionIsTheTerminalOnThisMachine() {
        assertTrue(Net.isDesktop(Connection.desktop()));
        assertTrue(Net.isDesktop(Connection.server("127.0.0.1", 8194)));
    }

    @Test
    public void aConnectionWithTlsIsNotTheTerminal() {
        assertFalse(Net.isDesktop(Connection.server("localhost", 8194).tls(TLS)));
    }

    @Test
    public void aConnectionThatAcceptsOnlyTheServerApiIsNotTheTerminal() {
        assertFalse(Net.isDesktop(Connection.server("localhost", 8194).api(Connection.Api.SERVER)));
        assertTrue(Net.isDesktop(Connection.desktop().api(Connection.Api.DESKTOP)));
        assertTrue(Net.isDesktop(Connection.desktop().api(Connection.Api.AUTO)));
    }

    @Test
    public void aZeroFootprintConnectionIsNotTheTerminal() {
        assertFalse(Net.isDesktop(Connection.zfp(Connection.Zfp.PORT_8194, TLS)));
    }

    @Test
    public void aListWithARemoteHostIsNotTheTerminal() {
        assertFalse(Net.isDesktop(Connection.desktop().hosts(List.of(
                new Connection.Host("localhost", 8194), new Connection.Host("192.0.2.1", 8194)))));
    }
}
