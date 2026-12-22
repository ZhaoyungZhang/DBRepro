package ruc.db.utils;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

import ruc.db.LanguageManager;
import ruc.db.schema.ColumnManager;

/**
 * VarcharPatternManager
 *
 * 读取 distribution/varcharpatterns.json，用于识别和解析“varchar 特殊模式列”，例如：
 * - public.part.p_brand: MFGR#<num>
 *
 * 目前支持 type=prefix_int：
 * - prefix: 固定前缀
 * - number: {min,max}（可选，仅用于校验/生成时兜底）
 */
public final class VarcharPatternManager {
    private static final Logger logger = LoggerFactory.getLogger(VarcharPatternManager.class);
    private static final LanguageManager LM = LanguageManager.getInstance();

    private static final String DEFAULT_FILE_NAME = "varcharpatterns.json";
    private static final Pattern PREFIX_INT_PATTERN = Pattern.compile("^([^\\d]+)(\\d+)$");
    private static final int MIN_AUTO_DETECT_SAMPLES = 5;
    private static final double MIN_AUTO_DETECT_MATCH_RATIO = 0.95;

    // 缓存：columnName -> spec（显式 varcharpatterns.json 优先于自动推断）
    private static final Map<String, PrefixIntSpec> prefixIntSpecs = new ConcurrentHashMap<>();
    private static final Set<String> explicitSpecColumns = ConcurrentHashMap.newKeySet();
    private static volatile boolean loaded = false;
    /** 已成功解析的 varcharpatterns.json 所在目录（绝对路径），用于同目录跳过重载 */
    private static volatile String loadedDistributionDirAbs = null;

    private VarcharPatternManager() {}

    /**
     * 按当前运行目录加载：优先 {@code ColumnManager.resultDir/distribution/varcharpatterns.json}，
     * 若不存在再尝试 {@code user.dir/distribution/}（与 cdfConstraints 同级），避免后者覆盖前者。
     */
    public static void tryLoadForCurrentRun() {
        String base = ColumnManager.getInstance().getResultDirPath();
        if (base != null && !base.isBlank()) {
            File inResult = new File(new File(base, "distribution"), DEFAULT_FILE_NAME);
            if (inResult.isFile()) {
                tryLoadFromDistributionDir(inResult.getParentFile().getPath());
                return;
            }
        }
        File cwdFile = new File(new File(System.getProperty("user.dir"), "distribution"), DEFAULT_FILE_NAME);
        if (cwdFile.isFile()) {
            tryLoadFromDistributionDir(cwdFile.getParentFile().getPath());
        }
    }

