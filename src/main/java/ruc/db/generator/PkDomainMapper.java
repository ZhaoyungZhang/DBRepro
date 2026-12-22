package ruc.db.generator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnType;
import ruc.db.schema.EnhancedColumnStatistics;
import ruc.db.utils.DateIntDomainHelper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic domain-preserving bijections for integer primary keys and
 * memory-efficient composite integer primary key generators.
 *
 * <p>For single-column INTEGER PKs, maps contiguous RuleTable ordinals
 * {@code [0, tableSize)} to a uniformly shuffled permutation of {@code tableSize}
 * strictly unique integers drawn from the source column's histogram/domain range.
 * This preserves exact PK/FK domain boundaries (e.g., {@code YYYYMMDD} date keys)
 * and prevents skewed RuleTable status partitions from clustering FK values at
 * the start of the domain.</p>
 */
final class PkDomainMapper {
    private static final Logger logger = LoggerFactory.getLogger(PkDomainMapper.class);
    private static final long MAX_SINGLE_PK_ARRAY_SIZE = 100_000_000L;
    private static final Map<String, long[]> SINGLE_PK_MAPS = new ConcurrentHashMap<>();

    private PkDomainMapper() {
    }

    static void clear() {
        SINGLE_PK_MAPS.clear();
    }

    static void registerSingleIntPk(String pkColumnName, Column pkColumn, long tableSize) {
        if (pkColumnName == null || pkColumn == null || tableSize <= 0 || tableSize > MAX_SINGLE_PK_ARRAY_SIZE) {
            return;
        }
        if (pkColumn.getColumnType() != ColumnType.INTEGER) {
            return;
        }
        EnhancedColumnStatistics stats = pkColumn.getStatistics();
        if (stats == null) {
            return;
        }
        if (SINGLE_PK_MAPS.containsKey(pkColumnName)) {
            return;
        }
        long[] mapping = buildSingleIntPkMapping(pkColumnName, stats, (int) tableSize);
        if (mapping != null) {
            SINGLE_PK_MAPS.put(pkColumnName, mapping);
            logger.info("Registered PkDomainMapper for {} (size={}, sampleMin={}, sampleMax={})",
                    pkColumnName, tableSize, stats.getMinValue(), stats.getMaxValue());
        }
    }

    static Long mapOrdinal(String pkColumnName, long ordinal) {
        if (pkColumnName == null || ordinal < 0) {
            return null;
        }
        long[] mapping = SINGLE_PK_MAPS.get(pkColumnName);
        if (mapping == null || ordinal >= mapping.length) {
            return null;
        }
        return mapping[(int) ordinal];
    }

    static long[] buildSingleIntPkMapping(String pkColumnName, EnhancedColumnStatistics stats, int tableSize) {
        if (tableSize <= 0) {
            return null;
        }
        List<Long> bounds = parseLongBounds(stats.getHistogramBounds());
        Long minVal = parseLongOrNull(stats.getMinValue());
        Long maxVal = parseLongOrNull(stats.getMaxValue());
        if (minVal == null && !bounds.isEmpty()) {
            minVal = bounds.get(0);
        }
        if (maxVal == null && !bounds.isEmpty()) {
            maxVal = bounds.get(bounds.size() - 1);
        }
        if (minVal == null) {
            minVal = 1L;
        }
        if (maxVal == null || maxVal < minVal) {
            maxVal = minVal + tableSize - 1L;
        }

        long[] values = new long[tableSize];
        boolean isYyyyMmDd = DateIntDomainHelper.isYyyyMmDdDomain(
                stats.getHistogramBounds(), stats.getMostCommonValues());
        if (isYyyyMmDd) {
            List<Long> epochBounds = new ArrayList<>(bounds.size());
            for (Long b : bounds) {
                epochBounds.add(DateIntDomainHelper.yyyyMmDdToEpochDay(b));
            }
            long epochMin = DateIntDomainHelper.yyyyMmDdToEpochDay(minVal);
            long epochMax = DateIntDomainHelper.yyyyMmDdToEpochDay(maxVal);
            if (epochMax < epochMin) {
                epochMax = epochMin + tableSize - 1L;
            }
            long epochSpan = epochMax - epochMin + 1L;
            if (epochSpan == tableSize) {
                for (int i = 0; i < tableSize; i++) {
                    values[i] = epochMin + i;
                }
            } else if (epochBounds.size() >= 2 && epochSpan >= tableSize) {
                fillFromHistogramBuckets(values, epochBounds, epochMin, epochMax);
            } else {
                for (int i = 0; i < tableSize; i++) {
                    values[i] = epochMin + i;
                }
            }
            for (int i = 0; i < tableSize; i++) {
                values[i] = DateIntDomainHelper.epochDayToYyyyMmDd(values[i]);
            }
        } else {
            long domainSpan = maxVal - minVal + 1L;
            if (domainSpan == tableSize) {
                for (int i = 0; i < tableSize; i++) {
                    values[i] = minVal + i;
                }
            } else if (bounds.size() >= 2 && domainSpan >= tableSize) {
                fillFromHistogramBuckets(values, bounds, minVal, maxVal);
            } else {
                long start = minVal;
                for (int i = 0; i < tableSize; i++) {
                    values[i] = start + i;
                }
            }
        }

        // Deterministic Fisher-Yates shuffle so contiguous RuleTable status blocks
        // map to uniform random subsets of the true PK domain.
        Random rnd = new Random(pkColumnName.hashCode() * 31L + tableSize);
        for (int i = tableSize - 1; i > 0; i--) {
            int j = rnd.nextInt(i + 1);
            long tmp = values[i];
            values[i] = values[j];
            values[j] = tmp;
        }
        return values;
    }

