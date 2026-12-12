package com.assylias.jbloomberg.facts;

import com.bloomberglp.blpapi.Message;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SessionOptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What blpapi says when a Desktop API session starts on a machine whose terminal runs but nobody is logged in to it.
 * blpapi 3.16.1.2 refused the start with {@code SessionStartupFailure}, reason {@code CONNECTION_FAILURE}; blpapi
 * 3.26.10.1 refuses it with category {@code IO_ERROR}, "Failed to finish connect. Connection refused: getsockopt", as
 * for a port nothing listens on (November 2026). The library
 * tells the caller of any refused start on the terminal of this machine that the terminal must be running and logged
 * in, so what matters is that the start is refused, whatever the reason says.
 * <p>
 * A person must act: log out of the terminal (bbcomm keeps running), then run
 * {@code ./gradlew test -Pgroups=manual --tests "*LoggedOutTerminalTest" -i}, then log back in. The session
 * status messages are written to {@code build/terminal-facts/logged-out.txt}.
 */
@Tag("manual")
class LoggedOutTerminalTest {

    private static final String NAME = "logged-out";

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    void aStartOnALoggedOutTerminalIsRefused() throws Exception {
        List<Message> statuses = new CopyOnWriteArrayList<>();
        SessionOptions options = new SessionOptions();
        options.setServerAddresses(
                new SessionOptions.ServerAddress[] {new SessionOptions.ServerAddress("localhost", 8194)});
        options.setAutoRestartOnDisconnection(false);
        Session session = new Session(options, (event, s) -> event.forEach(message -> {
            String type = message.messageType().toString();
            if (type.startsWith("Session")) statuses.add(message);
        }));
        Blpapi.report(NAME, "starting a Desktop API session; the terminal must be logged out");
        session.startAsync();
        try {
            Blpapi.await(() -> statuses.stream().anyMatch(LoggedOutTerminalTest::decides), Duration.ofSeconds(60));
        } finally {
            session.stop();
        }
        for (Message message : statuses) Blpapi.report(NAME, Blpapi.oneLine(message));

        List<String> types = statuses.stream().map(m -> m.messageType().toString()).toList();
        assertTrue(types.contains("SessionStartupFailure") || types.contains("SessionStarted"),
                "blpapi neither started nor refused the session within 60 s: " + types);
        assertEquals(List.of(), types.stream().filter("SessionStarted"::equals).toList(),
                "blpapi started a session on a logged-out terminal, so connect succeeds and no start failure can tell "
                        + "the caller to log in");
    }

    private static boolean decides(Message message) {
        String type = message.messageType().toString();
        return type.equals("SessionStarted") || type.equals("SessionStartupFailure") || type.equals("SessionTerminated");
    }
}