    public static void tryLoadFromDistributionDir(String distributionDir) {
        if (distributionDir == null || distributionDir.isBlank()) return;

        File f = new File(distributionDir, DEFAULT_FILE_NAME);
        if (!f.isFile()) {
            return;
        }
        String absDir = f.getParentFile().getAbsolutePath();
        if (loaded && absDir.equals(loadedDistributionDirAbs)) {
            return;
        }
        prefixIntSpecs.clear();
        explicitSpecColumns.clear();
        loaded = false;
        loadedDistributionDirAbs = null;

        try {
            String json = CommonUtils.readFile(f.getAbsolutePath());
            Map<String, Object> root = CommonUtils.MAPPER.readValue(json, new TypeReference<>() {});
            Object patternsObj = root.get("patterns");
            if (!(patternsObj instanceof Map)) {
                loaded = true;
                loadedDistributionDirAbs = absDir;
                logger.warn(LM.formatBilingual("VarcharPatternsMissingPatterns", f.getAbsolutePath()));
                return;
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> patterns = (Map<String, Object>) patternsObj;
            for (Map.Entry<String, Object> e : patterns.entrySet()) {
                String column = e.getKey();
                if (!(e.getValue() instanceof Map)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> spec = (Map<String, Object>) e.getValue();
                String type = Objects.toString(spec.get("type"), "");
                if (!"prefix_int".equalsIgnoreCase(type)) continue;

                String prefix = Objects.toString(spec.get("prefix"), "");
                if (prefix.isBlank()) continue;

                Integer min = null, max = null;
                Object numObj = spec.get("number");
                if (numObj instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> num = (Map<String, Object>) numObj;
                    Object minObj = num.get("min");
                    Object maxObj = num.get("max");
                    if (minObj instanceof Number) min = ((Number) minObj).intValue();
                    if (maxObj instanceof Number) max = ((Number) maxObj).intValue();
                }
                PrefixIntSpec parsed = new PrefixIntSpec(prefix, min, max);

                // 可选读取：virtualStats（suffixColumn 的 mcv/histogram）
                Object vsObj = spec.get("virtualStats");
                if (vsObj instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> vs = (Map<String, Object>) vsObj;
                    Object suffixObj = vs.get("suffixColumn");
                    if (suffixObj instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> suffix = (Map<String, Object>) suffixObj;
                        // mcv.values / mcv.frequencies
                        Object mcvObj = suffix.get("mcv");
                        if (mcvObj instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> mcv = (Map<String, Object>) mcvObj;
                            Object valuesObj = mcv.get("values");
                            Object freqsObj = mcv.get("frequencies");
                            if (valuesObj instanceof List && freqsObj instanceof List) {
                                @SuppressWarnings("unchecked")
                                List<Object> vals = (List<Object>) valuesObj;
                                @SuppressWarnings("unchecked")
                                List<Object> freqs = (List<Object>) freqsObj;
                                List<Integer> mcvValues = new ArrayList<>();
                                List<Double> mcvFreqs = new ArrayList<>();
                                int n = Math.min(vals.size(), freqs.size());
                                for (int i = 0; i < n; i++) {
                                    try {
                                        mcvValues.add(Integer.parseInt(String.valueOf(vals.get(i)).trim()));
                                        mcvFreqs.add(Double.parseDouble(String.valueOf(freqs.get(i)).trim()));
                                    } catch (Exception ignore) {
                                        // skip bad entry
                                    }
                                }
                                if (!mcvValues.isEmpty()) {
                                    parsed.mcvValues = mcvValues;
                                    parsed.mcvFrequencies = mcvFreqs;
                                }
                            }
                        }
                        // histogram.bounds
                        Object histObj = suffix.get("histogram");
                        if (histObj instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> hist = (Map<String, Object>) histObj;
                            Object boundsObj = hist.get("bounds");
                            if (boundsObj instanceof List) {
                                @SuppressWarnings("unchecked")
                                List<Object> bs = (List<Object>) boundsObj;
                                List<Integer> bounds = new ArrayList<>();
                                for (Object b : bs) {
                                    try {
                                        bounds.add(Integer.parseInt(String.valueOf(b).trim()));
                                    } catch (Exception ignore) {
                                        // skip
                                    }
                                }
                                if (!bounds.isEmpty()) {
                                    parsed.histogramBounds = bounds;
                                }
                            }
                        }
                    }
                }

                prefixIntSpecs.put(column, parsed);
                explicitSpecColumns.add(column);
            }
            loaded = true;
            loadedDistributionDirAbs = absDir;
            logger.info(LM.formatBilingual("VarcharPatternsLoaded", prefixIntSpecs.size(), f.getAbsolutePath()));
        } catch (Exception ex) {
            loaded = true;
            loadedDistributionDirAbs = absDir;
            logger.warn(LM.formatBilingual("VarcharPatternsLoadFailed", f.getAbsolutePath(), ex.getMessage()));
        }
    }

    public static PrefixIntSpec getPrefixIntSpec(String canonicalColumnName) {
        if (canonicalColumnName == null) return null;
        return prefixIntSpecs.get(canonicalColumnName);
    }

    /**
     * 仅在该列没有显式 {@code varcharpatterns.json} 配置时注册自动推断的 spec。
     */
    public static void registerInferredPrefixIntSpecIfAbsent(String canonicalColumnName, PrefixIntSpec spec) {
        if (canonicalColumnName == null || canonicalColumnName.isBlank() || spec == null) {
            return;
        }
        if (explicitSpecColumns.contains(canonicalColumnName)) {
            return;
        }
        prefixIntSpecs.putIfAbsent(canonicalColumnName, spec);
    }

    /**
     * 清空缓存（主要用于单元测试隔离）。
     */
    public static void clearForTesting() {
        prefixIntSpecs.clear();
        explicitSpecColumns.clear();
        loaded = false;
        loadedDistributionDirAbs = null;
    }

    /**
     * 基于目录统计（MCV / Histogram Bounds）自动识别形如 {@code <fixed_prefix><digits>} 的字符串列，
     * 无需外部脚本或人工配置即可在 O(1) 时间内推断出 {@link PrefixIntSpec}。
     *
     * @return 若识别成功并注册则返回 spec，否则返回 null
     */
    public static PrefixIntSpec autoDetectAndRegisterPrefixInt(
            String canonicalColumnName,
            String dataType,
            List<String> mcvValues,
            List<Double> mcvFrequencies,
            List<String> histogramBounds,
            double nDistinct,
            long tableSize) {
        if (canonicalColumnName == null || canonicalColumnName.isBlank()) {
            return null;
        }
        if (explicitSpecColumns.contains(canonicalColumnName)) {
            return prefixIntSpecs.get(canonicalColumnName);
        }
        PrefixIntSpec existing = prefixIntSpecs.get(canonicalColumnName);
        if (existing != null) {
            return existing;
        }
        if (!isStringDataType(dataType)) {
            return null;
        }
        PrefixIntSpec inferred = inferPrefixIntSpec(mcvValues, mcvFrequencies, histogramBounds, nDistinct, tableSize);
        if (inferred != null) {
            registerInferredPrefixIntSpecIfAbsent(canonicalColumnName, inferred);
            logger.info("Auto-detected prefix_int pattern for {}: prefix='{}', range=[{}, {}], mcv={}, bounds={}, zeroPadded={}, width={}",
                    canonicalColumnName, inferred.prefix, inferred.min, inferred.max,
                    inferred.mcvValues != null ? inferred.mcvValues.size() : 0,
                    inferred.histogramBounds != null ? inferred.histogramBounds.size() : 0,
                    inferred.zeroPadded, inferred.suffixWidth);
        }
        return inferred;
    }

    static PrefixIntSpec inferPrefixIntSpec(
            List<String> mcvValues,
            List<Double> mcvFrequencies,
            List<String> histogramBounds,
            double nDistinct,
            long tableSize) {
        // 收集去重后的非空样本
        LinkedHashSet<String> distinctSamples = new LinkedHashSet<>();
        if (mcvValues != null) {
            for (String v : mcvValues) {
                if (v != null && !v.trim().isEmpty()) {
                    distinctSamples.add(v.trim());
                }
            }
        }
        if (histogramBounds != null) {
            for (String v : histogramBounds) {
                if (v != null && !v.trim().isEmpty()) {
                    distinctSamples.add(v.trim());
                }
            }
        }
        if (distinctSamples.size() < MIN_AUTO_DETECT_SAMPLES) {
            return null;
        }

        // 统计各 prefix 匹配计数；只接受所有匹配样本共享同一个非空 prefix 且占比 >= 95%
        String candidatePrefix = null;
        int matchedCount = 0;
        int minSuffix = Integer.MAX_VALUE;
        int maxSuffix = Integer.MIN_VALUE;
        int minDigitLen = Integer.MAX_VALUE;
        int maxDigitLen = 0;
        boolean hasLeadingZero = false;

        for (String sample : distinctSamples) {
            Matcher m = PREFIX_INT_PATTERN.matcher(sample);
            if (!m.matches()) {
                continue;
            }
            String prefix = m.group(1);
            String digits = m.group(2);
            if (prefix.isEmpty() || digits.length() > 9) {
                return null;
            }
            if (candidatePrefix == null) {
                candidatePrefix = prefix;
            } else if (!candidatePrefix.equals(prefix)) {
                return null;
            }
            int parsed;
            try {
                parsed = Integer.parseInt(digits);
            } catch (NumberFormatException e) {
                return null;
            }
            matchedCount++;
            minSuffix = Math.min(minSuffix, parsed);
            maxSuffix = Math.max(maxSuffix, parsed);
            minDigitLen = Math.min(minDigitLen, digits.length());
            maxDigitLen = Math.max(maxDigitLen, digits.length());
            if (digits.length() > 1 && digits.charAt(0) == '0') {
                hasLeadingZero = true;
            }
        }

        if (candidatePrefix == null || matchedCount < MIN_AUTO_DETECT_SAMPLES) {
            return null;
        }
        double matchRatio = (double) matchedCount / distinctSamples.size();
        if (matchRatio < MIN_AUTO_DETECT_MATCH_RATIO || maxSuffix <= minSuffix) {
            return null;
        }

        boolean zeroPadded = hasLeadingZero && (minDigitLen == maxDigitLen);
        int width = zeroPadded ? maxDigitLen : String.valueOf(maxSuffix).length();
        PrefixIntSpec spec = new PrefixIntSpec(candidatePrefix, minSuffix, maxSuffix, zeroPadded, width);

        // 填充虚拟 MCV 统计
        if (mcvValues != null && mcvFrequencies != null && !mcvValues.isEmpty()) {
            List<Integer> mVals = new ArrayList<>();
            List<Double> mFreqs = new ArrayList<>();
            int n = Math.min(mcvValues.size(), mcvFrequencies.size());
            for (int i = 0; i < n; i++) {
                Integer s = parsePrefixIntSuffix(mcvValues.get(i), spec);
                Double f = mcvFrequencies.get(i);
                if (s != null && f != null && Double.isFinite(f) && f >= 0.0) {
                    mVals.add(s);
                    mFreqs.add(f);
                }
            }
            if (!mVals.isEmpty()) {
                spec.mcvValues = mVals;
                spec.mcvFrequencies = mFreqs;
            }
        }

        // 填充虚拟 Histogram Bounds（排序去重；不足 2 点则构造均匀 100 bins）
        TreeSet<Integer> parsedBounds = new TreeSet<>();
        if (histogramBounds != null) {
            for (String b : histogramBounds) {
                Integer s = parsePrefixIntSuffix(b, spec);
                if (s != null) {
                    parsedBounds.add(s);
                }
            }
        }
        if (parsedBounds.size() >= 2) {
            spec.histogramBounds = new ArrayList<>(parsedBounds);
        } else {
            spec.histogramBounds = buildUniformBounds(minSuffix, maxSuffix, 100);
        }

        // 记录推断的 ndistinct（供需要时参考）
        if (Double.isFinite(nDistinct)) {
            if (nDistinct < 0 && tableSize > 0) {
                spec.ndistinct = Math.max(1.0, Math.abs(nDistinct) * tableSize);
            } else if (nDistinct > 0) {
                spec.ndistinct = nDistinct;
            }
        }
        return spec;
    }

    private static List<Integer> buildUniformBounds(int minV, int maxV, int bins) {
        List<Integer> result = new ArrayList<>(bins + 1);
        Integer last = null;
        for (int i = 0; i <= bins; i++) {
            int x = (int) Math.round(minV + (maxV - minV) * ((double) i / bins));
            if (last == null || x > last) {
                result.add(x);
                last = x;
            }
        }
        if (result.size() < 2) {
            result.clear();
            result.add(minV);
            result.add(maxV);
        }
        return result;
    }

    private static boolean isStringDataType(String dataType) {
        if (dataType == null || dataType.isBlank()) {
            return false;
        }
        String t = dataType.toLowerCase(java.util.Locale.ROOT);
        return t.contains("char") || t.contains("text") || t.contains("clob");
    }

    /**
     * 解析 prefix_int 的数值后缀。
     * - 支持值两侧空格
     * - 严格要求以 prefix 开头且后面为纯数字
     */
    public static Integer parsePrefixIntSuffix(String rawValue, PrefixIntSpec spec) {
        if (rawValue == null || spec == null) return null;
        String v = rawValue.trim();
        if (!v.startsWith(spec.prefix)) return null;
        String suffix = v.substring(spec.prefix.length()).trim();
        if (suffix.isEmpty()) return null;
        // 只允许数字
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        try {
            return Integer.parseInt(suffix);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static final class PrefixIntSpec {
        public final String prefix;
        public final Integer min;
        public final Integer max;
        // 来自 varcharpatterns.json 物化的虚拟子串列统计信息（可选）
        public List<Integer> mcvValues = null;        // 后缀 int 的 topK
        public List<Double> mcvFrequencies = null;    // 对应频率（占原表比例）
        public List<Integer> histogramBounds = null;  // 101 个 bounds（100 bins）
        public Double ndistinct = null;
        
        // 数字部分的格式化位数与是否前导零填充
        private int suffixWidth = -1;
        private boolean zeroPadded = true;

        private PrefixIntSpec(String prefix, Integer min, Integer max) {
            this(prefix, min, max, true, computeDefaultWidth(min, max));
        }

        private PrefixIntSpec(String prefix, Integer min, Integer max, boolean zeroPadded, int suffixWidth) {
            this.prefix = prefix;
            this.min = min;
            this.max = max;
            this.zeroPadded = zeroPadded;
            this.suffixWidth = suffixWidth > 0 ? suffixWidth : computeDefaultWidth(min, max);
        }

        private static int computeDefaultWidth(Integer min, Integer max) {
            if (min != null && max != null) {
                return Math.max(String.valueOf(min).length(), String.valueOf(max).length());
            } else if (max != null) {
                return String.valueOf(max).length();
            } else if (min != null) {
                return String.valueOf(min).length();
            }
            return 4;
        }
        
        /**
         * 格式化后缀数字（保留原统计中推断出的前导零填充规则）
         */
        public String formatSuffix(int suffix) {
            if (zeroPadded) {
                return String.format("%0" + suffixWidth + "d", suffix);
            }
            return Integer.toString(suffix);
        }
        
        /**
         * 将后缀数字格式化为完整值（prefix + 格式化后的后缀）
         */
        public String formatValue(int suffix) {
            return prefix + formatSuffix(suffix);
        }
    }
}


