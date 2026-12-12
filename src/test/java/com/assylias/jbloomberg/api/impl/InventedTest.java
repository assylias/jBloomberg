package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.Fields;
import com.bloomberglp.blpapi.Element;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The label enforced: a response built in code reaches a test only when that test says why no recording answers it.
 * <p>
 * The refusals below carry no {@link Unrecorded}, which is what makes them refusals: the stack the builder walks ends
 * at the test method that runs them, and neither that method nor this class says anything. The double's own entry
 * points for a message of its own making ask the same question of the same stack, so
 * {@link FakeTerminal#pushInventedState(String)} stands for all of them.
 */
@Tag("unit")
public class InventedTest {

    private static final String MESSAGE = " builds a Bloomberg response in code, which no recording says Bloomberg "
            + "would send. Answer it from a recording, or, if a terminal cannot produce it, annotate the test "
            + "@Unrecorded with the reason.";

    @Test
    public void aTestThatDoesNotSayWhyCannotBuildAResponse() {
        AssertionError e = assertThrows(AssertionError.class, () -> Invented.seq("ReferenceDataResponse"));

        assertEquals("InventedTest.aTestThatDoesNotSayWhyCannotBuildAResponse" + MESSAGE, e.getMessage());
    }

    @Test
    public void aTestThatDoesNotSayWhyCannotAskTheDoubleForOneEither() {
        FakeTerminal terminal = new FakeTerminal();

        AssertionError e = assertThrows(AssertionError.class, () -> terminal.pushInventedState("SessionSomething"));

        assertEquals("InventedTest.aTestThatDoesNotSayWhyCannotAskTheDoubleForOneEither" + MESSAGE, e.getMessage());
    }

    @Test
    public void aTestThatDoesNotSayWhyCannotLeaveOutASecurityOfARecordedResponse() {
        FakeTerminal terminal = new FakeTerminal()
                .answers(RequestName.REFERENCE_DATA, values -> values.remove("SIE GY Equity"));

        try (BloombergSession session = terminal.connect()) {
            Throwable e = assertThrows(Throwable.class,
                    () -> session.get(List.of("IBM US Equity", "SIE GY Equity"), List.of(Fields.PX_LAST)));

            Throwable cause = e;
            while (cause.getCause() != null && !(cause instanceof AssertionError)) cause = cause.getCause();
            assertEquals("InventedTest.aTestThatDoesNotSayWhyCannotLeaveOutASecurityOfARecordedResponse leaves out "
                    + "or repeats a whole entry of a recorded response, a shape no recording shows. Answer it from a "
                    + "recording, or annotate the test @Unrecorded with the reason.", cause.getMessage());
        }
    }

    @Test
    @Unrecorded("The label itself is the subject here: this test builds a response to show that a test which says why "
            + "is let through")
    public void aTestThatSaysWhyBuildsOneAndHandsItToTheDouble() {
        Element response = Invented.seq("AuthorizationSuccess").build();
        FakeTerminal terminal = new FakeTerminal();

        assertEquals("AuthorizationSuccess", response.name().toString());
        assertSame(terminal, terminal.authorisesWith(response));
    }
}