    private static void fillFromHistogramBuckets(long[] out, List<Long> bounds, long domainMin, long domainMax) {
        int n = out.length;
        int numBuckets = bounds.size() - 1;
        long prev = Long.MIN_VALUE;
        int idx = 0;
        for (int b = 0; b < numBuckets && idx < n; b++) {
            int cnt = n / numBuckets + (b < (n % numBuckets) ? 1 : 0);
            if (cnt <= 0) {
                continue;
            }
            long lo = Math.max(domainMin, bounds.get(b));
            long hi = Math.min(domainMax, bounds.get(b + 1));
            if (prev != Long.MIN_VALUE && lo <= prev) {
                lo = prev + 1L;
            }
            if (hi < lo) {
                hi = lo;
            }
            long remainingNeeded = n - idx;
            // Ensure we leave enough room up to domainMax when possible, without breaking uniqueness.
            long bucketSpan = hi - lo + 1L;
            if (bucketSpan >= cnt) {
                double step = (double) bucketSpan / cnt;
                for (int k = 0; k < cnt && idx < n; k++) {
                    long candidate = lo + (long) Math.floor(k * step);
                    if (prev != Long.MIN_VALUE && candidate <= prev) {
                        candidate = prev + 1L;
                    }
                    if (candidate > hi) {
                        candidate = hi;
                    }
                    out[idx++] = candidate;
                    prev = candidate;
                }
            } else {
                for (int k = 0; k < cnt && idx < n; k++) {
                    long candidate = (prev == Long.MIN_VALUE) ? lo : prev + 1L;
                    out[idx++] = candidate;
                    prev = candidate;
                }
            }
            if (idx < n && remainingNeeded <= 0) {
                break;
            }
        }
        while (idx < n) {
            long candidate = (prev == Long.MIN_VALUE) ? domainMin : prev + 1L;
            out[idx++] = candidate;
            prev = candidate;
        }
    }

    static List<Long> parseLongBounds(List<String> rawBounds) {
        if (rawBounds == null || rawBounds.isEmpty()) {
            return List.of();
        }
        List<Long> parsed = new ArrayList<>(rawBounds.size());
        for (String s : rawBounds) {
            Long v = parseLongOrNull(s);
            if (v != null) {
                parsed.add(v);
            }
        }
        parsed.sort(Long::compareTo);
        return parsed;
    }

