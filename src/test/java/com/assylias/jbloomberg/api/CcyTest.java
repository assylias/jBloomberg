package com.assylias.jbloomberg.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
public class CcyTest {

    @Test
    public void aMinorUnitKeepsItsCode() {
        Ccy pence = Ccy.of("GBp");
        assertEquals("GBp", pence.code());
        assertTrue(pence.isMinorUnit());
        assertEquals("GBP", pence.majorCode());
        assertEquals(OptionalInt.of(100), pence.minorFactor());
        assertEquals("GBp", pence.toString());
    }

    @Test
    public void aMajorUnitIsItsOwnMajorCode() {
        Ccy pounds = Ccy.of("GBP");
        assertFalse(pounds.isMinorUnit());
        assertEquals("GBP", pounds.majorCode());
        assertEquals(OptionalInt.of(100), pounds.minorFactor());
        assertNotEquals(Ccy.of("GBp"), pounds);
        assertEquals(Ccy.of("GBP"), pounds);
        assertEquals(Ccy.of("GBP").hashCode(), pounds.hashCode());
    }

    /**
     * The factor follows ISO 4217: Kuwait's fils are a thousandth of a dinar, the yen has no minor unit.
     */
    @Test
    public void theFactorFollowsIso4217() {
        assertEquals(OptionalInt.of(1000), Ccy.of("KWd").minorFactor());
        assertEquals(OptionalInt.of(100), Ccy.of("ZAr").minorFactor());
        assertEquals(OptionalInt.of(1), Ccy.of("JPY").minorFactor());
    }

    @Test
    public void aCodeOutsideIso4217HasNoFactor() {
        Ccy offshore = Ccy.of("CNH");
        assertFalse(offshore.isMinorUnit());
        assertEquals("CNH", offshore.majorCode());
        assertEquals(OptionalInt.empty(), offshore.minorFactor());
        assertEquals(OptionalInt.empty(), Ccy.of("XAU").minorFactor());
    }

    @Test
    public void aCodeThatIsNotThreeLettersIsRefused() {
        for (String code : List.of("", "GB", "GBPX", "gbp", "gBP", "G1P", "GB ", " GBP", "N.A", "ÉUR")) {
            assertThrows(IllegalArgumentException.class, () -> Ccy.of(code), code);
        }
        assertThrows(NullPointerException.class, () -> Ccy.of(null));
    }
}
