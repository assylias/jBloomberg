package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.RequestException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the field catalogue remembers: the fields Bloomberg knows, not the names it does not.
 */
@Tag("unit")
public class FieldInfoCacheTest {

    /**
     * Recording FieldInfoRequest/XXX-d055df1ff84f: XXX is unknown, a fieldError BAD_FLD.
     */
    @Test
    public void aFieldBloombergDoesNotKnowIsAskedForAgain() {
        FakeTerminal terminal = new FakeTerminal();
        try (BloombergSession session = terminal.connect()) {
            assertTrue(session.fieldInfo("XXX").isEmpty());
            assertTrue(session.fieldInfo("XXX").isEmpty());

            assertEquals(2, terminal.sent(RequestName.FIELD_INFO).size(), "an unknown name is not remembered");
        }
    }

    @Test
    @Unrecorded("No field service error other than an unknown field was ever answered; the shape is the recorded "
            + "fieldError with another category")
    public void aFieldServiceErrorOtherThanAnUnknownFieldFailsTheCall() {
        FakeTerminal terminal = new FakeTerminal().answersInvented(RequestName.FIELD_INFO,
                Invented.seq("fieldResponse").with(Invented.arr("fieldData").add(Invented.seq("fieldData")
                        .with(Invented.string("id", "PX_LAST"))
                        .with(Invented.seq("fieldError")
                                .with(Invented.string("source", "apiflds"))
                                .with(Invented.integer("code", 7))
                                .with(Invented.string("category", "LIMIT"))
                                .with(Invented.string("message", "Daily capacity reached"))))).build());
        try (BloombergSession session = terminal.connect()) {
            RequestException e = assertThrows(RequestException.class, () -> session.fieldInfo("PX_LAST"));
            assertEquals("LIMIT", e.category());
            assertEquals(7, e.code());
            assertTrue(e.getMessage().contains("PX_LAST"), e.getMessage());

            assertThrows(RequestException.class, () -> session.fieldInfo("PX_LAST"));
            assertEquals(2, terminal.sent(RequestName.FIELD_INFO).size(), "a failure is not remembered");
        }
    }
}
