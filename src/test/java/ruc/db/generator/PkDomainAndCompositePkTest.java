package ruc.db.generator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnType;
import ruc.db.schema.EnhancedColumnStatistics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PkDomainAndCompositePkTest {

    @AfterEach
    void tearDown() {
        PkDomainMapper.clear();
    }

    @Test
    void singleIntPk_preservesDateKeyDomainUniquenessAndUniformScatter() {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.dates.d_datekey");
        stats.setDataType("int4");
        stats.setMinValue("19920101");
        stats.setMaxValue("19981230");
        List<String> bounds = new ArrayList<>();
        for (int i = 0; i <= 10; i++) {
            bounds.add(Integer.toString(19920101 + i * 6000));
        }
        stats.setHistogramBounds(bounds);

        int size = 2556;
        Column col = new Column(ColumnType.INTEGER);
        col.init();
        col.buildCDFFromStatistics(stats);
        PkDomainMapper.registerSingleIntPk("public.dates.d_datekey", col, size);

        Set<Long> seen = new HashSet<>(size * 2);
        long firstSliceSum = 0L;
        int sliceSize = 256;
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < size; i++) {
            Long v = PkDomainMapper.mapOrdinal("public.dates.d_datekey", i);
            assertNotNull(v);
            assertTrue(seen.add(v), "Duplicate PK value generated: " + v);
            min = Math.min(min, v);
            max = Math.max(max, v);
            if (i < sliceSize) {
                firstSliceSum += v;
            }
        }
        assertEquals(size, seen.size());
        assertTrue(min >= 19920101L && max <= 19981230L, "Range out of domain: " + min + ".." + max);
        double firstSliceMean = (double) firstSliceSum / sliceSize;
        assertTrue(firstSliceMean > 19935000.0 && firstSliceMean < 19975000.0,
                "First contiguous slice should be scattered across domain, got mean=" + firstSliceMean);
    }

    @Test
    void compositeIntPk_generatesUniquePairsWithMcvCountsAndBoundedHighNdv() {
        EnhancedColumnStatistics orderStats = new EnhancedColumnStatistics();
        orderStats.setColumnName("public.lineorder.lo_orderkey");
        orderStats.setDataType("int4");
        orderStats.setMinValue("1");
        orderStats.setMaxValue("10000");
        orderStats.setHistogramBounds(List.of("1", "2500", "5000", "7500", "10000"));

        EnhancedColumnStatistics lineStats = new EnhancedColumnStatistics();
        lineStats.setColumnName("public.lineorder.lo_linenumber");
        lineStats.setDataType("int4");
        lineStats.setMinValue("1");
        lineStats.setMaxValue("7");
        lineStats.setMostCommonValues(List.of("1", "2", "3", "4", "5", "6", "7"));
        lineStats.setMostCommonFrequencies(List.of(0.25, 0.21, 0.18, 0.14, 0.11, 0.07, 0.04));
        lineStats.setMcvCount(7);

        Column orderCol = new Column(ColumnType.INTEGER);
        orderCol.init();
        orderCol.buildCDFFromStatistics(orderStats);

        Column lineCol = new Column(ColumnType.INTEGER);
        lineCol.init();
        lineCol.buildCDFFromStatistics(lineStats);

        long tableSize = 10_000L;
        PkDomainMapper.CompositeIntPkSpec spec =
                PkDomainMapper.CompositeIntPkSpec.tryBuild(List.of(orderCol, lineCol), tableSize);
        assertNotNull(spec);
        assertEquals(1, spec.lowIdx);
        assertEquals(0, spec.highIdx);
        assertEquals(2500L, spec.maxGroupCount);

        Set<String> pairs = new HashSet<>((int) tableSize * 2);
        Set<Long> distinctOrders = new HashSet<>();
        Map<Long, Integer> lineCounts = new HashMap<>();
        for (long ord = 0; ord < tableSize; ord++) {
            long[] p = spec.mapOrdinal(ord);
            assertTrue(pairs.add(p[0] + ":" + p[1]), "Duplicate composite PK: " + p[0] + "," + p[1]);
            distinctOrders.add(p[0]);
            lineCounts.merge(p[1], 1, Integer::sum);
        }
        assertEquals(tableSize, pairs.size());
        assertEquals(2500, distinctOrders.size());
        assertEquals(7, lineCounts.size());
        assertEquals(2500, lineCounts.get(1L));
        assertEquals(400, lineCounts.get(7L));
    }
}
