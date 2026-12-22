package ruc.db.utils;

import org.junit.jupiter.api.Test;
import ruc.db.rsgen.Bucket;
import ruc.db.rsgen.Datum;
import ruc.db.rsgen.EnhancedStatsExtractor.EnhancedColumnStatistics;
import ruc.db.rsgen.VarcharDataGenerator;
import ruc.db.schema.ColumnType;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DateIntDomainAndBucketCapTest {

    @Test
    void detectsValidYyyyMmDdDomainAndRejectsOrdinaryIntegers() {
        List<String> dates = List.of(
                "19920101", "19920215", "19920328", "19920410", "19920522",
                "19920630", "19920714", "19920819", "19920925", "19921031"
        );
        assertTrue(DateIntDomainHelper.isYyyyMmDdDomain(dates, List.of()));
        assertTrue(DateIntDomainHelper.isValidYyyyMmDd(19920229L));
        assertFalse(DateIntDomainHelper.isValidYyyyMmDd(19920365L));
        assertFalse(DateIntDomainHelper.isValidYyyyMmDd(19930229L));

        assertEquals(19930101L, DateIntDomainHelper.nextValidYyyyMmDd(19921231L));
        assertEquals(19921231L, DateIntDomainHelper.prevValidYyyyMmDd(19930101L));
        assertEquals(2L, DateIntDomainHelper.inclusiveDaySpan(19921231L, 19930101L));
        assertEquals(19920301L, DateIntDomainHelper.epochDayToYyyyMmDd(
                DateIntDomainHelper.yyyyMmDdToEpochDay(19920230L)));

        // Single-month values or ordinary integers must not be detected.
        List<String> singleMonth = List.of(
                "19920101", "19920102", "19920103", "19920104", "19920105",
                "19920106", "19920107", "19920108", "19920109", "19920110"
        );
        assertFalse(DateIntDomainHelper.isYyyyMmDdDomain(singleMonth, List.of()));
        List<String> plainInts = List.of("100", "200", "300", "400", "500", "600", "700", "800", "900", "1000");
        assertFalse(DateIntDomainHelper.isYyyyMmDdDomain(plainInts, List.of()));
    }

    @Test
    void pkDomainMapperProducesOnlyValidCalendarDatesForYyyyMmDdDomain() throws Exception {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.dates.d_datekey");
        stats.setDataType("int4");
        stats.setMinValue("19920101");
        stats.setMaxValue("19921231");
        stats.setHistogramBounds(List.of(
                "19920101", "19920201", "19920301", "19920401", "19920501",
                "19920601", "19920701", "19920801", "19920901", "19921001", "19921231"
        ));

        ruc.db.schema.EnhancedColumnStatistics schemaStats = new ruc.db.schema.EnhancedColumnStatistics();
        schemaStats.setColumnName(stats.getColumnName());
        schemaStats.setDataType("int4");
        schemaStats.setMinValue("19920101");
        schemaStats.setMaxValue("19921231");
        schemaStats.setHistogramBounds(stats.getHistogramBounds());

        Method m = Class.forName("ruc.db.generator.PkDomainMapper")
                .getDeclaredMethod("buildSingleIntPkMapping",
                        String.class, ruc.db.schema.EnhancedColumnStatistics.class, int.class);
        m.setAccessible(true);
        long[] mapping = (long[]) m.invoke(null, "public.dates.d_datekey", schemaStats, 366);
        assertEquals(366, mapping.length);
        for (long v : mapping) {
            assertTrue(DateIntDomainHelper.isValidYyyyMmDd(v), "Invalid YYYYMMDD value emitted: " + v);
        }
    }

    @Test
    void denseIntegerBucketRebalanceHonorsMinMcvCapAndPreservesTotalRows() throws Exception {
        List<Bucket> mcvs = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            mcvs.add(Bucket.createMcvBucket(Datum.createInteger(i), 7));
        }
        List<Bucket> buckets = new ArrayList<>(mcvs);
        // Simulate disjoint alternating 2-int and 3-int buckets over [101, 366] (span=266, rows=1856).
        // Evenly assigning 19 rows to every bucket puts 10 rows/value (>7) in 2-int buckets!
        long cur = 101L;
        int idx = 0;
        long targetSum = 0L;
        while (cur <= 366L) {
            long span = (idx % 2 == 0) ? 2L : 3L;
            long hi = Math.min(366L, cur + span - 1L);
            long cnt = 19L;
            buckets.add(Bucket.createHistogramBucket(Datum.createInteger(cur), Datum.createInteger(hi), cnt, Math.min(hi - cur + 1L, cnt)));
            targetSum += cnt;
            cur = hi + 1L;
            idx++;
        }
        // Distribute exactly 1856 rows across the alternating 2-int/3-int buckets (<= 266 * 7 = 1862).
        int numBuckets = buckets.size() - mcvs.size();
        long basePerBucket = 1856L / numBuckets;
        long rem = 1856L % numBuckets;
        for (int i = mcvs.size(); i < buckets.size(); i++) {
            buckets.get(i).setCount(basePerBucket + ((i - mcvs.size()) < rem ? 1L : 0L));
        }
        long expectedTotal = 1856L;

        Method rebalance = Class.forName("ruc.db.rsgen.EnhancedBucketGenerator")
                .getDeclaredMethod("rebalanceDenseIntegerHistogramBuckets", List.class, List.class, long.class);
        rebalance.setAccessible(true);
        rebalance.invoke(null, buckets, mcvs, 266L);

        long actualTotal = 0L;
        for (Bucket b : buckets) {
            if (b.getType() != Bucket.BucketType.HISTOGRAM) continue;
            long lo = (Long) b.getLow().getValue();
            long hi = (Long) b.getHigh().getValue();
            long span = hi - lo + 1L;
            actualTotal += b.getCount();
            assertTrue(b.getCount() <= span * 7L,
                    "Bucket [" + lo + "," + hi + "] exceeded minMcvCount cap: " + b.getCount() + " > " + (span * 7L));
        }
        assertEquals(expectedTotal, actualTotal);
    }

    @Test
    void sparseIntegerBucketsAreUntouchedByDenseRebalance() throws Exception {
        List<Bucket> mcvs = List.of(Bucket.createMcvBucket(Datum.createInteger(1000), 50));
        List<Bucket> buckets = new ArrayList<>(mcvs);
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(1001), Datum.createInteger(5000), 100, 100));
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(5001), Datum.createInteger(200000), 100, 100));

        Method rebalance = Class.forName("ruc.db.rsgen.EnhancedBucketGenerator")
                .getDeclaredMethod("rebalanceDenseIntegerHistogramBuckets", List.class, List.class, long.class);
        rebalance.setAccessible(true);
        rebalance.invoke(null, buckets, mcvs, 200L);

        assertEquals(100L, buckets.get(1).getCount());
        assertEquals(100L, buckets.get(2).getCount());
    }

    @Test
    void randomVarcharGenerationMatchesAvgWidthEvenWhenColumnMaxLengthIs255() {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.part.p_name");
        stats.setDataType("varchar(255)");
        stats.setAvgWidth(13);
        stats.setDataPattern("max_length=255,avg_width=13");

        VarcharDataGenerator gen = new VarcharDataGenerator();
        Object[] data = gen.generateRandomVarcharData(stats, 5000, false);
        double avgLen = 0.0;
        for (Object o : data) {
            avgLen += o.toString().length();
        }
        avgLen /= data.length;
        assertTrue(avgLen >= 9.0 && avgLen <= 17.0,
                "Expected mean generated length close to avgWidth=13, got " + avgLen);
    }

    @Test
    void yyyyMmDdDenseRebalanceUsesCalendarDaySpanAndCapsAtMinMcvCount() throws Exception {
        List<Bucket> mcvs = List.of(Bucket.createMcvBucket(Datum.createInteger(19921210L), 100L));
        List<Bucket> buckets = new ArrayList<>(mcvs);
        // 19921215..19930110 is 27 calendar days (NOT 8896 integer units!), cap = 27 * 100 = 2700
        // 19930111..19930228 is 49 calendar days, cap = 49 * 100 = 4900
        // Putting 3800 rows in each violates bucket 1's cap (3800 > 2700) unless rebalanced by calendar days.
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(19921215L), Datum.createInteger(19930110L), 3800L, 27L));
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(19930111L), Datum.createInteger(19930228L), 3800L, 49L));

        Method rebalance = Class.forName("ruc.db.rsgen.EnhancedBucketGenerator")
                .getDeclaredMethod("rebalanceDenseIntegerHistogramBuckets",
                        List.class, List.class, long.class, boolean.class);
        rebalance.setAccessible(true);
        rebalance.invoke(null, buckets, mcvs, 76L, true);

        long span1 = DateIntDomainHelper.inclusiveDaySpan(19921215L, 19930110L);
        long span2 = DateIntDomainHelper.inclusiveDaySpan(19930111L, 19930228L);
        assertEquals(27L, span1);
        assertEquals(49L, span2);
        assertTrue(buckets.get(1).getCount() <= span1 * 100L,
                "Bucket 1 exceeded YYYYMMDD minMcvCount cap: " + buckets.get(1).getCount());
        assertTrue(buckets.get(2).getCount() <= span2 * 100L,
                "Bucket 2 exceeded YYYYMMDD minMcvCount cap: " + buckets.get(2).getCount());
        assertTrue(buckets.get(1).getDistinct() <= span1);
        assertTrue(buckets.get(2).getDistinct() <= span2);
        assertEquals(7600L, buckets.get(1).getCount() + buckets.get(2).getCount());
    }

    @Test
    void multiBatchPhaseShiftDiversifiesNegativeNdistinctAndKeepsPositiveNdistinctStable() {
        ruc.db.rsgen.RSGenDataGeneratorRefactored gen = new ruc.db.rsgen.RSGenDataGeneratorRefactored(null);
        gen.setDistributionModel("GOLDEN_RATIO");

        List<Bucket> buckets = List.of(Bucket.createHistogramBucket(
                Datum.createDecimal(java.math.BigDecimal.valueOf(100.0)),
                Datum.createDecimal(java.math.BigDecimal.valueOf(1000.0)), 100L, 100L));

        // Negative n_distinct: batch 0 and batch 1 must be disjoint within [100, 1000]
        EnhancedColumnStatistics negStats = new EnhancedColumnStatistics();
        negStats.setColumnName("public.orders.o_totalprice");
        negStats.setDataType("numeric");
        negStats.setNDistinct(-0.68);
        Object[] negB0 = gen.generateColumnDataPublic(negStats, 100L, new ArrayList<>(buckets), 0);
        Object[] negB1 = gen.generateColumnDataPublic(negStats, 100L, new ArrayList<>(buckets), 1);
        java.util.Set<Double> s0 = new java.util.HashSet<>();
        java.util.Set<Double> s1 = new java.util.HashSet<>();
        for (Object o : negB0) s0.add(((Number) o).doubleValue());
        for (Object o : negB1) s1.add(((Number) o).doubleValue());
        java.util.Set<Double> overlap = new java.util.HashSet<>(s0);
        overlap.retainAll(s1);
        assertEquals(0, overlap.size(), "Negative n_distinct batches should be disjoint within sub-intervals");
        for (double v : s1) {
            assertTrue(v >= 100.0 && v <= 1000.0, "Shifted value must stay in bucket bounds: " + v);
        }

        // Positive n_distinct: batch 0 and batch 1 must stay identical
        EnhancedColumnStatistics posStats = new EnhancedColumnStatistics();
        posStats.setColumnName("public.lineitem.l_extendedprice");
        posStats.setDataType("numeric");
        posStats.setNDistinct(5000.0);
        Object[] posB0 = gen.generateColumnDataPublic(posStats, 100L, new ArrayList<>(buckets), 0);
        Object[] posB1 = gen.generateColumnDataPublic(posStats, 100L, new ArrayList<>(buckets), 1);
        assertArrayEquals(posB0, posB1, "Positive n_distinct batches must remain deterministic/identical");
    }

    @Test
    void wordFrequencyVarcharHonorsAvgWidthAbove100UpToColumnMaxLength() {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.partsupp.ps_comment");
        stats.setDataType("varchar(199)");
        stats.setAvgWidth(125);
        stats.setDataPattern("max_length=199,avg_width=125");
        List<String> bounds = List.of(
                "regular deposits boost carefully pending excuses sleep quickly ironic foxes",
                "final accounts wake furiously stealthy requests play closely special packages",
                "blithely bold ideas cajole unusual instructions around express dolphins"
        );
        VarcharDataGenerator gen = new VarcharDataGenerator();
        Object[] data = gen.generateVarcharFromWordFrequency(stats, 2000L, bounds);
        double avgLen = 0.0;
        for (Object o : data) {
            avgLen += o.toString().length();
        }
        avgLen /= data.length;
        assertTrue(avgLen >= 115.0,
                "Expected mean length >= 115 for avgWidth=125/max=199 (not capped at 100), got " + avgLen);
    }

    @Test
    void randomVarcharCentersMinLengthWhenMaxLengthClampsBelowTwiceAvgWidth() {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.part.p_name");
        stats.setDataType("varchar(55)");
        stats.setAvgWidth(33);
        stats.setDataPattern("max_length=55,avg_width=33");
        VarcharDataGenerator gen = new VarcharDataGenerator();
        Object[] data = gen.generateRandomVarcharData(stats, 5000L, false);
        double sumLen = 0.0;
        int minLen = Integer.MAX_VALUE;
        for (Object o : data) {
            int len = o.toString().length();
            sumLen += len;
            if (len < minLen) {
                minLen = len;
            }
        }
        double avgLen = sumLen / data.length;
        assertTrue(avgLen >= 29.0 && avgLen <= 37.0,
                "Expected mean length in [29, 37] for avgWidth=33/max=55, got " + avgLen);
        assertTrue(minLen >= 9,
                "Expected min generated length >= 9 (no 1-char collision noise), got " + minLen);
    }

    @Test
    void capAndSpillPreservesNonUniformTailDensity() throws Exception {
        List<Bucket> mcvs = List.of(Bucket.createMcvBucket(Datum.createInteger(19920101L), 100L));
        List<Bucket> buckets = new ArrayList<>(mcvs);
        // tail: span=50 (19920102..19920220), count=1000, cap=5000
        // mid1: span=20 (19920221..19920311), count=2200, cap=2000 (excess=200)
        // mid2: span=30 (19920312..19920410), count=2000, cap=3000
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(19920102L), Datum.createInteger(19920220L), 1000L, 50L));
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(19920221L), Datum.createInteger(19920311L), 2200L, 20L));
        buckets.add(Bucket.createHistogramBucket(Datum.createInteger(19920312L), Datum.createInteger(19920410L), 2000L, 30L));

        Method rebalance = Class.forName("ruc.db.rsgen.EnhancedBucketGenerator")
                .getDeclaredMethod("rebalanceDenseIntegerHistogramBuckets",
                        List.class, List.class, long.class, boolean.class);
        rebalance.setAccessible(true);
        rebalance.invoke(null, buckets, mcvs, 100L, true);

        long tail = buckets.get(1).getCount();
        long mid1 = buckets.get(2).getCount();
        long mid2 = buckets.get(3).getCount();
        assertEquals(5200L, tail + mid1 + mid2);
        assertTrue(mid1 <= 2000L, "mid1 exceeded cap 2000: " + mid1);
        assertTrue(mid2 <= 3000L, "mid2 exceeded cap 3000: " + mid2);
        assertTrue(tail <= 1200L, "tail should stay near original 1000 (not flattened to ~2600), got " + tail);
    }
}
