package ruc.db.rsgen;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ruc.db.utils.VarcharPatternManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrefixIntAndBucketFixTest {

    @AfterEach
    void cleanup() {
        VarcharPatternManager.clearForTesting();
    }

    @Test
    void fillPrefixIntByVirtualStats_excludesFixedEqAndPreservesAllNonFixedMcvs() {
        VarcharPatternManager.PrefixIntSpec spec = VarcharPatternManager.autoDetectAndRegisterPrefixInt(
                "public.part.p_mfgr", "varchar",
                List.of("MFGR#1", "MFGR#2", "MFGR#3", "MFGR#4", "MFGR#5"),
                List.of(0.20, 0.20, 0.20, 0.20, 0.20),
                List.of(), 5.0, 10_000L);

        int tableSize = 10_000;
        int fixedFiveCount = 4_000;
        Object[] data = new Object[tableSize];
        for (int i = 0; i < fixedFiveCount; i++) {
            data[i] = "MFGR#5";
        }

        VarcharDataGenerator gen = new VarcharDataGenerator();
        gen.fillPrefixIntByVirtualStats(data, fixedFiveCount, spec, 1, 5, Set.of(5));

        Map<String, Integer> counts = new HashMap<>();
        for (Object v : data) {
            counts.merge(String.valueOf(v), 1, Integer::sum);
        }
        assertEquals(fixedFiveCount, counts.get("MFGR#5"));
        for (int k = 1; k <= 4; k++) {
            int c = counts.getOrDefault("MFGR#" + k, 0);
            assertEquals(1500, c, "Expected exact proportional share for MFGR#" + k);
        }
        assertEquals(5, counts.size());
    }

    @Test
    void unifiedMcvAndHistogram_preservesTableSizeRangeAndDistinctBudget() {
        EnhancedStatsExtractor.EnhancedColumnStatistics stats = new EnhancedStatsExtractor.EnhancedColumnStatistics();
        stats.setColumnName("public.lineorder.lo_supplycost");
        stats.setTableName("public.lineorder");
        stats.setDataType("int4");
        stats.setNullable(false);
        stats.setNullFraction(0.0);
        stats.setNDistinct(1000.0);
        stats.setMostCommonValues(List.of("100", "250", "500", "750", "900"));
        stats.setMostCommonFrequencies(List.of(0.02, 0.02, 0.02, 0.02, 0.02));
        stats.setMcvCount(5);

        List<String> bounds = new ArrayList<>();
        for (int i = 0; i <= 10; i++) {
            bounds.add(Integer.toString(i * 100));
        }
        stats.setHistogramBounds(bounds);
        stats.setHistogramBoundsCount(bounds.size());
        stats.setMinValue("0");
        stats.setMaxValue("1000");

        long tableSize = 100_000L;
        EnhancedBucketGenerator bg = new EnhancedBucketGenerator(null);
        List<Bucket> buckets = bg.generateBuckets(stats, tableSize, null, tableSize);

        long totalRows = buckets.stream().mapToLong(Bucket::getCount).sum();
        long totalDistinct = buckets.stream().mapToLong(Bucket::getDistinct).sum();
        long mcvBuckets = buckets.stream().filter(b -> b.getType() == Bucket.BucketType.MCV).count();
        long maxHigh = buckets.stream()
                .filter(b -> b.getHigh() != null && b.getHigh().getValue() instanceof Long)
                .mapToLong(b -> (Long) b.getHigh().getValue())
                .max()
                .orElse(-1L);

        assertEquals(tableSize, totalRows, "Total bucket rows must equal tableSize");
        assertEquals(5L, mcvBuckets, "Each MCV bucket must appear exactly once");
        assertTrue(maxHigh >= 999L, "Upper histogram buckets must not be truncated: maxHigh=" + maxHigh);
        assertTrue(totalDistinct <= 1000L, "Total distinct must not exceed original NDV: " + totalDistinct);
        assertFalse(buckets.stream().anyMatch(b -> b.getCount() <= 0), "No empty buckets");
    }

    @Test
    void unifiedMcvAndHistogram_adjacentIntegerBucketsAreDisjoint() {
        EnhancedStatsExtractor.EnhancedColumnStatistics stats = new EnhancedStatsExtractor.EnhancedColumnStatistics();
        stats.setColumnName("public.dates.d_daynuminyear");
        stats.setTableName("public.dates");
        stats.setDataType("int4");
        stats.setNullable(false);
        stats.setNullFraction(0.0);
        stats.setNDistinct(366.0);

        List<String> mcvs = new ArrayList<>();
        List<Double> freqs = new ArrayList<>();
        for (int v = 1; v <= 100; v++) {
            mcvs.add(Integer.toString(v));
            freqs.add(7.0 / 2556.0);
        }
        stats.setMostCommonValues(mcvs);
        stats.setMostCommonFrequencies(freqs);
        stats.setMcvCount(mcvs.size());

        List<String> bounds = new ArrayList<>();
        for (int i = 0; i <= 100; i++) {
            bounds.add(Integer.toString(101 + (int) Math.round(i * 265.0 / 100.0)));
        }
        stats.setHistogramBounds(bounds);
        stats.setHistogramBoundsCount(bounds.size());
        stats.setMinValue("1");
        stats.setMaxValue("366");

        EnhancedBucketGenerator bg = new EnhancedBucketGenerator(null);
        List<Bucket> buckets = bg.generateBuckets(stats, 2556L, null, 2556L);

        assertEquals(2556L, buckets.stream().mapToLong(Bucket::getCount).sum());
        List<Bucket> hist = buckets.stream().filter(b -> b.getType() == Bucket.BucketType.HISTOGRAM).toList();
        assertFalse(hist.isEmpty());
        for (int i = 1; i < hist.size(); i++) {
            long prevHigh = (Long) hist.get(i - 1).getHigh().getValue();
            long curLow = (Long) hist.get(i).getLow().getValue();
            assertTrue(curLow > prevHigh,
                    "Adjacent integer histogram buckets must be disjoint: prevHigh=" + prevHigh + ", curLow=" + curLow);
        }
    }
}
