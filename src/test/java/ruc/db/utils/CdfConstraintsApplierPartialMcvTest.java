package ruc.db.utils;

import org.junit.jupiter.api.Test;
import ruc.db.rsgen.EnhancedStatsExtractor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CdfConstraintsApplierPartialMcvTest {

    @Test
    void partialMcvHistogramColumn_skipsGlobalIpfAndPreservesRemainingMassForHistogram() {
        EnhancedStatsExtractor.EnhancedColumnStatistics stats = new EnhancedStatsExtractor.EnhancedColumnStatistics();
        stats.setColumnName("public.orders.o_orderdate");
        stats.setDataType("date");
        stats.setMostCommonValues(List.of("1993-01-22", "1994-01-04", "1995-02-27"));
        stats.setMostCommonFrequencies(List.of(0.001, 0.001, 0.001));
        stats.setHistogramBounds(List.of("1992-01-01", "1994-01-01", "1996-01-01", "1998-08-02"));

        Map<String, Object> constraints = new HashMap<>();
        constraints.put("1993-01-22", new HashMap<>(Map.of(
                "operator", "GE", "selectivity", "0.037677", "constraintType", "UPDATE_MCV")));
        constraints.put("1995-02-27", new HashMap<>(Map.of(
                "operator", "LT", "selectivity", "0.482747", "constraintType", "UPDATE_MCV")));

        Map<String, Double> out = CdfConstraintsApplier.applyConstraintsAndGetAdjustedFrequencies(stats, constraints);
        double sum = out.values().stream().mapToDouble(Double::doubleValue).sum();
        assertTrue(sum < 0.05, "Partial MCV histogram column must NOT be inflated to 1.0, got sum=" + sum);
        assertEquals(0.001, out.get("1993-01-22"), 1e-9);
    }

    @Test
    void partialMcvHistogramColumn_appliesDirectPointEqUpdateWithoutInflatingSum() {
        ruc.db.schema.EnhancedColumnStatistics stats = new ruc.db.schema.EnhancedColumnStatistics();
        stats.setColumnName("public.part.p_type");
        stats.setDataType("varchar");
        stats.setMostCommonValues(List.of("STANDARD ANODIZED TIN", "OTHER TYPE"));
        stats.setMostCommonFrequencies(List.of(0.005, 0.01));
        stats.setHistogramBounds(List.of("A", "M", "Z"));

        Map<String, Object> constraints = new HashMap<>();
        constraints.put("STANDARD ANODIZED TIN", new HashMap<>(Map.of(
                "operator", "EQ", "selectivity", "0.006835", "constraintType", "UPDATE_MCV")));

        assertTrue(CdfConstraintsApplier.applyConstraintToStatistics(stats, constraints));
        double sum = stats.getMostCommonFrequencies().stream().mapToDouble(Double::doubleValue).sum();
        assertEquals(0.016835, sum, 1e-6);
        assertEquals(0.006835, stats.getMostCommonFrequencies().get(0), 1e-6);
    }

    @Test
    void columnCdfGeLookup_usesFullHistogramForPartialMcvDateColumn() {
        ruc.db.schema.EnhancedColumnStatistics stats = new ruc.db.schema.EnhancedColumnStatistics();
        stats.setColumnName("public.orders.o_orderdate");
        stats.setDataType("date");
        stats.setMostCommonValues(List.of("1993-01-22", "1993-02-17", "1993-09-21"));
        stats.setMostCommonFrequencies(List.of(0.003, 0.003, 0.003));
        stats.setHistogramBounds(List.of(
                "1992-01-01", "1993-01-01", "1994-01-01", "1995-01-01",
                "1996-01-01", "1997-01-01", "1998-01-01", "1998-08-02"
        ));
        stats.setMcvCount(3);
        stats.setMinValue("1992-01-01");
        stats.setMaxValue("1998-08-02");
        stats.setNdistinct(2406.0);
        stats.setTableSize(100000L);

        ruc.db.schema.Column col = new ruc.db.schema.Column(ruc.db.schema.ColumnType.DATE);
        col.init();
        col.buildCDFFromStatistics(stats);
        ruc.db.schema.ColumnCDF cdf = col.getColumnCDF();
        Object selected = cdf.findValueBySelectivity(
                new java.math.BigDecimal("0.0377"),
                ruc.db.generator.constraintchain.filter.operation.CompareOperator.GE);
        assertNotNull(selected);
        java.time.LocalDate d1 = java.time.LocalDate.parse(selected.toString());
        assertTrue(!d1.isBefore(java.time.LocalDate.of(1998, 4, 15))
                        && !d1.isAfter(java.time.LocalDate.of(1998, 6, 20)),
                "GE 0.0377 over 7 buckets 1992..1998-08 should interpolate into Q2 1998, got: " + d1);

        Object selected2 = cdf.findValueBySelectivity(
                new java.math.BigDecimal("0.0383"),
                ruc.db.generator.constraintchain.filter.operation.CompareOperator.GE);
        assertNotNull(selected2);
        java.time.LocalDate d2 = java.time.LocalDate.parse(selected2.toString());
        assertNotEquals(d1, d2, "GE 0.0377 and GE 0.0383 should interpolate to distinct dates");
    }
}
