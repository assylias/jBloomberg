package com.assylias.jbloomberg.api.impl;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where the recording of a logged-out terminal goes: only a run that saw a running terminal application refuse a
 * session writes where the committed recording is, so that a machine with no terminal at all never replaces it.
 */
@Tag("unit")
public class RecordSessionEventsTest {

    private static final OutageRecording.Roots COMMITTED =
            new OutageRecording.Roots(Recordings.RECORDED_RAW, Recordings.RECORDED_SOURCE);
    private static final OutageRecording.Roots BY_HAND =
            new OutageRecording.Roots(Recorder.RAW_BY_HAND, Recorder.RECORDED_BY_HAND);

    @Test
    public void aSessionRefusedByARunningTerminal_isTheCommittedRecording() {
        assertEquals(COMMITTED, RecordSessionEvents.rootsOfALoggedOutRun(false, true));
    }

    @Test
    public void aSessionRefusedWithNoTerminalRunning_goesUnderBuild() {
        assertEquals(BY_HAND, RecordSessionEvents.rootsOfALoggedOutRun(false, false));
    }

    @Test
    public void aSessionThatStarted_goesUnderBuild() {
        assertEquals(BY_HAND, RecordSessionEvents.rootsOfALoggedOutRun(true, true));
        assertEquals(BY_HAND, RecordSessionEvents.rootsOfALoggedOutRun(true, false));
    }

    /**
     * What tells a machine with a terminal from one without: the terminal application's process.
     */
    @Test
    @Tag("requires-bloomberg")
    public void theTerminalApplicationIsSeenRunning() {
        assertTrue(RecordSessionEvents.terminalApplicationRunning());
    }
}
