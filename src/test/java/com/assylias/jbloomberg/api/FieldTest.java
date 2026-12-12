package com.assylias.jbloomberg.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Replaces {@code RealtimeFieldTest}, {@code IntradayBarFieldTest} and {@code IntradayTickFieldTest}.
 * <p>
 * Those three tested enums of field names — {@code RealtimeField.contains("BID")},
 * {@code IntradayBarField.of("close")} — which existed because a field was a string and the library had to guard
 * against typos. A field is now a value with a type, so what is worth testing is different: how a name is normalised,
 * what a scale and an override produce, and when a field can be scaled at all.
 */
@Tag("unit")
public class FieldTest {

    record Dividend(LocalDate declaredDate, LocalDate exDate, LocalDate recordDate, LocalDate payableDate,
                    double dividendAmount, String dividendFrequency, String dividendType) {}

    @Test
    public void namesAreNormalised() {
        assertEquals("PX_LAST", Field.of("px last", Double.class).name());
        assertEquals("PX_LAST", Field.of("PX_LAST", Double.class).name());
        assertEquals("PX_LAST", Field.of(" Px_Last ", Double.class).name());
        assertEquals("PX_LAST", Field.normalise("px last"));
    }

    /**
     * Bloomberg spells the columns of a bulk field differently from its field names — {@code "Index Member"},
     * {@code "Ex-Date"} — and they have to line up for a record to map onto them.
     */
    @Test
    public void anythingThatIsNotALetterOrDigitBecomesAnUnderscore() {
        assertEquals("INDEX_MEMBER", Field.normalise("Index Member"));
        assertEquals("EX_DATE", Field.normalise("Ex-Date"));
        assertEquals("CHG_1D", Field.normalise("% Chg 1D"));
        assertEquals("A_B", Field.normalise("  a   b  "));
    }

    @Test
    public void aFieldIsItsNameTypeOverridesAndScale() {
        assertEquals(Field.of("PX_LAST", Double.class), Field.of("px_last", Double.class));
        assertNotEquals(Field.of("PX_LAST", Double.class), Field.of("PX_OPEN", Double.class));
        assertNotEquals(Field.of("PX_LAST", Double.class), Field.of("PX_LAST", String.class));
        assertNotEquals(Field.of("PX_LAST", Double.class), Field.of("PX_LAST", Double.class).scaled(2));
        assertNotEquals(Field.of("PX_LAST", Double.class), Field.of("PX_LAST", Double.class).override("A", "B"));
    }

    @Test
    public void overridesAccumulateAndDoNotMutate() {
        Field<Double> eps = Field.of("BEST_EPS", Double.class);
        Field<Double> forecast = eps.override("BEST_FPERIOD_OVERRIDE", "1FY").override("BEST_CONSENSUS_STAT_OVERRIDE", "MEAN");

        assertEquals(Map.of(), eps.overrides());
        assertEquals(Map.of("BEST_FPERIOD_OVERRIDE", "1FY", "BEST_CONSENSUS_STAT_OVERRIDE", "MEAN"), forecast.overrides());
        assertEquals("BEST_EPS", forecast.name());
    }

    @Test
    public void overridesAreUnmodifiable() {
        Field<Double> field = Field.of("BEST_EPS", Double.class).override("A", "B");
        assertThrows(UnsupportedOperationException.class, () -> field.overrides().put("C", "D"));
    }

    @Test
    public void aScaleReplacesTheOneBefore() {
        assertEquals(1e6, Field.of("EQY_SH_OUT", Double.class).scaled(1e6).scale());
        assertEquals(2, Field.of("EQY_SH_OUT", Double.class).scaled(1e6).scaled(2).scale());
        assertThrows(IllegalArgumentException.class, () -> Field.of("EQY_SH_OUT", Double.class).scaled(Double.NaN));
    }

