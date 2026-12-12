package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.BloombergDataException;
import com.assylias.jbloomberg.api.BloombergException;
import com.assylias.jbloomberg.api.Ccy;
import com.assylias.jbloomberg.api.Field;
import com.assylias.jbloomberg.api.FieldError;
import com.assylias.jbloomberg.api.Missing;
import com.assylias.jbloomberg.api.MissingValueException;
import com.assylias.jbloomberg.api.Overriding;
import com.assylias.jbloomberg.api.SecurityError;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * New: the typed layer 3.x had no equivalent of. It replaces the per-site casting that
 * {@code TypedObjectTest} was really about ({@code o.as(new TypeReference<List<List<String>>>(){})},
 * {@code (int)(double) m.get("Adjustment Factor Operator Type")}) with a mapping declared once, in a record.
 */
@Tag("unit")
public class RecordsTest {

    record Quote(double lastPrice, @Nullable Double bid, @Nullable Double ask) {}

    record Reference(String name, Ccy crncy, LocalDate optExpireDt) {}

    record Renamed(@Field.Name("CRNCY_ADJ_PX_LAST") double price) {}

    record Dividend(LocalDate declaredDate, LocalDate exDate, LocalDate recordDate, LocalDate payableDate,
                    double dividendAmount, String dividendFrequency, String dividendType) {}

    record IndexMember(@Field.Name("Index Member") String indexMember, @Field.Name("Percent Weight") double percentWeight) {}

    record WithBulk(String name, List<IndexMember> indxMweightHist) {}

    record Sized(double lastPrice, int bidSize) {}

    record WithSingleOverride(@Overriding("BEST_FPERIOD_OVERRIDE=1FY") double bestEps) {}

    record WithRepeatableOverrides(
            @Overriding("BEST_FPERIOD_OVERRIDE=1FY")
            @Overriding("BEST_CONSENSUS_STAT_OVERRIDE=MEAN")
            double bestEps) {}

    record TwoForecasts(
            @Field.Name("BEST_EPS") @Overriding("BEST_FPERIOD_OVERRIDE=1FY") double eps1Fy,
            @Field.Name("BEST_EPS") @Overriding("BEST_FPERIOD_OVERRIDE=2FY") double eps2Fy) {}

    record WithScale(@Field.Scale(1e6) double eqyShOut) {}

    record OverrideWithEquals(@Overriding("best fperiod override=a=b") double bestEps) {}

    record OverrideWithoutEquals(@Overriding("BEST_FPERIOD_OVERRIDE") double bestEps) {}

    record OverrideWithoutKey(@Overriding(" =1FY") double bestEps) {}

    record NonNumericScale(@Field.Scale(2) String name) {}

    private static FieldDataImpl row(Map<Field<?>, Object> values) {
        return new FieldDataImpl("IBM US Equity", new LinkedHashMap<>(values), Map.of(), null);
    }

    // ---- what a record asks for -----------------------------------------------------------------------------------

    @Test
    public void componentNamesBecomeBloombergNames() {
        assertEquals(List.of(Field.of("LAST_PRICE", Double.class), Field.of("BID", Double.class), Field.of("ASK", Double.class)),
                Records.fieldsOf(Quote.class));
    }

    @Test
    public void thePrimitiveComponentsAreTheRequiredFields() {
        assertEquals(List.of(Field.of("LAST_PRICE", Double.class)),
                Records.missingFields(Quote.class, row(Map.of()), Missing.FAIL));
        assertEquals(List.of(Field.of("LAST_PRICE", Double.class), Field.of("BID_SIZE", Integer.class)),
                Records.missingFields(Sized.class, row(Map.of()), Missing.FAIL));
        assertTrue(Records.missingFields(Reference.class, row(Map.of()), Missing.FAIL).isEmpty());
    }

