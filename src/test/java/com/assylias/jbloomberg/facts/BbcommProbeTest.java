package com.assylias.jbloomberg.facts;

import com.assylias.jbloomberg.api.Bloomberg;
import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Session;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a running bbcomm reacts to the probe the library uses to know it accepts connections: a TCP connection opened
 * and closed at once, with nothing sent (Desktop API, blpapi 3.26.10.1, first observed in November 2026).
 * <p>
 * It tolerates it: after five such connections a session starts and answers a reference data request, and so does a
 * session of the library that connects with {@code autoStartBbcomm} on (which opens one more before blpapi connects).
 * <p>
 * Run with {@code ./gradlew test -Pgroups=requires-bloomberg --tests "*BbcommProbeTest"}.
 */
@Tag("requires-bloomberg")
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class BbcommProbeTest {

    private static final String SECURITY = "IBM US Equity";

    @Test
    void connectionsOpenedAndClosedWithNothingSentDoNotDisturbASession() throws Exception {
        for (int i = 0; i < 5; i++) probe();

        Session session = Blpapi.desktop(null, Blpapi.REFDATA);
        try {
            Map<String, Element> data = Blpapi.reference(session, List.of(SECURITY), List.of("PX_LAST"), Map.of());
            Element fields = data.get(SECURITY);
            assertNotNull(fields, "no answer for " + SECURITY);
            assertTrue(Blpapi.hasValue(fields, "PX_LAST"), "no PX_LAST: " + fields);
        } finally {
            session.stop();
        }
    }

    @Test
    void aLibrarySessionThatProbesBbcommConnectsAndAnswers() {
        Connection connection = Connection.desktop().autoStartBbcomm(true).connectTimeout(Duration.ofSeconds(30));
        try (BloombergSession session = Bloomberg.connect(connection)) {
            Double last = assertDoesNotThrow(() -> session.get(SECURITY, Fields.PX_LAST));
            assertNotNull(last);
        }
    }

    private static void probe() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", 8194), 250);
        }
    }
}