    @Test
    public void onlyNumericFieldsCanBeScaled() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Field.of("NAME", String.class).scaled(2));
        assertTrue(e.getMessage().contains("NAME"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Field.of("OPT_EXPIRE_DT", LocalDate.class).scaled(2));
    }

    /**
     * The canonical constructor refuses what the factories and {@link Field#scaled(double)} refuse, so that no field
     * can be built that a request would fail on later.
     */
    @Test
    public void aFieldThatCannotBeAskedForIsRefusedWhereItIsBuilt() {
        assertThrows(NullPointerException.class, () -> new Field<>(null, Double.class, null, Map.of(), 1d));
        for (String name : List.of("", " ", "-_-")) {
            assertThrows(IllegalArgumentException.class, () -> Field.of(name, Double.class), "'" + name + "'");
        }
        for (double scale : List.of(0d, -0d, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertThrows(IllegalArgumentException.class, () -> new Field<>("PX_LAST", Double.class, null, Map.of(), scale),
                    String.valueOf(scale));
            assertThrows(IllegalArgumentException.class, () -> Field.of("PX_LAST", Double.class).scaled(scale),
                    String.valueOf(scale));
        }
        assertThrows(IllegalArgumentException.class, () -> new Field<>("NAME", String.class, null, Map.of(), 2d));
        assertThrows(IllegalArgumentException.class, () -> new Field<>("PX_LAST", Double.class, Dividend.class, Map.of(), 1d));
        assertEquals(-1d, Field.of("PX_LAST", Double.class).scaled(-1).scale());
    }

    /**
     * A bulk field has to carry the type of its rows, or nothing downstream can map them.
     */
    @Test
    public void bulkFieldsKeepTheirRowType() {
        Field<List<Dividend>> dividends = Field.bulk("DVD_HIST", Dividend.class);
        assertEquals(List.class, dividends.type());
        assertEquals(Dividend.class, dividends.rowType());
        assertTrue(dividends.isBulk());

        Field<Double> pxLast = Field.of("PX_LAST", Double.class);
        assertNull(pxLast.rowType());
        assertFalse(pxLast.isBulk());
    }

    @Test
    public void toStringShowsWhatWasAskedFor() {
        assertEquals("PX_LAST (Double)", Field.of("PX_LAST", Double.class).toString());
        assertTrue(Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "1FY").toString().contains("1FY"));
        assertTrue(Field.of("EQY_SH_OUT", Double.class).scaled(1e6).toString().contains("1000000"));
    }


    // ---- overrides --------------------------------------------------------------------------------------------------

    /**
     * An override key is a field mnemonic, so it follows the rule of field names: two spellings of one key are one
     * override, which the request then sends once. The value is sent as written.
     */
    @Test
    public void overrideKeysAreNormalisedLikeFieldNames() {
        Field<Double> eps = Field.of("BEST_EPS", Double.class).override("best fperiod_override", "1fy");
        assertEquals(Map.of("BEST_FPERIOD_OVERRIDE", "1fy"), eps.overrides());
        assertEquals(eps, Field.of("BEST_EPS", Double.class).override("BEST_FPERIOD_OVERRIDE", "1fy"));
    }

    @Test
    public void anOverrideSetAgainInAnotherSpellingReplacesTheFirst() {
        Field<Double> eps = Field.of("BEST_EPS", Double.class)
                .override("BEST_FPERIOD_OVERRIDE", "1FY").override("best_fperiod_override", "2FY");
        assertEquals(Map.of("BEST_FPERIOD_OVERRIDE", "2FY"), eps.overrides());
    }

    @Test
    public void twoSpellingsOfOneKeyWithTwoValuesAreRefused() {
        Map<String, String> overrides = new LinkedHashMap<>();
        overrides.put("BEST_FPERIOD_OVERRIDE", "1FY");
        overrides.put("best_fperiod_override", "2FY");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Field<>("BEST_EPS", Double.class, null, overrides, 1d));
        assertTrue(e.getMessage().contains("BEST_FPERIOD_OVERRIDE") && e.getMessage().contains("1FY")
                && e.getMessage().contains("2FY"), e.getMessage());
    }

    @Test
    public void anOverrideNeedsAKeyAndAValue() {
        Field<Double> eps = Field.of("BEST_EPS", Double.class);
        assertThrows(IllegalArgumentException.class, () -> eps.override(" _ ", "1FY"));
        assertThrows(NullPointerException.class, () -> eps.override(null, "1FY"));
        assertThrows(NullPointerException.class, () -> eps.override("BEST_FPERIOD_OVERRIDE", null));
    }

    @Test
    public void aFieldKeepsItsOverridesInTheOrderTheyWereSet() {
        List<String> keys = List.of("K", "J", "I", "H", "G", "F", "E", "D", "C", "B", "A");
        Field<Double> field = Field.of("BEST_EPS", Double.class);
        for (String key : keys) field = field.override(key, "1");
        assertEquals(keys, List.copyOf(field.overrides().keySet()));
        assertEquals(keys, List.copyOf(new Field<>(field.name(), field.type(), null, field.overrides(), 1d)
                .overrides().keySet()), "a copy keeps the order too");
    }

    // ---- types ------------------------------------------------------------------------------------------------------

    /**
     * A primitive class is the boxed one: {@code boolean.class} reads Bloomberg's booleans as {@code Boolean.class}
     * does, and {@code double.class} can be scaled.
     */
    @Test
    public void aPrimitiveTypeIsItsBoxedType() {
        assertEquals(Boolean.class, Field.of("EQY_FUND_IND", boolean.class).type());
        assertEquals(Field.of("EQY_FUND_IND", Boolean.class), Field.of("EQY_FUND_IND", boolean.class));
        assertEquals(Character.class, Field.of("X", char.class).type());
        assertEquals(2d, Field.of("PX_LAST", double.class).scaled(2).scale());
    }

    @Test
    public void toStringTellsFieldsOfDifferentTypesApart() {
        assertNotEquals(Field.of("PX_LAST", Double.class).toString(), Field.of("PX_LAST", String.class).toString());
        assertTrue(Field.of("PX_LAST", Double.class).toString().contains("Double"));
        assertTrue(Fields.DVD_HIST.toString().contains("Dividend"), Fields.DVD_HIST.toString());
    }

    @Test
    public void overridesPrintInTheOrderTheyWereSet() {
        Field<Double> field = Field.of("BEST_EPS", Double.class).override("Z", "1").override("A", "2");
        assertTrue(field.toString().contains("{Z=1, A=2}"), field.toString());
    }

    // ---- bulk rows --------------------------------------------------------------------------------------------------

    @Test
    public void bulkRowsReadsATableAsMaps() {
        Field<List<Map<String, Object>>> dividends = Field.bulkRows("dvd hist");
        assertEquals("DVD_HIST", dividends.name());
        assertEquals(List.class, dividends.type());
        assertTrue(dividends.isBulk());
    }

    /**
     * {@code Field.Override} would shadow {@code java.lang.Override} in every file that imports {@code Field.*}.
     */
    @Test
    public void noTypeOfTheApiShadowsJavaLang() {
        for (Class<?> nested : Field.class.getDeclaredClasses()) {
            assertFalse(nested.getSimpleName().equals("Override"), nested.getName());
        }
    }

    @Test
    public void fieldInfoCarriesCatalogueMetadata() {
        Field.Info info = new Field.Info("PX_LAST", "PX_LAST", "Last Price", Double.class,
                List.of("Pricing"), false, List.of("PRICING_SOURCE"));
        assertEquals("PX_LAST", info.name());
        assertEquals("PX_LAST", info.mnemonic());
        assertEquals("Last Price", info.description());
        assertEquals(Double.class, info.type());
        assertEquals(List.of("Pricing"), info.categories());
        assertFalse(info.bulk());
        assertEquals(List.of("PRICING_SOURCE"), info.overrides());
    }
}