    /**
     * A subscription builds a snapshot from messages that may lack any field, so it takes no record that cannot read
     * null; the refusal names the record and the component, and says what to declare instead.
     */
    @Test
    public void aSubscriptionRefusesARecordWithAPrimitiveComponent() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Records.requireNullableComponents(Sized.class));
        assertEquals("The component lastPrice of " + Sized.class.getName() + " is a double, which cannot be null: a"
                + " subscription gives a snapshot from a security's first message, whose fields may not include this"
                + " one, and reads null for a field it lacks. Declare it boxed or @Nullable, e.g. @Nullable Double"
                + " lastPrice", e.getMessage());
        Records.requireNullableComponents(Reference.class);
    }

    @Test
    public void camelCaseIsSplitOnEveryWord() {
        assertEquals("PX_LAST", Records.bloombergName("pxLast"));
        assertEquals("CRNCY_ADJ_PX_LAST", Records.bloombergName("crncyAdjPxLast"));
        assertEquals("DELTA_MID_RT", Records.bloombergName("deltaMidRt"));
        assertEquals("NAME", Records.bloombergName("name"));
        assertEquals("EQY_SH_OUT", Records.bloombergName("eqyShOut"));
    }

    @Test
    public void digitsStartAWordButDoNotEndOne() {
        assertEquals("PX_1_DAY", Records.bloombergName("px1Day"));
        assertEquals("RSI_14D", Records.bloombergName("rsi14d"));
        assertEquals("VOLATILITY_30D", Records.bloombergName("volatility30d"));
    }

    @Test
    public void anAnnotationOverridesTheDerivedName() {
        assertEquals(List.of(Field.of("CRNCY_ADJ_PX_LAST", Double.class)), Records.fieldsOf(Renamed.class));
    }

    @Test
    public void aListComponentIsABulkField() {
        List<Field<?>> fields = Records.fieldsOf(WithBulk.class);
        assertEquals(IndexMember.class, fields.get(1).rowType());
        assertTrue(fields.get(1).isBulk());
        assertEquals("INDX_MWEIGHT_HIST", fields.get(1).name());
    }

    @Test
    public void anOverrideAnnotationAddsAnOverrideToTheComponentField() {
        assertEquals(List.of(Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "1FY")),
                Records.fieldsOf(WithSingleOverride.class));
    }

    /**
     * The annotation's string splits at the first {@code =}: the key is normalised as a field name is, the value is
     * everything after, as written.
     */
    @Test
    public void anOverridingAnnotationSplitsAtTheFirstEquals() {
        assertEquals(List.of(Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "a=b")),
                Records.fieldsOf(OverrideWithEquals.class));
    }

    @Test
    public void anOverridingAnnotationThatIsNotKeyEqualsValueIsRefusedNamingTheComponent() {
        for (Class<? extends Record> type : List.of(OverrideWithoutEquals.class, OverrideWithoutKey.class)) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(type));
            assertTrue(e.getMessage().contains("bestEps") && e.getMessage().contains(type.getSimpleName()),
                    e.getMessage());
        }
    }

    @Test
    public void repeatableOverrideAnnotationsAccumulateInOrder() {
        Field<Double> expected = Field.of("BEST_EPS", Double.class)
                .override("BEST_FPERIOD_OVERRIDE", "1FY")
                .override("BEST_CONSENSUS_STAT_OVERRIDE", "MEAN");
        assertEquals(List.of(expected), Records.fieldsOf(WithRepeatableOverrides.class));
        assertEquals(new WithRepeatableOverrides(4.25),
                Records.of(WithRepeatableOverrides.class, row(Map.of(expected, 4.25)), Missing.FAIL));
    }

    @Test
    public void twoComponentsCanMapToTheSameBloombergFieldWithDifferentOverrides() {
        Field<Double> fy1 = Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "1FY");
        Field<Double> fy2 = Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "2FY");

        assertEquals(List.of(fy1, fy2), Records.fieldsOf(TwoForecasts.class));
        TwoForecasts forecasts = Records.of(TwoForecasts.class, row(Map.of(fy1, 5.1, fy2, 5.8)), Missing.FAIL);
        assertEquals(new TwoForecasts(5.1, 5.8), forecasts);
    }

    @Test
    public void aScaleAnnotationMultipliesNumericComponentField() {
        Field<Double> expected = Field.of("EQY_SH_OUT", Double.class).scaled(1e6);
        assertEquals(List.of(expected), Records.fieldsOf(WithScale.class));
        assertEquals(new WithScale(1.5e6), Records.build(WithScale.class, Map.of("EQY_SH_OUT", 1.5), Values.REFERENCE));
    }

    @Test
    public void aScaleAnnotationOnANonNumericComponentFails() {
        assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(NonNumericScale.class));
    }

    @Test
    public void onlyRecordsMap() {
        assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(Record.class));
    }

    @Test
    public void aBulkComponentMustSayWhatItsRowsAre() {
        assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(RawList.class));
    }

    @SuppressWarnings("rawtypes")
    record RawList(List rows) {}

    record Box<T>(T pxLast) {}

    record BoxedRows<T>(List<T> dvdHist) {}

    record TypedMapRows(List<Map<String, Double>> dvdHist) {}

    record WildcardMapRows(List<Map<String, ?>> dvdHist) {}

    /**
     * A type variable erases to its bound, which says nothing of what the component holds: the record is refused when
     * it is first mapped, naming the component, rather than hand the caller a value of another type.
     */
    @Test
    public void aComponentWhoseTypeIsATypeVariableIsRefused() {
        for (Class<? extends Record> type : List.of(Box.class, BoxedRows.class)) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(type),
                    type.getSimpleName());
            assertTrue(e.getMessage().contains(type.getSimpleName()), e.getMessage());
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Records.ByElement.of(Box.class));
        assertTrue(e.getMessage().contains("pxLast"), e.getMessage());
    }

    /**
     * Rows read as maps hold Bloomberg's values as they are, numbers, strings and dates together: a map that promises
     * one type of value is refused rather than throw a {@code ClassCastException} where a value is read.
     */
    @Test
    public void rowsReadAsMapsMustBeMapsOfObjects() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Records.fieldsOf(TypedMapRows.class));
        assertTrue(e.getMessage().contains("dvdHist"), e.getMessage());
        assertEquals(Map.class, Records.fieldsOf(WildcardMapRows.class).get(0).rowType());
    }

    // ---- building an instance -------------------------------------------------------------------------------------

    @Test
    public void aCompleteRowBecomesARecord() {
        List<Field<?>> fields = Records.fieldsOf(Quote.class);
        Quote quote = Records.of(Quote.class,
                row(Map.of(fields.get(0), 123.5, fields.get(1), 123.0, fields.get(2), 124.0)), Missing.FAIL);

        assertEquals(new Quote(123.5, 123.0, 124.0), quote);
    }

    @Test
    public void nullableComponentsMayBeMissing() {
        List<Field<?>> fields = Records.fieldsOf(Quote.class);
        Quote quote = Records.of(Quote.class, row(Map.of(fields.get(0), 123.5)), Missing.FAIL);

        assertEquals(new Quote(123.5, null, null), quote);
    }

    /**
     * The mapping builds nothing and names the field; whether that costs the security its place in an answer or
     * throws is the caller's to decide.
     */
    @Test
    public void aMissingRequiredValueBuildsNothing() {
        FieldDataImpl row = row(Map.of());

        assertNull(Records.of(Quote.class, row, Missing.FAIL));
        assertEquals(List.of(Field.of("LAST_PRICE", Double.class)), Records.missingFields(Quote.class, row, Missing.FAIL));
    }

    @Test
    public void aMissingRequiredValueIsReportedForItsOwnSecurityAndField() {
        List<FieldError> errors = Records.missingValues(Quote.class, row(Map.of()), Missing.FAIL,
                Records.SECURITY_LEFT_OUT, null);

        assertEquals(1, errors.size());
        FieldError error = errors.get(0);
        assertEquals("MISSING_VALUE", error.category());
        assertEquals("IBM US Equity", error.security());
        assertEquals("LAST_PRICE", error.field().name());
        assertTrue(error.message().endsWith("the security was left out"), error.message());
        assertEquals(List.of(), error.dates());
    }

    /**
     * A record of a history is one date: the error names it, and so does the exception.
     */
    @Test
    public void aMissingValueOfAHistoryNamesItsDate() {
        LocalDate date = LocalDate.of(2026, 3, 2);

        assertEquals(List.of(date), Records.missingValues(Quote.class, row(Map.of()), Missing.FAIL,
                Records.DATES_LEFT_OUT, date).get(0).dates());
        MissingValueException e = assertInstanceOf(MissingValueException.class,
                Records.failure(Quote.class, row(Map.of()), Missing.FAIL, date));
        assertEquals(date, e.date());
        assertTrue(e.getMessage().contains(date.toString()), e.getMessage());
    }

    /**
     * A field that does not apply to the security is a missing value: the exception carries Bloomberg's reason, the
     * policy fills it, and a collection call reports Bloomberg's error alone, not a second error for the same cause.
     */
    @Test
    public void aFieldThatDoesNotApplyIsAMissingValue() {
        FieldError reason = new FieldError("IBM US Equity", Field.of("LAST_PRICE", Double.class), "BAD_FLD",
                "NOT_APPLICABLE_TO_REF_DATA", 1, "Field not applicable to security");
        FieldDataImpl row = new FieldDataImpl("IBM US Equity", new LinkedHashMap<>(), Map.of(Field.of("LAST_PRICE", Double.class), reason), null);

        MissingValueException e = assertInstanceOf(MissingValueException.class,
                Records.failure(Quote.class, row, Missing.FAIL, null));
        assertEquals("IBM US Equity", e.security());
        assertEquals("LAST_PRICE", e.field().name());
        assertEquals(reason, e.reason());
        assertEquals(Double.NaN, Records.of(Quote.class, row, Missing.NAN).lastPrice());
        assertEquals(List.of(), Records.missingValues(Quote.class, row, Missing.FAIL, Records.SECURITY_LEFT_OUT, null));
    }

    /**
     * A field Bloomberg does not know, a typo, and a value the library cannot read are errors of their own, never
     * missing values: the policy does not fill them, the single-security call throws them as themselves, and a
     * collection call adds nothing to the error already reported.
     */
    @Test
    public void anUnknownFieldOrAnUnreadableValueIsNeverAMissingValue() {
        Field<Double> lastPrice = Field.of("LAST_PRICE", Double.class);
        for (FieldError reason : List.of(
                new FieldError("IBM US Equity", lastPrice, "BAD_FLD", "INVALID_FIELD", 1, "Unknown/Invalid field"),
                new FieldError("IBM US Equity", lastPrice, "BAD_RESPONSE", null, 0, "Cannot read LAST_PRICE"))) {
            FieldDataImpl row = new FieldDataImpl("IBM US Equity", new LinkedHashMap<>(), Map.of(Field.of("LAST_PRICE", Double.class), reason), null);

            assertNull(Records.of(Quote.class, row, Missing.NAN), reason.category());
            BloombergDataException e = Records.failure(Quote.class, row, Missing.NAN, null);
            assertFalse(e instanceof MissingValueException, e.toString());
            assertEquals(List.of(reason), e.errors());
            assertEquals(List.of(), Records.missingValues(Quote.class, row, Missing.FAIL, Records.SECURITY_LEFT_OUT, null));
        }
    }

    /**
     * The exception names every field missing, and the first one missing, not the record's first, is its field.
     */
    @Test
    public void theExceptionNamesEveryMissingField() {
        record ThreeSizes(double lastPrice, int bidSize, int askSize) {}
        Map<Field<?>, Object> values = new LinkedHashMap<>();
        values.put(Field.of("LAST_PRICE", Double.class), 10.0);

        MissingValueException e = assertInstanceOf(MissingValueException.class,
                Records.failure(ThreeSizes.class, row(values), Missing.FAIL, null));

        assertEquals("BID_SIZE", e.field().name());
        assertTrue(e.getMessage().contains("BID_SIZE") && e.getMessage().contains("ASK_SIZE"), e.getMessage());
    }

    record Guarded(double lastPrice) {
        Guarded {
            if (lastPrice < 0) throw new IllegalArgumentException("negative " + lastPrice);
        }
    }

    /**
     * A constructor that refuses the values is reported as an error on the security, naming the record and saying
     * why, so that a call can leave that security out and keep the others.
     */
    @Test
    public void aConstructorThatRefusesTheValuesIsAnErrorOnTheSecurity() {
        FieldDataImpl row = row(Map.of(Field.of("LAST_PRICE", Double.class), -1.0));

        Records.Rejected e = assertThrows(Records.Rejected.class, () -> Records.of(Guarded.class, row, Missing.FAIL));

        SecurityError error = e.error("IBM US Equity", null);
        assertEquals("BAD_RESPONSE", error.category());
        assertTrue(error.message().contains("Guarded") && error.message().contains("negative -1.0"), error.message());
        assertInstanceOf(IllegalArgumentException.class, e.thrown("IBM US Equity", null).getCause().getCause());
    }

    @Test
    public void missingNanFillsAFloatingPointComponent() {
        Quote quote = Records.of(Quote.class, row(Map.of()), Missing.NAN);
        assertEquals(Double.NaN, quote.lastPrice());
    }

    /**
     * Zero is a plausible size, not a marker: an integral component still fails under {@code NAN}, and it alone is
     * what stopped the record from being built.
     */
    @Test
    public void missingNanStillFailsAnIntegralComponent() {
        FieldDataImpl row = row(Map.of(Field.of("LAST_PRICE", Double.class), 1.5));

        assertNull(Records.of(Sized.class, row, Missing.NAN));
        assertEquals(List.of(Field.of("BID_SIZE", Integer.class)), Records.missingFields(Sized.class, row, Missing.NAN));
    }

    @Test
    public void valuesAreConvertedToTheComponentsType() {
        List<Field<?>> fields = Records.fieldsOf(Reference.class);
        Reference reference = Records.of(Reference.class,
                row(Map.of(fields.get(0), "IBM Inc", fields.get(1), Ccy.of("USD"),
                        fields.get(2), LocalDate.of(2025, 12, 19))), Missing.FAIL);

        assertEquals(new Reference("IBM Inc", Ccy.of("USD"), LocalDate.of(2025, 12, 19)), reference);
    }

    // ---- bulk rows ------------------------------------------------------------------------------------------------

    @Test
    public void bulkRowKeysAreNormalised() {
        IndexMember member = Records.build(IndexMember.class,
                Map.of("Index Member", "IBM UN", "Percent Weight", 3.5), Values.REFERENCE);

        assertEquals(new IndexMember("IBM UN", 3.5), member);
    }

    @Test
    public void aBulkRowConvertsItsValues() {
        Dividend dividend = Records.build(Dividend.class, Map.of(
                "Declared Date", LocalDate.of(2021, 1, 1),
                "Ex-Date", LocalDate.of(2021, 2, 1),
                "Dividend Amount", 1.5,
                "Dividend Frequency", "Quarter",
                "Dividend Type", "Regular Cash"), Values.REFERENCE);

        assertEquals(1.5, dividend.dividendAmount());
        assertEquals("Quarter", dividend.dividendFrequency());
        assertEquals(LocalDate.of(2021, 1, 1), dividend.declaredDate());
    }

    record Refusing(@Field.Name("Index Member") String indexMember) {
        Refusing {
            if (indexMember.isEmpty()) throw new IllegalStateException("no member");
        }
    }

    private static List<?> rows(Class<?> rowType, List<Values.Dropped> dropped, Map<?, ?>... rows) {
        return (List<?>) Values.REFERENCE.convert(List.of(rows), List.class, 1d, rowType, dropped::add);
    }

    /**
     * A row missing a primitive value is left out, whatever the policy, and reported: a 0 or a false made up for it
     * could not be told from a real one.
     */
    @Test
    public void aBulkRowMissingAPrimitiveValueIsLeftOutAndReported() {
        List<Values.Dropped> dropped = new ArrayList<>();
        Map<String, Object> incomplete = new LinkedHashMap<>();
        incomplete.put("Index Member", "VOD LN");
        incomplete.put("Percent Weight", null);

        List<?> kept = rows(IndexMember.class, dropped, Map.of("Index Member", "IBM UN", "Percent Weight", 3.5), incomplete);

        assertEquals(List.of(new IndexMember("IBM UN", 3.5)), kept);
        assertEquals(1, dropped.size());
        assertEquals("MISSING_VALUE", dropped.get(0).category());
        assertTrue(dropped.get(0).message().contains("row 2") && dropped.get(0).message().contains("Percent Weight"),
                dropped.get(0).message());
    }

    /**
     * A cell that cannot be read costs its row and no other, and the report names the row and the column.
     */
    @Test
    public void anUnreadableBulkCellLeavesOutItsRowOnly() {
        List<Values.Dropped> dropped = new ArrayList<>();

        List<?> kept = rows(IndexMember.class, dropped, Map.of("Index Member", "IBM UN", "Percent Weight", "high"),
                Map.of("Index Member", "VOD LN", "Percent Weight", 2.5));

        assertEquals(List.of(new IndexMember("VOD LN", 2.5)), kept);
        assertEquals("BAD_RESPONSE", dropped.get(0).category());
        assertTrue(dropped.get(0).message().contains("row 1") && dropped.get(0).message().contains("Percent Weight"),
                dropped.get(0).message());
    }

    /**
     * A row its record's constructor refuses is reported like an unreadable one, whatever the exception.
     */
    @Test
    public void aBulkRowTheConstructorRefusesIsLeftOutAndReported() {
        List<Values.Dropped> dropped = new ArrayList<>();

        List<?> kept = rows(Refusing.class, dropped, Map.of("Index Member", ""), Map.of("Index Member", "IBM UN"));

        assertEquals(List.of(new Refusing("IBM UN")), kept);
        assertEquals("BAD_RESPONSE", dropped.get(0).category());
        assertTrue(dropped.get(0).message().contains("no member"), dropped.get(0).message());
    }

    record Misspelt(@Field.Name("Index Membr") @Nullable String indexMember) {}

    /**
     * A component that matches no column of any row (a misspelt name, a column Bloomberg renamed) fails the field,
     * naming the component, rather than read null in every row.
     */
    @Test
    public void aComponentMatchingNoColumnFailsTheField() {
        BloombergException e = assertThrows(BloombergException.class,
                () -> rows(Misspelt.class, new ArrayList<>(), Map.of("Index Member", "IBM UN")));

        assertTrue(e.getMessage().contains("indexMember") && e.getMessage().contains("Misspelt"), e.getMessage());
    }

    record Payment(LocalDate exDate, @Nullable BigDecimal divAmount) {}

    record DecimalQuote(@Nullable BigDecimal pxLast, @Field.Scale(1e6) @Nullable BigDecimal eqyShOut) {}

    @Test
    public void aBigDecimalComponentAsksForABigDecimal() {
        assertEquals(List.of(Field.of("PX_LAST", BigDecimal.class), Field.of("EQY_SH_OUT", BigDecimal.class).scaled(1e6)),
                Records.fieldsOf(DecimalQuote.class));
        assertEquals(List.of(Field.of("EX_DATE", LocalDate.class), Field.of("DIV_AMOUNT", BigDecimal.class)),
                Records.fieldsOf(Payment.class));
    }

    /**
     * Bloomberg sends an amount as a double and a count as a 64-bit integer: the cell reads the decimal the double
     * prints as, and every digit of the integer.
     */
    @Test
    public void aBigDecimalBulkCellReadsTheDecimalItsValuePrints() {
        LocalDate date = LocalDate.of(2026, 5, 8);
        Map<String, Object> missing = new LinkedHashMap<>();
        missing.put("Ex-Date", date);
        missing.put("Div Amount", null);

        List<?> kept = rows(Payment.class, new ArrayList<>(), Map.of("Ex-Date", date, "Div Amount", 0.52),
                Map.of("Ex-Date", date, "Div Amount", 9_007_199_254_740_993L), missing);

        assertEquals(List.of(new Payment(date, new BigDecimal("0.52")),
                new Payment(date, new BigDecimal("9007199254740993")), new Payment(date, null)), kept);
    }

    /**
     * A {@code BigDecimal} has no {@code NaN}: a missing one reads null whatever the policy, as a boxed integer does,
     * and costs the record nothing.
     */
    @Test
    public void aMissingBigDecimalComponentReadsNullWhateverThePolicy() {
        for (Missing missing : Missing.values()) {
            assertEquals(new DecimalQuote(null, null), Records.of(DecimalQuote.class, row(Map.of()), missing));
            assertTrue(Records.missingFields(DecimalQuote.class, row(Map.of()), missing).isEmpty());
        }
    }

    @Test
    public void bulkRowsCannotBeModified() {
        List<?> kept = rows(IndexMember.class, new ArrayList<>(), Map.of("Index Member", "IBM UN", "Percent Weight", 3.5));

        assertThrows(UnsupportedOperationException.class, () -> kept.remove(0));
    }

    record EveryPrimitive(float pxLast, long pxVolume, int bidSize, short shortCount, byte byteCount, char flag,
                          boolean active) {}

    @Test
    public void everyPrimitiveComponentAsksForItsBoxedType() {
        assertEquals(List.of(Float.class, Long.class, Integer.class, Short.class, Byte.class, Character.class, Boolean.class),
                Records.fieldsOf(EveryPrimitive.class).stream().map(Field::type).toList());
    }

    /**
     * Bloomberg's values as they arrive: a 32-bit float, counts sent as decimals, a character for a flag.
     */
    @Test
    public void everyPrimitiveComponentIsConverted() {
        EveryPrimitive row = Records.build(EveryPrimitive.class, Map.of("PX_LAST", 1.23f, "PX_VOLUME", 12_345.0,
                "BID_SIZE", 300L, "SHORT_COUNT", 7, "BYTE_COUNT", 8.0, "FLAG", "x", "ACTIVE", 'Y'), Values.REFERENCE);

        assertEquals(new EveryPrimitive(1.23f, 12_345L, 300, (short) 7, (byte) 8, 'x', true), row);
    }


    @Test
    public void aValueAPrimitiveComponentCannotHoldFails() {
        assertThrows(BloombergException.class, () -> Records.build(EveryPrimitive.class, Map.of("BYTE_COUNT", 300), Values.REFERENCE));
        assertThrows(BloombergException.class, () -> Records.build(EveryPrimitive.class, Map.of("PX_VOLUME", 1.5), Values.REFERENCE));
        assertThrows(BloombergException.class, () -> Records.build(EveryPrimitive.class, Map.of("ACTIVE", "N/A"), Values.REFERENCE));
    }

    public void mappingsAreCached() {
        assertEquals(Records.fieldsOf(Quote.class), Records.fieldsOf(Quote.class));
    }

    // ---- naming ---------------------------------------------------------------------------------------------------

    /**
     * The rule the public Javadoc states: a name with an underscore is only upper-cased; otherwise a word starts at a
     * capital after a lower-case letter, at a capital followed by a lower-case letter after a capital or a digit, and
     * at a digit after a letter.
     */
    @Test
    public void acronymsAndDigitSuffixesKeepBloombergsSpelling() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("pxLast", "PX_LAST");
        expected.put("bestEPS", "BEST_EPS");
        expected.put("idISIN", "ID_ISIN");
        expected.put("pxLastEOD", "PX_LAST_EOD");
        expected.put("chgPct1D", "CHG_PCT_1D");
        expected.put("PX_LAST", "PX_LAST");
        expected.put("px_last", "PX_LAST");
        expected.put("volatility30d", "VOLATILITY_30D");
        expected.put("px1Day", "PX_1_DAY");
        expected.put("EPSGrowth", "EPS_GROWTH");
        expected.put("rsi14d", "RSI_14D");
        expected.put("aBC", "A_BC");
        Map<String, String> actual = new LinkedHashMap<>();
        expected.keySet().forEach(name -> actual.put(name, Records.bloombergName(name)));

        assertEquals(expected, actual);
    }

    // ---- what a record may declare --------------------------------------------------------------------------------

    public record Row(int count, double amount) {}

    public record AsCollection(Collection<Row> rows) {}

    public record AsIterable(Iterable<Row> rows) {}

    public record AsLinkedList(LinkedList<Row> rows) {}

    public record AsSet(Set<Row> rows) {}

    public record AsOptional(Optional<Double> pxLast) {}

    // An array component is a shape the binding refuses, which is what this record is for
    @SuppressWarnings("ArrayRecordComponent")
    public record AsArray(double[] pxLast) {}

    public record AsNested(Quote pxLast) {}

    public record AsCurrency(Currency crncy) {}

    public record AsNumber(Number pxLast) {}

    /**
     * A component of a type no value converts to is refused when the record is first mapped, naming the component,
     * rather than fail later, differently, for every security.
     */
    @Test
    public void aComponentTypeNoValueConvertsToIsRefusedNamingTheComponent() {
        Map<Class<? extends Record>, String> refused = new LinkedHashMap<>();
        refused.put(AsCollection.class, "rows");
        refused.put(AsIterable.class, "rows");
        refused.put(AsLinkedList.class, "rows");
        refused.put(AsSet.class, "rows");
        refused.put(AsOptional.class, "pxLast");
        refused.put(AsArray.class, "pxLast");
        refused.put(AsNested.class, "pxLast");
        refused.put(AsCurrency.class, "crncy");
        refused.put(AsNumber.class, "pxLast");
        refused.forEach((type, component) -> {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(type),
                    type.getSimpleName());
            assertTrue(e.getMessage().contains(component) && e.getMessage().contains(type.getSimpleName()), e.getMessage());
        });
    }

    public record EveryAcceptedType(String name, Ccy crncy, LocalDate date, java.time.LocalTime time,
                                    java.time.LocalDateTime dateTime, java.time.OffsetDateTime offsetDateTime,
                                    java.time.OffsetTime offsetTime, java.time.Instant instant,
                                    java.time.temporal.Temporal temporal, Object anything, Missing anEnum,
                                    @Nullable Double boxed, List<Row> rows, List<String> strings,
                                    List<Map<String, Object>> maps) {}

    @Test
    public void everyTypeAValueConvertsToIsAccepted() {
        assertEquals(15, Records.fieldsOf(EveryAcceptedType.class).size());
        assertEquals(Map.class, Records.fieldsOf(EveryAcceptedType.class).get(14).rowType());
    }

    public record BlankName(@Field.Name("") double x) {}

    public record PunctuationName(@Field.Name("--") double x) {}

    public record ZeroScale(@Field.Scale(0) double x) {}

    public record NanScale(@Field.Scale(Double.NaN) double x) {}

    public record ScaledList(@Field.Scale(2) List<Row> rows) {}

    public record TwiceTheSameKey(@Overriding("BEST_FPERIOD_OVERRIDE=1FY") @Overriding("best fperiod override=2FY") double bestEps) {}

    public record OverriddenRow(@Overriding("BEST_FPERIOD_OVERRIDE=1FY") double amount) {}

    public record WithOverriddenRows(List<OverriddenRow> rows) {}

    public record NoComponent() {}

    public record Generic<T>(List<T> rows) {}

    /**
     * An annotation value that makes no sense is refused when the record is first mapped, naming the record and the
     * component.
     */
    @Test
    public void aNonsensicalAnnotationIsRefusedNamingTheRecordAndTheComponent() {
        Map<Class<? extends Record>, String> refused = new LinkedHashMap<>();
        refused.put(BlankName.class, "x");
        refused.put(PunctuationName.class, "x");
        refused.put(ZeroScale.class, "x");
        refused.put(NanScale.class, "x");
        refused.put(ScaledList.class, "rows");
        refused.put(TwiceTheSameKey.class, "bestEps");
        refused.put(WithOverriddenRows.class, "amount");
        refused.put(NoComponent.class, "");
        refused.put(Generic.class, "rows");
        refused.forEach((type, component) -> {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Records.fieldsOf(type),
                    type.getSimpleName());
            assertTrue(e.getMessage().contains(component) && e.getMessage().contains(type.getSimpleName()), e.getMessage());
        });
    }

    /**
     * The access hint names the library's module, which is what a user can open a package to, not one of its
     * packages.
     */
    @Test
    public void theAccessHintNamesTheModuleNotAPackage() {
        String hint = Records.notAccessible(Quote.class);

        assertTrue(hint.contains("com.assylias.jbloomberg") && hint.contains("ALL-UNNAMED"), hint);
        assertFalse(hint.contains("to " + Records.class.getPackageName()), hint);
    }

    /**
     * Mapping a record does not keep its class loader alive: an application server that unloads an application gets
     * its classes back.
     */
    @Test
    public void mappingARecordDoesNotPinItsClassLoader() throws Exception {
        String name = Row.class.getName();
        byte[] bytes;
        try (InputStream in = Row.class.getResourceAsStream(name.substring(name.lastIndexOf('.') + 1) + ".class")) {
            bytes = in.readAllBytes();
        }
        WeakReference<ClassLoader> loader = mapInItsOwnLoader(name, bytes);
        for (int i = 0; i < 50 && loader.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(loader.get(), "the class loader of a mapped record is still reachable");
    }

    private static WeakReference<ClassLoader> mapInItsOwnLoader(String name, byte[] bytes) throws Exception {
        ClassLoader own = new ClassLoader(RecordsTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
                if (!className.equals(name)) return super.loadClass(className, resolve);
                Class<?> loaded = findLoadedClass(className);
                return loaded != null ? loaded : defineClass(className, bytes, 0, bytes.length);
            }
        };
        Class<? extends Record> row = own.loadClass(name).asSubclass(Record.class);
        assertEquals(2, Records.fieldsOf(row).size());
        return new WeakReference<>(own);
    }
}
