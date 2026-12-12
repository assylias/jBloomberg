package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Authorisation;
import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.SessionChange;
import com.assylias.jbloomberg.api.Fields;
import com.assylias.jbloomberg.api.SessionState;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The entry point and how a {@link Connection} becomes Bloomberg's own options.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class ConnectingTest {

    // ---- the connection -------------------------------------------------------------------------------------------

    @Test
    public void aDesktopConnectionBecomesLocalhost() {
        Sessions.Prepared prepared = Sessions.options(Connection.desktop());
        SessionOptions options = prepared.options();

        assertEquals(1, options.getServerAddresses().length);
        assertEquals("localhost", options.getServerAddresses()[0].host());
        assertEquals(8194, options.getServerAddresses()[0].port());
        assertTrue(options.getAutoRestartOnDisconnection(), "a terminal that logs out and back in keeps its session");
        assertNull(prepared.sessionIdentity());
    }

    @Test
    public void everyHostIsPassedOnInOrder() {
        Connection connection = Connection.desktop().hosts(List.of(
                new Connection.Host("primary", 8194), new Connection.Host("secondary", 8195)));
        SessionOptions options = Sessions.options(connection).options();

        assertEquals(2, options.getServerAddresses().length);
        assertEquals("primary", options.getServerAddresses()[0].host());
        assertEquals("secondary", options.getServerAddresses()[1].host());
        assertEquals(8195, options.getServerAddresses()[1].port());
    }

    @Test
    public void autoRestartAndTheSessionIdentityArePassedOn() {
        Connection connection = Connection.server("bpipe", 8194)
                .autoRestart(false)
                .sessionIdentity(Authorisation.application("myApp"));
        Sessions.Prepared prepared = Sessions.options(connection);

        assertFalse(prepared.options().getAutoRestartOnDisconnection());
        assertNotNull(prepared.sessionIdentity(), "the authorisation of the session identity has a correlation id");
        assertEquals(Sessions.SESSION_IDENTITY, prepared.sessionIdentity());
        String options = prepared.options().toString();
        assertTrue(options.contains(
                "sessionIdentityOptions = AuthOptions [type = APP, application = Application [name = myApp]]"), options);
        assertTrue(options.contains("sessionIdentityCorrelationId = " + prepared.sessionIdentity()), options);
    }

    /**
     * blpapi tries every host of the list in turn, however many there are: six hosts that refuse the connection and a
     * seventh that accepts it, with blpapi's default number of start attempts (three).
     */
    @Test
    public void everyHostIsTriedWhateverTheirNumber() throws Exception {
        try (ServerSocket listening = new ServerSocket(0)) {
            List<Connection.Host> hosts = new ArrayList<>();
            for (int i = 0; i < 6; i++) hosts.add(new Connection.Host("localhost", closedPort()));
            hosts.add(new Connection.Host("localhost", listening.getLocalPort()));
            SessionOptions options = Sessions.options(Connection.desktop().hosts(hosts).autoRestart(false)).options();
            Session session = new Session(options, (event, s) -> { });
            listening.setSoTimeout(10_000);
            session.startAsync();
            try (Socket reached = listening.accept()) {
                assertTrue(reached.isConnected());
            } finally {
                session.stop();
            }
        }
    }

    // ---- blpapi's session options ---------------------------------------------------------------------------------

    @Test
    public void unsetSessionOptionsLeaveBlpapisDefaults() {
        SessionOptions fresh = new SessionOptions();
        SessionOptions options = Sessions.options(Connection.desktop()).options();

        assertEquals(keepAliveEnabled(fresh), keepAliveEnabled(options));
        assertEquals(fresh.getDefaultKeepAliveInactivityTime(), options.getDefaultKeepAliveInactivityTime());
        assertEquals(fresh.getDefaultKeepAliveResponseTimeout(), options.getDefaultKeepAliveResponseTimeout());
        assertEquals(fresh.getMaxEventQueueSize(), options.getMaxEventQueueSize());
        assertEquals(fresh.getMaxPendingRequests(), options.getMaxPendingRequests());
        assertEquals(fresh.getMaxSendCacheSize(), options.getMaxSendCacheSize());
        assertEquals(fresh.numStartAttempts(), options.numStartAttempts());
        assertEquals(fresh.getServiceCheckTimeout(), options.getServiceCheckTimeout());
        assertEquals(fresh.getServiceDownloadTimeout(), options.getServiceDownloadTimeout());
        assertEquals(fresh.getSlowConsumerWarningHiWaterMark(), options.getSlowConsumerWarningHiWaterMark());
        assertEquals(fresh.getSlowConsumerWarningLoWaterMark(), options.getSlowConsumerWarningLoWaterMark());
        assertEquals(fresh.getBandwidthSaveModeDisabled(), options.getBandwidthSaveModeDisabled());
        assertEquals(fresh.getSessionName(), options.getSessionName());
        assertEquals(fresh.getClientMode(), options.getClientMode());
    }

    /**
     * The defaults the Javadoc of {@link Connection} gives for the session options it leaves unset.
     */
    @Test
    public void theDefaultsTheJavadocGivesAreBlpapis() {
        SessionOptions fresh = new SessionOptions();

        assertTrue(keepAliveEnabled(fresh));
        assertEquals(20_000, fresh.getDefaultKeepAliveInactivityTime());
        assertEquals(5_000, fresh.getDefaultKeepAliveResponseTimeout());
        assertEquals(10_000, fresh.getMaxEventQueueSize());
        assertEquals(1024, fresh.getMaxPendingRequests());
        assertEquals(128 << 20, fresh.getMaxSendCacheSize());
        assertEquals(3, fresh.numStartAttempts());
        assertEquals(60_000, fresh.getServiceCheckTimeout());
        assertEquals(120_000, fresh.getServiceDownloadTimeout());
        assertEquals(0.75f, fresh.getSlowConsumerWarningHiWaterMark());
        assertEquals(0.5f, fresh.getSlowConsumerWarningLoWaterMark());
        assertFalse(fresh.getBandwidthSaveModeDisabled());
        assertNull(fresh.getSessionName());
        assertEquals(SessionOptions.ClientMode.AUTO, fresh.getClientMode());
    }

    @Test
    public void everySessionOptionSetIsPassedOn() {
        Connection connection = Connection.desktop()
                .keepAlive(false)
                .keepAliveIdleTime(Duration.ofSeconds(7))
                .keepAliveResponseTimeout(Duration.ofMillis(1500))
                .maxQueuedEvents(500)
                .maxPendingRequests(64)
                .maxSendCacheSize(4096)
                .startAttempts(5)
                .schemaCheckTimeout(Duration.ofSeconds(11))
                .schemaDownloadTimeout(Duration.ofMinutes(4))
                .slowConsumerWarning(0.9, 0.25)
                .bandwidthSaving(false)
                .sessionName("prices")
                .api(Connection.Api.DESKTOP);
        SessionOptions options = Sessions.options(connection).options();

        assertFalse(keepAliveEnabled(options));
        assertEquals(7_000, options.getDefaultKeepAliveInactivityTime());
        assertEquals(1_500, options.getDefaultKeepAliveResponseTimeout());
        assertEquals(500, options.getMaxEventQueueSize());
        assertEquals(64, options.getMaxPendingRequests());
        assertEquals(4096, options.getMaxSendCacheSize());
        assertEquals(5, options.numStartAttempts());
        assertEquals(11_000, options.getServiceCheckTimeout());
        assertEquals(240_000, options.getServiceDownloadTimeout());
        assertEquals(0.9f, options.getSlowConsumerWarningHiWaterMark());
        assertEquals(0.25f, options.getSlowConsumerWarningLoWaterMark());
        assertTrue(options.getBandwidthSaveModeDisabled());
        assertEquals("prices", options.getSessionName());
        assertEquals(SessionOptions.ClientMode.DAPI, options.getClientMode());
    }

    @Test
    public void theOppositeValuesArePassedOnToo() {
        Connection connection = Connection.desktop().keepAlive(true).bandwidthSaving(true);
        SessionOptions options = Sessions.options(connection).options();

        assertTrue(keepAliveEnabled(options));
        assertFalse(options.getBandwidthSaveModeDisabled());
        assertEquals(SessionOptions.ClientMode.AUTO,
                Sessions.options(connection.api(Connection.Api.AUTO)).options().getClientMode());
        assertEquals(SessionOptions.ClientMode.SAPI,
                Sessions.options(connection.api(Connection.Api.SERVER)).options().getClientMode());
    }

    @Test
    public void theSessionOptionsApplyToAZeroFootprintConnection() {
        Connection.Tls tls = Connection.Tls.of(Path.of("client.pk12"), "secret", Path.of("trust.pk7"));
        Connection connection = Connection.zfp(Connection.Zfp.PORT_8194, tls).maxQueuedEvents(500).sessionName("zfp");
        SessionOptions options = Sessions.options(connection, (port, t) -> new SessionOptions(),
                DefaultSession.deadline(connection)).options();

        assertEquals(500, options.getMaxEventQueueSize());
        assertEquals("zfp", options.getSessionName());
    }

    /**
     * Each setting refuses what blpapi's setter refuses, and accepts the bound blpapi accepts.
     */
    @Test
    public void theRangesAreThoseBlpapiAccepts() {
        Connection c = Connection.desktop();
        SessionOptions blp = new SessionOptions();

        assertRefusedByBoth(() -> c.keepAliveIdleTime(Duration.ofMillis(249)),
                () -> blp.setDefaultKeepAliveInactivityTime(249));
        assertRefusedByBoth(() -> c.keepAliveIdleTime(Duration.ZERO), () -> blp.setDefaultKeepAliveInactivityTime(0));
        c.keepAliveIdleTime(Duration.ofMillis(250));
        blp.setDefaultKeepAliveInactivityTime(250);

        assertRefusedByBoth(() -> c.keepAliveResponseTimeout(Duration.ZERO),
                () -> blp.setDefaultKeepAliveResponseTimeout(0));
        c.keepAliveResponseTimeout(Duration.ofMillis(1));
        blp.setDefaultKeepAliveResponseTimeout(1);

        assertRefusedByBoth(() -> c.maxQueuedEvents(0), () -> blp.setMaxEventQueueSize(0));
        c.maxQueuedEvents(1);
        blp.setMaxEventQueueSize(1);

        assertRefusedByBoth(() -> c.schemaCheckTimeout(Duration.ZERO), () -> blp.setServiceCheckTimeout(0));
        c.schemaCheckTimeout(Duration.ofMillis(1));
        blp.setServiceCheckTimeout(1);

        assertRefusedByBoth(() -> c.schemaDownloadTimeout(Duration.ZERO), () -> blp.setServiceDownloadTimeout(0));
        c.schemaDownloadTimeout(Duration.ofMillis(1));
        blp.setServiceDownloadTimeout(1);

        assertRefusedByBoth(() -> c.slowConsumerWarning(0, 0), () -> blp.setSlowConsumerWarningHiWaterMark(0));
        assertRefusedByBoth(() -> c.slowConsumerWarning(1.1, 0.5), () -> blp.setSlowConsumerWarningHiWaterMark(1.1f));
        assertRefusedByBoth(() -> c.slowConsumerWarning(1, -0.1), () -> blp.setSlowConsumerWarningLoWaterMark(-0.1f));
        assertRefusedByBoth(() -> c.slowConsumerWarning(1, 1), () -> blp.setSlowConsumerWarningLoWaterMark(1));
        c.slowConsumerWarning(1, 0);
        blp.setSlowConsumerWarningHiWaterMark(1);
        blp.setSlowConsumerWarningLoWaterMark(0);

        assertRefusedByBoth(() -> c.sessionName("x".repeat(101)), () -> blp.setSessionName("x".repeat(101)));
        c.sessionName("x".repeat(100));
        blp.setSessionName("x".repeat(100));

        int largest = Integer.MAX_VALUE;
        Duration longest = Duration.ofMillis(largest);
        c.keepAliveIdleTime(longest).keepAliveResponseTimeout(longest).schemaCheckTimeout(longest)
                .schemaDownloadTimeout(longest).maxQueuedEvents(largest).maxPendingRequests(largest)
                .maxSendCacheSize(largest).startAttempts(largest);
        blp.setDefaultKeepAliveInactivityTime(largest);
        blp.setDefaultKeepAliveResponseTimeout(largest);
        blp.setServiceCheckTimeout(largest);
        blp.setServiceDownloadTimeout(largest);
        blp.setMaxEventQueueSize(largest);
        Duration tooLong = longest.plusMillis(1);
        assertThrows(IllegalArgumentException.class, () -> c.keepAliveIdleTime(tooLong));
        assertThrows(IllegalArgumentException.class, () -> c.keepAliveResponseTimeout(tooLong));
        assertThrows(IllegalArgumentException.class, () -> c.schemaCheckTimeout(tooLong));
        assertThrows(IllegalArgumentException.class, () -> c.schemaDownloadTimeout(tooLong));
    }

    /**
     * blpapi takes values its Javadoc calls undefined, or that make no sense: a water mark that is not a number, a low
     * mark above the high one, a count of zero. The connection refuses them.
     */
    @Test
    public void whatBlpapiLeavesUndefinedIsRefused() {
        Connection c = Connection.desktop();
        SessionOptions blp = new SessionOptions();
        blp.setSlowConsumerWarningHiWaterMark(Float.NaN);
        blp.setSlowConsumerWarningLoWaterMark(0.9f);
        blp.setMaxPendingRequests(0);
        blp.setMaxSendCacheSize(0);
        blp.setNumStartAttempts(0);

        assertThrows(IllegalArgumentException.class, () -> c.slowConsumerWarning(Double.NaN, 0.5));
        assertThrows(IllegalArgumentException.class, () -> c.slowConsumerWarning(0.75, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> c.slowConsumerWarning(0.5, 0.9));
        assertThrows(IllegalArgumentException.class, () -> c.slowConsumerWarning(0.5, 0.5));
        assertThrows(IllegalArgumentException.class, () -> c.slowConsumerWarning(1e-50, 0));
        assertThrows(IllegalArgumentException.class, () -> c.maxPendingRequests(0));
        assertThrows(IllegalArgumentException.class, () -> c.maxSendCacheSize(0));
        assertThrows(IllegalArgumentException.class, () -> c.startAttempts(0));
    }

    private static void assertRefusedByBoth(Runnable connection, Runnable blpapi) {
        assertThrows(IllegalArgumentException.class, connection::run, "the connection accepted it");
        assertThrows(IllegalArgumentException.class, blpapi::run, "blpapi accepts it now");
    }

    /**
     * blpapi has no getter for it; its {@code toString} shows it.
     */
    private static boolean keepAliveEnabled(SessionOptions options) {
        String text = options.toString();
        if (text.contains("keepAliveEnabled = true")) return true;
        if (text.contains("keepAliveEnabled = false")) return false;
        throw new AssertionError("no keepAliveEnabled in " + text);
    }

    // ---- what a failed connection says --------------------------------------------------------------------------------

    /**
     * A real blpapi session to a port of this machine where nothing listens, which is what a terminal that is not
     * running looks like: the caller is told where it connected and what to check, whatever words Bloomberg used.
     */
    @Test
    public void aRefusedDesktopConnectionNamesTheHostAndSaysWhatToCheck() throws Exception {
        int port = closedPort();
        Connection connection = Connection.server("localhost", port).autoRestart(false)
                .connectTimeout(Duration.ofSeconds(20));

        ConnectionException e = assertThrows(ConnectionException.class, () -> Bloomberg.connect(connection));
        assertTrue(e.getMessage().contains("localhost:" + port), e.getMessage());
        assertTrue(e.getMessage().endsWith(
                "The Bloomberg terminal must be running and you must be logged in to it on this machine."), e.getMessage());
    }

    @Test
    public void aRefusedServerConnectionNamesEveryHost() {
        Connection connection = Connection.desktop().hosts(List.of(
                new Connection.Host("bpipe-a", 8194), new Connection.Host("bpipe-b", 8195)));

        ConnectionException e = assertThrows(ConnectionException.class,
                () -> new FakeTerminal().startupFails().connect(connection));
        assertTrue(e.getMessage().contains("bpipe-a:8194, bpipe-b:8195"), e.getMessage());
        assertFalse(e.getMessage().contains("terminal"), e.getMessage());
    }

    /**
     * TLS credentials that cannot be loaded end a session that was starting, as every other start failure does, and
     * the message says what blpapi said about them.
     */
    @Test
    public void credentialsThatCannotBeLoadedEndASessionThatWasStarting() {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        Connection connection = Connection.server("bpipe", 8194)
                .tls(Connection.Tls.of(Path.of("missing.p12"), "password", Path.of("missing.p7")))
                .onStateChange(changes::add);

        ConnectionException e = assertThrows(ConnectionException.class, () -> new FakeTerminal().connect(connection));
        assertTrue(e.getMessage().startsWith("Could not load the TLS credentials: "), e.getMessage());
        assertTrue(e.getMessage().contains("missing.p12"), e.getMessage());
        assertFalse(e.getMessage().contains("password"), e.getMessage());
        assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), changes.stream().map(SessionChange::state).toList());
    }

    @Test
    public void aZeroFootprintLookupThatFailsSaysWhy() {
        List<SessionChange> changes = new CopyOnWriteArrayList<>();
        Connection connection = zfp().onStateChange(changes::add);

        ConnectionException e = assertThrows(ConnectionException.class, () -> new FakeTerminal()
                .connecting(connection, UnaryOperator.identity(), (host, deadline) -> { }, (port, tls) -> {
                    throw new IllegalStateException("Timed out while retrieving playlist");
                }).get());
        assertEquals("Could not fetch the Zero-Footprint session options: Timed out while retrieving playlist",
                e.getMessage());
        assertEquals(List.of(SessionState.STARTING, SessionState.TERMINATED), changes.stream().map(SessionChange::state).toList());
    }

    /**
     * blpapi's lookup can take two minutes; the connect timeout bounds it, and the lookup is interrupted.
     */
    @Test
    public void theConnectTimeoutBoundsTheZeroFootprintLookup() {
        AtomicBoolean interrupted = new AtomicBoolean();
        Connection connection = zfp().connectTimeout(Duration.ofMillis(300));

        long start = System.nanoTime();
        ConnectionException e = assertThrows(ConnectionException.class, () -> new FakeTerminal()
                .connecting(connection, UnaryOperator.identity(), (host, deadline) -> { }, (port, tls) -> {
                    try {
                        Thread.sleep(20_000);
                    } catch (InterruptedException stopped) {
                        interrupted.set(true);
                        throw stopped;
                    }
                    return new SessionOptions();
                }).get());
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(millis < 2_000, "connect returned after " + millis + " ms with a connect timeout of 300 ms");
        assertTrue(e.getMessage().contains("within PT0.3S"), e.getMessage());
        assertTrue(waitFor(interrupted), "the lookup was left running");
    }

    // ---- bbcomm ---------------------------------------------------------------------------------------------------

    @Test
    public void aZeroFootprintConnectionNeverStartsBbcomm() {
        AtomicInteger starts = new AtomicInteger();
        Connection connection = zfp().autoStartBbcomm(true);

        try (BloombergSession session = new FakeTerminal().connecting(connection, UnaryOperator.identity(),
                (host, deadline) -> starts.incrementAndGet(), (port, tls) -> new SessionOptions()).get()) {
            assertEquals(SessionState.STARTED, session.state());
        }
        assertEquals(0, starts.get());
    }

    @Test
    public void bbcommIsStartedForTheTerminalOnThisMachine() {
        List<Connection.Host> asked = new CopyOnWriteArrayList<>();
        Connection connection = Connection.desktop().autoStartBbcomm(true);

        try (BloombergSession session = new FakeTerminal().connecting(connection, UnaryOperator.identity(),
                (host, deadline) -> asked.add(host), (port, tls) -> new SessionOptions()).get()) {
            assertEquals(SessionState.STARTED, session.state());
        }
        assertEquals(List.of(new Connection.Host("localhost", 8194)), asked);
    }

    private static Connection zfp() {
        return Connection.zfp(Connection.Zfp.PORT_8194,
                Connection.Tls.of(Path.of("client.p12"), "password", Path.of("trust.p7")));
    }

    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static boolean waitFor(AtomicBoolean condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.get() && System.nanoTime() < deadline) Thread.onSpinWait();
        return condition.get();
    }

    /**
     * Connecting for real needs a terminal, so it is tagged {@code requires-bloomberg} and left out of a default run.
     */
    @Test @Tag("requires-bloomberg")
    public void connectingToTheTerminal() {
        try (BloombergSession session = Bloomberg.connect()) {
            assertEquals(SessionState.STARTED, session.state());
            FieldData data = session.get(List.of("IBM US Equity"), List.of(Fields.PX_LAST)).orThrow().get("IBM US Equity");
            assertTrue(data.require(Fields.PX_LAST) > 0);
        }
    }
}
