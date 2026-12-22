package ruc.db.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class VarcharPatternManagerAutoDetectTest {

    @AfterEach
    void cleanup() {
        VarcharPatternManager.clearForTesting();
    }

    @Test
    void detectsMfgrPrefixIntPatternFromCatalogStats() {
        List<String> mcvs = List.of("MFGR#111", "MFGR#2221", "MFGR#2228", "MFGR#2239", "MFGR#4117");
        List<Double> freqs = List.of(0.01, 0.02, 0.015, 0.012, 0.018);
        List<String> bounds = List.of("MFGR#111", "MFGR#1417", "MFGR#2321", "MFGR#4127", "MFGR#5540");

        var spec = VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.part.p_brand", "varchar", mcvs, freqs, bounds, 1000.0, 200000L);

        assertNotNull(spec);
        assertEquals("MFGR#", spec.prefix);
        assertEquals(111, spec.min);
        assertEquals(5540, spec.max);
        assertEquals("MFGR#2221", spec.formatValue(2221));
        assertEquals("MFGR#111", spec.formatValue(111));
        assertNotNull(spec.mcvValues);
        assertEquals(5, spec.mcvValues.size());
        assertNotNull(spec.histogramBounds);
        assertEquals(List.of(111, 1417, 2321, 4127, 5540), spec.histogramBounds);
        assertEquals(1000.0, spec.ndistinct);
    }

    @Test
    void preservesZeroPaddedFixedWidth() {
        List<String> samples = List.of("CODE#0001", "CODE#0012", "CODE#0105", "CODE#0500", "CODE#1200");
        var spec = VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.items.code", "bpchar", samples, List.of(0.1, 0.1, 0.1, 0.1, 0.1),
                List.of(), -0.5, 1000L);

        assertNotNull(spec);
        assertEquals("CODE#", spec.prefix);
        assertEquals("CODE#0007", spec.formatValue(7));
        assertEquals(500.0, spec.ndistinct);
        assertNotNull(spec.histogramBounds);
    }

    @Test
    void rejectsNonPrefixIntColumns() {
        assertNull(VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.part.p_type", "varchar",
                List.of("STANDARD ANODIZED TIN", "PROMO BRUSHED COPPER", "SMALL POLISHED BRASS",
                        "LARGE PLATED NICKEL", "ECONOMY BURNISHED STEEL"),
                List.of(0.1, 0.1, 0.1, 0.1, 0.1), List.of(), 150.0, 10000L));

        assertNull(VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.mixed.col", "varchar",
                List.of("Brand#11", "Brand#12", "MFGR#13", "MFGR#14", "Brand#15"),
                List.of(0.1, 0.1, 0.1, 0.1, 0.1), List.of(), 5.0, 1000L));

        assertNull(VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.num.col", "int4",
                List.of("MFGR#1", "MFGR#2", "MFGR#3", "MFGR#4", "MFGR#5"),
                List.of(0.1, 0.1, 0.1, 0.1, 0.1), List.of(), 5.0, 1000L));

        assertNull(VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.digits.col", "varchar",
                List.of("100", "200", "300", "400", "500"),
                List.of(0.1, 0.1, 0.1, 0.1, 0.1), List.of(), 5.0, 1000L));
    }

    @Test
    void detectsBrandPatternWithTwoDigits() {
        List<String> samples = List.of("Brand#11", "Brand#15", "Brand#23", "Brand#32", "Brand#45", "Brand#55");
        var spec = VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.part.p_brand", "bpchar", samples,
                List.of(0.04, 0.04, 0.04, 0.04, 0.04, 0.04),
                samples, 25.0, 200000L);

        assertNotNull(spec);
        assertEquals("Brand#", spec.prefix);
        assertEquals(11, spec.min);
        assertEquals(55, spec.max);
        assertEquals("Brand#15", spec.formatValue(15));
    }
}
