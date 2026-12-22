package ruc.db.analyzer;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnManager;
import ruc.db.schema.EnhancedColumnStatistics;
import ruc.db.utils.CommonUtils;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only view of RSGen's {@code enhanced_column_statistics.json} for Stage 1.
 *
 * <p>Stage 1 historically recomputed exact MIN/MAX/COUNT(DISTINCT) values from the source
 * database.  RSGen has already paid that cost, so prepare should reuse those values and only
 * query the database for statistics that are genuinely absent or malformed.</p>
 */
final class PrepareStatisticsSource {
    private static final Logger LOGGER = LoggerFactory.getLogger(PrepareStatisticsSource.class);
    private static final Pattern MAX_LENGTH_PATTERN =
            Pattern.compile("(?:^|,)\\s*max_length\\s*=\\s*(\\d+)", Pattern.CASE_INSENSITIVE);

    private final String sourcePath;
    private final Map<String, TableStatistics> tables;

    private PrepareStatisticsSource(String sourcePath, Map<String, TableStatistics> tables) {
        this.sourcePath = sourcePath;
        this.tables = tables;
    }

    static PrepareStatisticsSource load(String path) throws IOException {
        JsonNode root = CommonUtils.MAPPER.readTree(new File(path));
        if (root == null || !root.isObject()) {
            throw new IOException("统计信息文件根节点必须是 JSON object: " + path);
        }

        Map<String, TableStatistics> tables = new LinkedHashMap<>();
        root.fields().forEachRemaining(tableEntry -> {
            String canonicalTable = normalize(tableEntry.getKey());
            JsonNode tableNode = tableEntry.getValue();
            long tableSize = tableNode.path("tableSize").asLong(0L);
            Map<String, EnhancedColumnStatistics> columns = new LinkedHashMap<>();
            JsonNode columnsNode = tableNode.path("columns");
            if (columnsNode.isObject()) {
                columnsNode.fields().forEachRemaining(columnEntry -> {
                    EnhancedColumnStatistics statistics = CommonUtils.MAPPER.convertValue(
                            columnEntry.getValue(), EnhancedColumnStatistics.class);
                    statistics.setTableSize(tableSize);
                    columns.put(normalize(columnEntry.getKey()), statistics);
                });
            }
            tables.put(canonicalTable, new TableStatistics(tableSize, columns));
        });
        return new PrepareStatisticsSource(path, tables);
    }

    String getSourcePath() {
        return sourcePath;
    }

    boolean hasTable(String canonicalTableName) {
        return tables.containsKey(normalize(canonicalTableName));
    }

    OptionalLong getTableSize(String canonicalTableName) {
        TableStatistics table = tables.get(normalize(canonicalTableName));
        return table == null ? OptionalLong.empty() : OptionalLong.of(table.tableSize());
    }

    Optional<List<String>> getPrimaryKeys(String canonicalTableName) {
        TableStatistics table = tables.get(normalize(canonicalTableName));
        if (table == null) {
            return Optional.empty();
        }
        List<String> primaryKeys = table.columns().entrySet().stream()
                .filter(entry -> entry.getValue().isPrimaryKey())
                .map(Map.Entry::getKey)
                .toList();
        return Optional.of(primaryKeys);
    }

    ApplicationSummary applyColumnStatistics(String canonicalTableName,
                                             Collection<String> canonicalColumnNames) {
        TableStatistics table = tables.get(normalize(canonicalTableName));
        if (table == null) {
            return new ApplicationSummary(List.of(), new ArrayList<>(canonicalColumnNames), List.of());
        }

        List<String> applied = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        List<String> allNull = new ArrayList<>();
        for (String canonicalColumnName : canonicalColumnNames) {
            String normalizedColumn = normalize(canonicalColumnName);
            EnhancedColumnStatistics statistics = table.columns().get(normalizedColumn);
            Column column = ColumnManager.getInstance().getColumn(normalizedColumn);
            if (statistics == null || column == null) {
                missing.add(canonicalColumnName);
                continue;
            }
            try {
                if (applyToColumn(column, statistics, table.tableSize())) {
                    applied.add(canonicalColumnName);
                    if (isAllNull(statistics, table.tableSize())) {
                        allNull.add(canonicalColumnName);
                    }
                } else {
                    missing.add(canonicalColumnName);
                }
            } catch (RuntimeException exception) {
                LOGGER.warn("统计文件中的列 {} 无法转换为 prepare 分布，将回退数据库: {}",
                        canonicalColumnName, exception.getMessage());
                missing.add(canonicalColumnName);
            }
        }
        return new ApplicationSummary(applied, missing, allNull);
    }