    static Long parseLongOrNull(String value) {
        if (value == null || value.isEmpty() || "\\N".equals(value)) {
            return null;
        }
        String trimmed = value.trim();
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            try {
                return new BigDecimal(trimmed).longValue();
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /**
     * Memory-efficient O(log M) mapper for non-FK 2-column composite INTEGER PKs where
     * one component is low-cardinality MCV-dominated (e.g., line number 1..7) and the
     * other is a high-cardinality key (e.g., order key).
     */
    static final class CompositeIntPkSpec {
        final int lowIdx;
        final int highIdx;
        final long[] lowValues;
        final long[] prefixSums;
        final long maxGroupCount;
        final long[] highBounds;
        final long highMin;
        final long highMax;
        final long tableSize;

        private CompositeIntPkSpec(int lowIdx, int highIdx, long[] lowValues, long[] prefixSums,
                                   long maxGroupCount, long[] highBounds, long highMin, long highMax,
                                   long tableSize) {
            this.lowIdx = lowIdx;
            this.highIdx = highIdx;
            this.lowValues = lowValues;
            this.prefixSums = prefixSums;
            this.maxGroupCount = maxGroupCount;
            this.highBounds = highBounds;
            this.highMin = highMin;
            this.highMax = highMax;
            this.tableSize = tableSize;
        }

        static CompositeIntPkSpec tryBuild(List<Column> pkColumns, long tableSize) {
            if (pkColumns == null || pkColumns.size() != 2 || tableSize <= 0) {
                return null;
            }
            Column c0 = pkColumns.get(0);
            Column c1 = pkColumns.get(1);
            if (c0 == null || c1 == null
                    || c0.getColumnType() != ColumnType.INTEGER
                    || c1.getColumnType() != ColumnType.INTEGER) {
                return null;
            }
            boolean c0Low = isLowCardMcvDominated(c0.getStatistics());
            boolean c1Low = isLowCardMcvDominated(c1.getStatistics());
            if (!c0Low && !c1Low) {
                return null;
            }
            int lowIdx;
            int highIdx;
            if (c0Low && !c1Low) {
                lowIdx = 0;
                highIdx = 1;
            } else if (c1Low && !c0Low) {
                lowIdx = 1;
                highIdx = 0;
            } else {
                int n0 = c0.getStatistics().getMostCommonValues().size();
                int n1 = c1.getStatistics().getMostCommonValues().size();
                lowIdx = n0 <= n1 ? 0 : 1;
                highIdx = 1 - lowIdx;
            }
            EnhancedColumnStatistics lowStats = pkColumns.get(lowIdx).getStatistics();
            EnhancedColumnStatistics highStats = pkColumns.get(highIdx).getStatistics();
            if (highStats == null) {
                return null;
            }

            List<String> mcvs = lowStats.getMostCommonValues();
            List<Double> freqs = lowStats.getMostCommonFrequencies();
            int m = Math.min(mcvs.size(), freqs.size());
            if (m <= 0) {
                return null;
            }
            double sumFreq = 0.0;
            List<long[]> pairs = new ArrayList<>(m);
            List<Double> validFreqs = new ArrayList<>(m);
            for (int i = 0; i < m; i++) {
                Long val = parseLongOrNull(mcvs.get(i));
                Double f = freqs.get(i);
                if (val == null || f == null || f <= 0.0) {
                    continue;
                }
                pairs.add(new long[]{val, 0L});
                validFreqs.add(f);
                sumFreq += f;
            }
            if (pairs.isEmpty() || sumFreq <= 0.0) {
                return null;
            }
            long totalAssigned = 0L;
            for (int i = 0; i < pairs.size(); i++) {
                long cnt = Math.max(1L, Math.round((validFreqs.get(i) / sumFreq) * tableSize));
                pairs.get(i)[1] = cnt;
                totalAssigned += cnt;
            }
            // Sort descending by count so prefix[0] has maxGroupCount (most natural orderkey nesting).
            pairs.sort(Comparator.comparingLong((long[] p) -> p[1]).reversed().thenComparingLong(p -> p[0]));
            long diff = tableSize - totalAssigned;
            if (diff != 0) {
                int pos = 0;
                while (diff != 0) {
                    int idx = pos % pairs.size();
                    if (diff > 0) {
                        pairs.get(idx)[1]++;
                        diff--;
                    } else if (pairs.get(idx)[1] > 1) {
                        pairs.get(idx)[1]--;
                        diff++;
                    }
                    pos++;
                }
            }
            long[] lowValues = new long[pairs.size()];
            long[] prefixSums = new long[pairs.size() + 1];
            long maxCount = 0L;
            for (int i = 0; i < pairs.size(); i++) {
                lowValues[i] = pairs.get(i)[0];
                long cnt = pairs.get(i)[1];
                if (cnt > maxCount) {
                    maxCount = cnt;
                }
                prefixSums[i + 1] = prefixSums[i] + cnt;
            }

            List<Long> hBoundsList = parseLongBounds(highStats.getHistogramBounds());
            long[] hBounds = hBoundsList.stream().mapToLong(Long::longValue).toArray();
            Long hMinObj = parseLongOrNull(highStats.getMinValue());
            Long hMaxObj = parseLongOrNull(highStats.getMaxValue());
            long hMin = hMinObj != null ? hMinObj : (hBounds.length > 0 ? hBounds[0] : 1L);
            long hMax = hMaxObj != null ? hMaxObj : (hBounds.length > 0 ? hBounds[hBounds.length - 1] : Math.max(hMin, maxCount));
            if (hMax - hMin + 1L < maxCount) {
                hMax = hMin + maxCount - 1L;
            }
            return new CompositeIntPkSpec(lowIdx, highIdx, lowValues, prefixSums, maxCount, hBounds, hMin, hMax, tableSize);
        }

        private static boolean isLowCardMcvDominated(EnhancedColumnStatistics stats) {
            if (stats == null || stats.getMostCommonValues() == null || stats.getMostCommonFrequencies() == null) {
                return false;
            }
            int m = Math.min(stats.getMostCommonValues().size(), stats.getMostCommonFrequencies().size());
            if (m <= 0 || m > 1000) {
                return false;
            }
            double sum = 0.0;
            for (int i = 0; i < m; i++) {
                Double f = stats.getMostCommonFrequencies().get(i);
                if (f != null && f > 0.0) {
                    sum += f;
                }
            }
            return sum >= 0.95;
        }

        /**
         * Maps global ordinal in [0, tableSize) to unique (pk0, pk1) pair in O(log M).
         */
        long[] mapOrdinal(long ordinal) {
            long[] pair = new long[2];
            if (ordinal < 0 || ordinal >= tableSize) {
                pair[highIdx] = highMax + 1L + Math.max(0L, ordinal);
                pair[lowIdx] = lowValues[0];
                return pair;
            }
            int lo = 0;
            int hi = lowValues.length - 1;
            int j = 0;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (prefixSums[mid] <= ordinal && ordinal < prefixSums[mid + 1]) {
                    j = mid;
                    break;
                } else if (ordinal < prefixSums[mid]) {
                    hi = mid - 1;
                } else {
                    lo = mid + 1;
                }
            }
            long groupCount = prefixSums[j + 1] - prefixSums[j];
            long localIdx = ordinal - prefixSums[j];
            long g = (groupCount <= 1L || groupCount >= maxGroupCount)
                    ? localIdx
                    : (localIdx * maxGroupCount) / groupCount;
            pair[highIdx] = mapHighGroup(g);
            pair[lowIdx] = lowValues[j];
            return pair;
        }

        /**
         * Strictly monotonic O(1) mapping from g in [0, maxGroupCount) into [highMin, highMax]
         * following highBounds when span allows.
         */
        long mapHighGroup(long g) {
            long span = highMax - highMin + 1L;
            if (maxGroupCount <= 1L || span <= maxGroupCount) {
                return highMin + g;
            }
            if (highBounds.length >= 2) {
                int numBuckets = highBounds.length - 1;
                long basePerBucket = maxGroupCount / numBuckets;
                long rem = maxGroupCount % numBuckets;
                long fullCutoff = (basePerBucket + 1L) * rem;
                int b;
                long localIdx;
                long bucketCount;
                if (g < fullCutoff) {
                    bucketCount = basePerBucket + 1L;
                    b = (int) (g / bucketCount);
                    localIdx = g % bucketCount;
                } else {
                    bucketCount = basePerBucket;
                    long shifted = g - fullCutoff;
                    b = (int) (rem + (bucketCount > 0 ? shifted / bucketCount : 0));
                    localIdx = bucketCount > 0 ? shifted % bucketCount : 0;
                }
                b = Math.max(0, Math.min(numBuckets - 1, b));
                long bLo = highBounds[b];
                long bHi = highBounds[b + 1];
                if (bHi - bLo + 1L >= bucketCount && bucketCount > 0) {
                    return bLo + (long) (((double) localIdx * (bHi - bLo + 1L)) / bucketCount);
                }
            }
            // Fallback: strictly monotonic spread across [highMin, highMax]
            return highMin + (long) (((double) g * span) / maxGroupCount);
        }
    }
}
