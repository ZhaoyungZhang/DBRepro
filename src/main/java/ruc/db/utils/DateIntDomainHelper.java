package ruc.db.utils;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * General-purpose detector and converter for integer columns that encode
 * calendar dates in {@code YYYYMMDD} decimal format (e.g. {@code 19920101}).
 *
 * <p>Interpolating such columns in raw integer space creates impossible month
 * gaps (e.g. {@code 19921231 -> 19930101} is +8870 instead of +1 day) and
 * invalid dates (e.g. {@code 19920365}). Converting to/from contiguous epoch days
 * preserves calendar uniformity while keeping exact integer output values.</p>
 */
public final class DateIntDomainHelper {
    private static final long MIN_YYYYMMDD = 19000101L;
    private static final long MAX_YYYYMMDD = 21991231L;
    private static final int MIN_DISTINCT_VALUES = 10;

    private DateIntDomainHelper() {
    }

    /**
     * Returns {@code true} only when the combined histogram bounds and MCVs
     * contain at least {@value #MIN_DISTINCT_VALUES} distinct values, every
     * non-null value parses as a valid calendar date in
     * {@code [19000101, 21991231]}, and the values span at least two distinct
     * {@code (year, month)} pairs.
     */
    public static boolean isYyyyMmDdDomain(List<String> histogramBounds, List<String> mcvs) {
        Set<Long> distinctValues = new HashSet<>();
        Set<Long> distinctYearMonths = new HashSet<>();
        if (!inspectValues(histogramBounds, distinctValues, distinctYearMonths)) {
            return false;
        }
        if (!inspectValues(mcvs, distinctValues, distinctYearMonths)) {
            return false;
        }
        return distinctValues.size() >= MIN_DISTINCT_VALUES && distinctYearMonths.size() >= 2;
    }

    private static boolean inspectValues(List<String> values, Set<Long> distinctValues, Set<Long> distinctYearMonths) {
        if (values == null) {
            return true;
        }
        for (String raw : values) {
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Long parsed = parseStrictLong(trimmed);
            if (parsed == null || parsed < MIN_YYYYMMDD || parsed > MAX_YYYYMMDD) {
                return false;
            }
            if (!isValidYyyyMmDd(parsed)) {
                return false;
            }
            distinctValues.add(parsed);
            distinctYearMonths.add(parsed / 100L);
        }
        return true;
    }

    public static boolean isValidYyyyMmDd(long value) {
        if (value < MIN_YYYYMMDD || value > MAX_YYYYMMDD) {
            return false;
        }
        int year = (int) (value / 10000L);
        int month = (int) ((value / 100L) % 100L);
        int day = (int) (value % 100L);
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return false;
        }
        try {
            LocalDate.of(year, month, day);
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }

    public static long yyyyMmDdToEpochDay(long value) {
        LocalDate date = toNearestValidLocalDate(value);
        return date.toEpochDay();
    }

    public static long epochDayToYyyyMmDd(long epochDay) {
        LocalDate date = LocalDate.ofEpochDay(epochDay);
        return date.getYear() * 10000L + date.getMonthValue() * 100L + date.getDayOfMonth();
    }

    /**
     * Converts a {@code YYYYMMDD} integer (or a slightly shifted boundary such
     * as {@code 19920230} produced by {@code origLow + 1}) to the nearest valid
     * {@link LocalDate}, advancing invalid day-of-month values forward cleanly.
     */
    public static LocalDate toNearestValidLocalDate(long value) {
        long clamped = Math.max(MIN_YYYYMMDD, Math.min(MAX_YYYYMMDD, value));
        int year = (int) (clamped / 10000L);
        int month = (int) ((clamped / 100L) % 100L);
        int day = (int) (clamped % 100L);
        if (month < 1) {
            month = 1;
            day = 1;
        } else if (month > 12) {
            month = 12;
            day = 31;
        }
        LocalDate firstOfMonth = LocalDate.of(year, month, 1);
        int len = firstOfMonth.lengthOfMonth();
        if (day < 1) {
            return firstOfMonth;
        }
        if (day > len) {
            // A shifted boundary (e.g., 19920230 or 19920431) advances to the next valid date.
            return firstOfMonth.plusDays(len);
        }
        return LocalDate.of(year, month, day);
    }

    public static long nextValidYyyyMmDd(long value) {
        return epochDayToYyyyMmDd(yyyyMmDdToEpochDay(value) + 1L);
    }

    public static long prevValidYyyyMmDd(long value) {
        return epochDayToYyyyMmDd(yyyyMmDdToEpochDay(value) - 1L);
    }

    public static long inclusiveDaySpan(long lowYyyyMmDd, long highYyyyMmDd) {
        long lo = yyyyMmDdToEpochDay(lowYyyyMmDd);
        long hi = yyyyMmDdToEpochDay(highYyyyMmDd);
        return hi >= lo ? (hi - lo + 1L) : 0L;
    }

    private static Long parseStrictLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