    /** Returns false when the statistics do not contain enough information for this column. */
    static boolean applyToColumn(Column column, EnhancedColumnStatistics statistics, long tableSize) {
        if (!statistics.isNullable()) {
            column.setNullable(false);
            statistics.setNullFraction(0.0);
        }
        double nullFraction = statistics.isNullable()
                ? sanitizeNullFraction(statistics.getNullFraction()) : 0.0;
        column.setNullPercentage(BigDecimal.valueOf(nullFraction));

        if (isAllNull(statistics, tableSize)) {
            column.setMin(-1L);
            column.setRange(-1L);
            // DECIMAL's setter derives 1/specialValue, so zero would divide by zero.
            if (column.getColumnType() == ruc.db.schema.ColumnType.DECIMAL) {
                if (column.getSpecialValue() <= 0L) {
                    column.setSpecialValue(1L);
                }
            } else {
                column.setSpecialValue(0L);
            }
            return true;
        }

        long distinct = effectiveDistinct(statistics, tableSize);
        switch (column.getColumnType()) {
            case INTEGER -> {
                String minText = findExtreme(statistics, true, true);
                String maxText = findExtreme(statistics, false, true);
                if (minText == null || maxText == null) {
                    return false;
                }
                long min = parseIntegerLike(minText);
                long max = parseIntegerLike(maxText);
                column.setMin(min);
                column.setRange(distinct);
                column.setSpecialValue(integerStep(min, max, distinct));
            }
            case VARCHAR -> {
                int avgLength = Math.max(1, statistics.getAvgWidth());
                int maxLength = inferMaxLength(statistics, avgLength);
                column.setAvgLength(avgLength);
                column.setMaxLength(maxLength);
                column.setMin(0L);
                column.setRange(distinct);
                // The legacy SQL path uses a random salt for StringTemplate generation.
                column.setSpecialValue(normalize(statistics.getColumnName()).hashCode());
            }
            case DECIMAL -> {
                String minText = findExtreme(statistics, true, true);
                String maxText = findExtreme(statistics, false, true);
                if (minText == null || maxText == null) {
                    return false;
                }
                BigDecimal minValue = new BigDecimal(minText.trim());
                BigDecimal maxValue = new BigDecimal(maxText.trim());
                long scaleFactor = column.getSpecialValue();
                if (scaleFactor <= 0) {
                    int scale = Math.max(minValue.scale(), maxValue.scale());
                    scaleFactor = BigInteger.TEN.pow(Math.min(scale, 18)).longValueExact();
                    column.setSpecialValue(Math.max(1L, scaleFactor));
                }
                column.setMin(minValue.multiply(BigDecimal.valueOf(scaleFactor)).longValue());
                column.setRange(maxValue.subtract(minValue)
                        .multiply(BigDecimal.valueOf(scaleFactor)).longValue() + 1L);
            }
            case DATE -> {
                String minText = findExtreme(statistics, true, false);
                String maxText = findExtreme(statistics, false, false);
                if (minText == null || maxText == null) {
                    return false;
                }
                long min = parseDate(minText).toEpochDay();
                long max = parseDate(maxText).toEpochDay();
                column.setMin(min);
                column.setRange(max - min + 1L);
                column.setSpecialValue(0L);
            }
            case DATETIME -> {
                String minText = findExtreme(statistics, true, false);
                String maxText = findExtreme(statistics, false, false);
                if (minText == null || maxText == null) {
                    return false;
                }
                long min = parseDateTime(minText);
                long max = parseDateTime(maxText);
                column.setMin(min);
                column.setRange(max - min + 1L);
                column.setSpecialValue(0L);
            }
            case BOOL -> {
                // BOOL is retained for compatibility even though current JDBC mappings normally
                // use INTEGER.  It has no range/cardinality model in the legacy SQL path.
                column.setMin(0L);
                column.setRange(Math.min(2L, distinct));
                column.setSpecialValue(1L);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private static boolean isAllNull(EnhancedColumnStatistics statistics, long tableSize) {
        return tableSize == 0L || sanitizeNullFraction(statistics.getNullFraction()) >= 1.0d;
    }

    private static double sanitizeNullFraction(double value) {
        if (!Double.isFinite(value)) {
            return 0.0d;
        }
        return Math.max(0.0d, Math.min(1.0d, value));
    }

    private static long effectiveDistinct(EnhancedColumnStatistics statistics, long tableSize) {
        double raw = statistics.getNdistinct();
        long distinct;
        if (Double.isFinite(raw) && raw < 0.0d) {
            distinct = Math.round(Math.abs(raw) * tableSize);
        } else if (Double.isFinite(raw)) {
            distinct = Math.round(raw);
        } else {
            distinct = 0L;
        }
        if (distinct <= 0L) {
            Set<String> samples = new LinkedHashSet<>();
            addValues(samples, statistics.getMostCommonValues());
            addValues(samples, statistics.getHistogramBounds());
            if (statistics.getMinValue() != null) samples.add(statistics.getMinValue());
            if (statistics.getMaxValue() != null) samples.add(statistics.getMaxValue());
            distinct = Math.max(1L, samples.size());
        }
        long nonNullRows = Math.round(tableSize * (1.0d - sanitizeNullFraction(statistics.getNullFraction())));
        return nonNullRows > 0L ? Math.max(1L, Math.min(distinct, nonNullRows)) : Math.max(1L, distinct);
    }

    private static void addValues(Set<String> target, List<String> values) {
        if (values != null) {
            values.stream().filter(value -> value != null && !value.isBlank()).forEach(target::add);
        }
    }

    private static long integerStep(long min, long max, long distinct) {
        BigInteger span = BigInteger.valueOf(max).subtract(BigInteger.valueOf(min)).add(BigInteger.ONE);
        if (span.signum() <= 0 || distinct <= 0L) {
            return 1L;
        }
        BigInteger step = span.divide(BigInteger.valueOf(distinct));
        if (step.signum() <= 0) {
            return 1L;
        }
        return step.min(BigInteger.valueOf(Long.MAX_VALUE)).longValue();
    }

    private static long parseIntegerLike(String value) {
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.equals("true") || normalized.equals("t")) return 1L;
        if (normalized.equals("false") || normalized.equals("f")) return 0L;
        return new BigDecimal(normalized).longValueExact();
    }

    private static int inferMaxLength(EnhancedColumnStatistics statistics, int avgLength) {
        String pattern = statistics.getDataPattern();
        if (pattern != null) {
            Matcher matcher = MAX_LENGTH_PATTERN.matcher(pattern);
            if (matcher.find()) {
                return Math.max(avgLength, Integer.parseInt(matcher.group(1)));
            }
        }
        int maxLength = 0;
        maxLength = maxLength(maxLength, statistics.getMostCommonValues());
        maxLength = maxLength(maxLength, statistics.getHistogramBounds());
        if (statistics.getMinValue() != null) maxLength = Math.max(maxLength, statistics.getMinValue().length());
        if (statistics.getMaxValue() != null) maxLength = Math.max(maxLength, statistics.getMaxValue().length());
        return Math.max(avgLength, maxLength);
    }

    private static int maxLength(int current, List<String> values) {
        if (values == null) return current;
        int result = current;
        for (String value : values) {
            if (value != null) result = Math.max(result, value.length());
        }
        return result;
    }

    private static String findExtreme(EnhancedColumnStatistics statistics, boolean minimum, boolean numeric) {
        String direct = minimum ? statistics.getMinValue() : statistics.getMaxValue();
        if (direct != null && !direct.isBlank()) {
            return direct;
        }
        List<String> candidates = new ArrayList<>();
        if (statistics.getMostCommonValues() != null) candidates.addAll(statistics.getMostCommonValues());
        if (statistics.getHistogramBounds() != null) candidates.addAll(statistics.getHistogramBounds());
        return candidates.stream()
                .filter(value -> value != null && !value.isBlank())
                .min((left, right) -> {
                    int comparison = numeric ? compareNumericLike(left, right) : left.compareTo(right);
                    return minimum ? comparison : -comparison;
                })
                .orElse(null);
    }

    private static int compareNumericLike(String left, String right) {
        try {
            return new BigDecimal(left.trim()).compareTo(new BigDecimal(right.trim()));
        } catch (NumberFormatException ignored) {
            return Long.compare(parseIntegerLike(left), parseIntegerLike(right));
        }
    }

    private static LocalDate parseDate(String value) {
        String normalized = value.trim();
        try {
            return LocalDate.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException ignored) {
            return parseLocalDateTime(normalized).toLocalDate();
        }
    }

    private static long parseDateTime(String value) {
        String normalized = value.trim().replace(' ', 'T');
        try {
            return Instant.parse(normalized).getEpochSecond();
        } catch (DateTimeParseException ignored) {
            // Continue with offset/local formats.
        }
        try {
            return OffsetDateTime.parse(normalized, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toEpochSecond();
        } catch (DateTimeParseException ignored) {
            return parseLocalDateTime(normalized).toEpochSecond(ZoneOffset.UTC);
        }
    }

    private static LocalDateTime parseLocalDateTime(String value) {
        String normalized = value.trim().replace(' ', 'T');
        try {
            return LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (DateTimeParseException ignored) {
            return LocalDate.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE).atStartOfDay();
        }
    }

    private static String normalize(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    record ApplicationSummary(List<String> appliedColumns,
                              List<String> missingColumns,
                              List<String> allNullColumns) {
    }

    private record TableStatistics(long tableSize,
                                   Map<String, EnhancedColumnStatistics> columns) {
    }
}
