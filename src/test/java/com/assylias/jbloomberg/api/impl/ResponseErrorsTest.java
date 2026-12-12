package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergSession;
import com.assylias.jbloomberg.api.DataError;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldData;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.History;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.RequestException;
import com.assylias.jbloomberg.api.Result;
import com.assylias.jbloomberg.api.SecurityError;
import com.assylias.jbloomberg.api.testing.FakeBloombergSession;
import com.bloomberglp.blpapi.Element;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each error a response reports is reported once, and attached to the handle it concerns.
 */
@Tag("unit")
public class ResponseErrorsTest {

    private static final String IBM = "IBM US Equity";
    private static final Field<Double> PX_LAST = Field.of("PX_LAST", Double.class);
    private static final Field<Double> EPS_1FY = Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "1FY");
    private static final Field<Double> EPS_2FY = Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "2FY");

    private static Element unknownSecurity() {
        return Invented.seq("ReferenceDataResponse").with(Invented.arr("securityData").add(
                Invented.securityData("XXX")
                        .with(Invented.errorInfo("securityError", "BAD_SEC", "INVALID_SECURITY", 15,
                                "Unknown/Invalid Security"))
                        .with(Invented.arr("fieldExceptions"))
                        .with(Invented.seq("fieldData")))).build();
    }

    private static Element epsRefused(String message) {
        return Invented.seq("ReferenceDataResponse").with(Invented.arr("securityData").add(
                Invented.securityData(IBM)
                        .with(Invented.arr("fieldExceptions").add(Invented.seq("fieldExceptions")
                                .with(Invented.string("fieldId", "BEST_EPS"))
                                .with(Invented.errorInfo("errorInfo", "BAD_FLD", "NOT_APPLICABLE_TO_REF_DATA", 9,
                                        message))))
                        .with(Invented.seq("fieldData")))).build();
    }

    @Test
    @Unrecorded("A security error answered to each of two override groups, the shape of the recorded BAD_SEC")
    public void aSecurityErrorRepeatedByEachOverrideGroupIsReportedOnce() {
        Parsers.Reference parser = new Parsers.Reference(List.of(PX_LAST, EPS_1FY));

        parser.add(unknownSecurity(), List.of(PX_LAST));
        parser.add(unknownSecurity(), List.of(EPS_1FY));

        assertEquals(List.of(new SecurityError("XXX", "BAD_SEC", "INVALID_SECURITY", 15, "Unknown/Invalid Security")),
                parser.result().errors());
    }

    record Eps(@Nullable Double pxLast, @Overriding("BEST_FPERIOD_OVERRIDEX=1FY") @Nullable Double bestEps) {}

    /**
     * An override field Bloomberg does not know fails its request as a whole, with Bloomberg's category and a message
     * naming the override; the call fails rather than reporting the group's fields as missing.
     */
    @Test
    public void anUnknownOverrideFieldFailsTheCallNamingIt() {
        try (BloombergSession session = new FakeTerminal().connect()) {
            RequestException e = assertThrows(RequestException.class,
                    () -> session.get(List.of(IBM), Eps.class));
            assertEquals("BAD_ARGS", e.category());
            assertTrue(e.getMessage().contains("BEST_FPERIOD_OVERRIDEX"), e.getMessage());
        }
    }

    /**
     * A history fails as a whole too, with an error of its own: Bloomberg gives it a subcategory and code the reference
     * request does not have, and does not name the override.
     */
    @Test
    public void anUnknownOverrideFieldFailsAHistoryWithItsOwnError() {
        History week = History.between(RecordedWindows.HISTORY.from(), RecordedWindows.HISTORY.to())
                .override("BEST_FPERIOD_OVERRIDEX", "1FY");
        try (BloombergSession session = new FakeTerminal().connect()) {
            RequestException e = assertThrows(RequestException.class,
                    () -> session.history(List.of(IBM), PX_LAST, week));
            assertEquals("BAD_ARGS", e.category());
            assertEquals("INVALID_OVERRIDE_FIELD", e.subcategory());
            assertEquals(27, e.code());
            assertTrue(e.getMessage().contains("Invalid override field id specified"), e.getMessage());
        }
    }

    @Test
    public void aSecurityAskedForTwiceIsSentOnce() {
        assertEquals(List.of("XXX", IBM), Requests.securities(List.of("XXX", IBM, "XXX", IBM)));
    }

    @Test
    @Unrecorded("Two handles of one field, each in its own override group, refused with different messages")
    public void twoHandlesOfOneFieldEachKeepTheirOwnReason() {
        Parsers.Reference parser = new Parsers.Reference(List.of(EPS_1FY, EPS_2FY));
        parser.add(Invented.seq("ReferenceDataResponse").with(Invented.arr("securityData").add(
                Invented.securityData(IBM).with(Invented.arr("fieldExceptions"))
                        .with(Invented.seq("fieldData").with(Invented.number("PX_LAST", 1.5))))).build(), List.of());
        parser.add(epsRefused("one year ahead refused"), List.of(EPS_1FY));
        parser.add(epsRefused("two years ahead refused"), List.of(EPS_2FY));

        Result<Map<String, FieldData>> result = parser.result();
        FieldData data = result.value().get(IBM);
        DataError first = assertThrows(MissingValueException.class, () -> data.require(EPS_1FY)).reason();
        DataError second = assertThrows(MissingValueException.class, () -> data.require(EPS_2FY)).reason();

        assertEquals(EPS_1FY, ((FieldError) first).field());
        assertEquals("one year ahead refused", first.message());
        assertEquals(EPS_2FY, ((FieldError) second).field());
        assertEquals("two years ahead refused", second.message());
        assertEquals(2, result.errors().size());
    }

    /**
     * An error of one handle of a field, in one override group, says nothing of another handle of that field, which
     * Bloomberg answered in another group without a value and without an error.
     */
    @Test
    @Unrecorded("One handle of a field refused in its override group, the other answered without a value in its own")
    public void anErrorOfOneHandleIsNotTheReasonOfAnotherHandleOfTheSameField() {
        Parsers.Reference parser = new Parsers.Reference(List.of(EPS_1FY, EPS_2FY));
        parser.add(epsRefused("one year ahead refused"), List.of(EPS_1FY));
        parser.add(Invented.seq("ReferenceDataResponse").with(Invented.arr("securityData").add(
                Invented.securityData(IBM).with(Invented.arr("fieldExceptions"))
                        .with(Invented.seq("fieldData")))).build(), List.of(EPS_2FY));

        FieldData data = parser.result().value().get(IBM);

        assertEquals(EPS_1FY, ((FieldError) assertThrows(MissingValueException.class,
                () -> data.require(EPS_1FY)).reason()).field());
        assertNull(assertThrows(MissingValueException.class, () -> data.require(EPS_2FY)).reason());
    }

    record PriceTwice(double pxLast, @Field.Name("PX_LAST") double lastPrice) {}

    /**
     * Two components reading one field miss one value, which is reported once.
     */
    @Test
    public void aFieldReadByTwoComponentsIsReportedOnceWhenItHasNoValue() {
        try (FakeBloombergSession session = new FakeBloombergSession().reference(IBM, PX_LAST, null)) {
            Result<Map<String, PriceTwice>> result = session.get(List.of(IBM), PriceTwice.class);

            assertEquals(Map.of(), result.value());
            assertEquals(1, result.errors().size(), result.errors().toString());
            assertEquals("MISSING_VALUE", result.errors().get(0).category());
            MissingValueException e = assertThrows(MissingValueException.class,
                    () -> session.get(IBM, PriceTwice.class));
            assertEquals("No value for PX_LAST on " + IBM, e.getMessage());
        }
    }
}
