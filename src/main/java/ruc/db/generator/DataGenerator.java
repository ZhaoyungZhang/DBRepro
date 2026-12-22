package ruc.db.generator;


import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;

import org.jgrapht.Graph;
import org.jgrapht.alg.connectivity.KosarajuStrongConnectivityInspector;
import org.jgrapht.graph.DefaultDirectedGraph;
import org.jgrapht.graph.DefaultEdge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import picocli.CommandLine;
import ruc.db.LanguageManager;
import ruc.db.generator.constraintchain.ConstraintChain;
import ruc.db.generator.constraintchain.ConstraintChainManager;
import ruc.db.generator.constraintchain.ConstraintChainNode;
import ruc.db.generator.constraintchain.agg.ConstraintChainAggregateNode;
import ruc.db.generator.constraintchain.filter.BoolExprNode;
import ruc.db.generator.constraintchain.filter.ConstraintChainFilterNode;
import ruc.db.generator.constraintchain.filter.LogicNode;
import ruc.db.generator.constraintchain.filter.Parameter;
import ruc.db.generator.constraintchain.filter.operation.MultiVarFilterOperation;
import ruc.db.generator.constraintchain.filter.operation.UniVarFilterOperation;
import ruc.db.generator.constraintchain.join.ConstraintChainFkJoinNode;
import ruc.db.generator.constraintchain.join.ConstraintChainPkJoinNode;
import ruc.db.generator.constraintchain.join.ConstraintNodeJoinType;
import ruc.db.generator.constraintchain.join.JoinConstraintJoinModel;
import ruc.db.generator.joininfo.JoinStatus;
import ruc.db.generator.joininfo.MergedRuleTable;
import ruc.db.generator.joininfo.RuleTable;
import ruc.db.generator.joininfo.RuleTableManager;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnManager;
import ruc.db.schema.ColumnType;
import ruc.db.schema.EnhancedColumnStatistics;
import ruc.db.schema.Table;
import ruc.db.schema.TableManager;
import ruc.db.utils.CommonUtils;
import ruc.db.utils.DataExportConstants;
import ruc.db.utils.exception.schema.CannotFindSchemaException;


@CommandLine.Command(name = "generate", description = "generate database according to gathered information",
        mixinStandardHelpOptions = true, sortOptions = false)
public class DataGenerator implements Callable<Integer> {
    private static final Logger logger = LoggerFactory.getLogger(DataGenerator.class);
    @CommandLine.Option(names = {"-c", "--config_path"}, required = true, description = "the config path for data generation")
    private String configPath;
    @CommandLine.Option(names = {"-o", "--output_path"}, description = "output path for data and join info")
    private String outputPath;
    @CommandLine.Option(names = {"-i", "--generator_id"}, description = "the id of current generator")
    private int generatorId;
    @CommandLine.Option(names = {"-n", "--num"}, description = "size of generators")
    private int generatorNum;
    @CommandLine.Option(names = {"-l", "--step_size"}, description = "the size of each batch", defaultValue = "7000000")
    private int stepSize;
    @CommandLine.Option(names = {"--close-topological"}, description = "close topological optimization", defaultValue = "false")
    private boolean closeTopologicalReduce;
    @CommandLine.Option(names = {"--expand-rule"}, description = "expand the status vector histogram", defaultValue = "false")
    private boolean expandRules;
    @CommandLine.Option(names = {"-sf", "--scale-factor"}, description = "the size of each batch", defaultValue = "1")
    private int scaleFactor;
    @CommandLine.Option(names = {"--statistics"}, description = "path to enhanced_column_statistics.json for statistics-based data generation")
    private String statisticsPath;
    @CommandLine.Option(names = {"--distribution-model"}, description = "distribution model for data generation: UNIFORM, NORMAL, EXPONENTIAL, GOLDEN_RATIO", defaultValue = "GOLDEN_RATIO")
    private String distributionModel;
    @CommandLine.Option(names = {"--cp-timeout-seconds"}, description = "CP-SAT solver timeout in seconds; overrides -Ddbrepro.cp.timeout.seconds and DBREPRO_CP_TIMEOUT_SECONDS for this generate run")
    private Double cpTimeoutSeconds;
    @CommandLine.Option(names = {"--status-vector-diagnostics"}, description = "print expensive status-vector distribution diagnostics during generate", defaultValue = "false")
    private boolean statusVectorDiagnostics;
    @CommandLine.Option(names = {"--filter-eval-diagnostics"}, description = "scan actual column values to print expensive filter match-rate diagnostics", defaultValue = "false")
    private boolean filterEvalDiagnostics;


    private Map<String, List<ConstraintChain>> schema2chains;
    private Map<String, Set<Integer>> referencedPhysicalPrimaryKeyTags = new HashMap<>();
    private Map<String, Set<Integer>> localJoinColumnTags = new HashMap<>();

    private DataWriter dataWriter;


    // batch生成的起始位置
    private long batchStart;

    // batch生成的大小
    private long batchSize;

    // 下一次batch需要推进的range
    private long stepRange;

    /** GENERIC join 本地列 -> 键频次，跨 batch 累加；每张表开始生成时 {@link #clearGenericJoinHistogramAccumulators()} */
    private final Map<String, Map<Long, Long>> genericJoinHistogramAccumulators = new HashMap<>();

    private final ResourceBundle rb = LanguageManager.getInstance().getRb();

    private static void clearGenericJoinHistogramAccumulators(Map<String, Map<Long, Long>> acc) {
        acc.clear();
    }

    static void configureCpTimeoutSeconds(Double timeoutSeconds) {
        if (timeoutSeconds == null) {
            return;
        }
        if (timeoutSeconds < 0) {
            throw new IllegalArgumentException("--cp-timeout-seconds must be >= 0");
        }
        System.setProperty(ConstructCpModel.CP_TIMEOUT_PROPERTY, Double.toString(timeoutSeconds));
    }

    static void configureFilterEvalDiagnostics(boolean enabled) {
        System.setProperty(Column.FILTER_EVAL_DIAGNOSTICS_PROPERTY, Boolean.toString(enabled));
    }

    private void registerSinglePhysicalPrimaryKeyRuleTable(String schemaName, String pkColumnName, int range) {
        Map<JoinStatus, Long> pkHistogram = new LinkedHashMap<>();
        boolean[] defaultStatus = defaultReferenceStatusForTags(referencedPhysicalPrimaryKeyTags.get(pkColumnName));
        pkHistogram.put(new JoinStatus(defaultStatus), (long) range);
        RuleTableManager.getInstance().addRuleTable(pkColumnName, pkHistogram, batchStart);
        logger.info("表 {} 单列物理主键 {} 注册默认 RuleTable status={}，本批 [{}-{})",
                schemaName, pkColumnName, Arrays.toString(defaultStatus), batchStart, batchStart + range);
    }

    static boolean[] defaultReferenceStatusForTags(Set<Integer> referencedTags) {
        if (referencedTags == null || referencedTags.isEmpty()) {
            return new boolean[]{true};
        }
        int maxTag = referencedTags.stream()
                .filter(Objects::nonNull)
                .mapToInt(Integer::intValue)
                .max()
                .orElse(0);
        if (maxTag < 0) {
            return new boolean[]{true};
        }
        boolean[] status = new boolean[maxTag + 1];
        for (Integer tag : referencedTags) {
            if (tag != null && tag >= 0) {
                status[tag] = true;
            }
        }
        return status;
    }

    static String formatPrimaryKeyOutput(String pkColumnName, Column pkColumn, long ordinal) {
        Long mapped = PkDomainMapper.mapOrdinal(pkColumnName, ordinal);
        if (mapped != null) {
            return Long.toString(mapped);
        }
        return PrimaryKeyValueFormatter.format(pkColumn, ordinal);
    }

    static String formatForeignKeyOutput(String localFkColumnName, long fkValue) {
        if (fkValue == Long.MIN_VALUE) {
            return "\\N";
        }
        String refColumnName = TableManager.getInstance().getRefKey(localFkColumnName);
        if (refColumnName == null) {
            refColumnName = LogicalJoinReferenceRegistry.getRefKey(localFkColumnName);
        }
        if (refColumnName == null) {
            return Long.toString(fkValue);
        }
        Column refColumn = ColumnManager.getInstance().getColumn(refColumnName);
        return formatPrimaryKeyOutput(refColumnName, refColumn, fkValue);
    }

    static String formatMaterializedLocalColumnOutput(String localColumnName, int rowIndex) {
        Column localColumn = ColumnManager.getInstance().getColumn(localColumnName);
        if (localColumn == null) {
            throw new IllegalStateException("Cannot find local column for materialized GENERIC FK output: " + localColumnName);
        }
        return localColumn.output(rowIndex);
    }

    private static void refreshGenericJoinWeightsAfterBatch(
            Map<String, Map<Long, Long>> acc,
            List<ConstraintChain> chainsForTable,
            Map<String, long[]> fkCol2Values) {
        boolean enabled = !"false".equalsIgnoreCase(System.getProperty("mirage.genericJoin.refreshHistogram", "true"));
        int maxBuckets = 32;
        try {
            maxBuckets = Integer.parseInt(System.getProperty("mirage.genericJoin.maxHistogramBuckets", "32"));
        } catch (NumberFormatException ignored) {
            maxBuckets = 32;
        }
        if (maxBuckets < 2) {
            return;
        }
        GenericJoinWeightRefresher.mergeBatchAndUpdateNodes(acc, chainsForTable, fkCol2Values, maxBuckets, enabled);
    }

    private static Map<String, List<ConstraintChain>> getSchema2Chains(Map<String, List<ConstraintChain>> query2chains) {
        Map<String, List<ConstraintChain>> schema2chains = new HashMap<>();
        for (List<ConstraintChain> chains : query2chains.values()) {
            for (ConstraintChain chain : chains) {
                if (!schema2chains.containsKey(chain.getTableName())) {
                    schema2chains.put(chain.getTableName(), new ArrayList<>());
                }
                schema2chains.get(chain.getTableName()).add(chain);
            }
        }
        return schema2chains;
    }

    static Map<String, Set<Integer>> collectReferencedPhysicalPrimaryKeyTags(Map<String, List<ConstraintChain>> query2chains) {
        Map<String, Set<Integer>> result = new HashMap<>();
        if (query2chains == null) {
            return result;
        }
        Map<String, Set<Integer>> localColumnToJoinTags = collectLocalJoinColumnTags(query2chains);
        for (List<ConstraintChain> chains : query2chains.values()) {
            for (ConstraintChain chain : chains) {
                for (ConstraintChainNode node : chain.getNodes()) {
                    if (!(node instanceof ConstraintChainFkJoinNode joinNode)) {
                        continue;
                    }
                    String refCol = joinNode.getRefCols();
                    if (refCol == null || !TableManager.getInstance().isPrimaryKey(refCol)) {
                        continue;
                    }
                    result.computeIfAbsent(refCol, ignored -> new HashSet<>()).add(joinNode.getPkTag());
                }
            }
        }
        for (Map.Entry<String, Set<Integer>> localAndTags : localColumnToJoinTags.entrySet()) {
            String physicalRefCol = TableManager.getInstance().getRefKey(localAndTags.getKey());
            if (physicalRefCol != null && TableManager.getInstance().isPrimaryKey(physicalRefCol)) {
                result.computeIfAbsent(physicalRefCol, ignored -> new HashSet<>()).addAll(localAndTags.getValue());
            }
            String logicalRefCol = LogicalJoinReferenceRegistry.getRefKey(localAndTags.getKey());
            if (logicalRefCol != null && TableManager.getInstance().isPrimaryKey(logicalRefCol)) {
                result.computeIfAbsent(logicalRefCol, ignored -> new HashSet<>()).addAll(localAndTags.getValue());
            }
        }
        return result;
    }

    static Map<String, Set<Integer>> collectLocalJoinColumnTags(Map<String, List<ConstraintChain>> query2chains) {
        Map<String, Set<Integer>> result = new HashMap<>();
        if (query2chains == null) {
            return result;
        }
        for (List<ConstraintChain> chains : query2chains.values()) {
            for (ConstraintChain chain : chains) {
                for (ConstraintChainNode node : chain.getNodes()) {
                    if (node instanceof ConstraintChainFkJoinNode joinNode && joinNode.getLocalCols() != null) {
                        result.computeIfAbsent(joinNode.getLocalCols(), ignored -> new HashSet<>()).add(joinNode.getPkTag());
                    }
                }
            }
        }
        return result;
    }

    /**
     * 从constraint chains中提取所有查询涉及的列
     */
    private static Set<String> extractQueryInvolvedColumns(Map<String, List<ConstraintChain>> query2chains) {
        Set<String> involvedColumns = new HashSet<>();

        for (List<ConstraintChain> chains : query2chains.values()) {
            for (ConstraintChain chain : chains) {
                // 添加表名到列名的前缀
                String tablePrefix = chain.getTableName() + ".";

                // 从filter nodes中提取列
                for (ConstraintChainNode node : chain.getNodes()) {
                    if (node instanceof ConstraintChainFilterNode filterNode) {
                        for (String column : filterNode.getColumns()) {
                            if (!column.contains(".")) {
                                // 如果列名不包含表前缀，添加上
                                involvedColumns.add(tablePrefix + column);
                            } else {
                                involvedColumns.add(column);
                            }
                        }
                    }
                }

                // 从join nodes中提取列
                for (ConstraintChainNode node : chain.getNodes()) {
                    if (node instanceof ConstraintChainFkJoinNode joinNode) {
                        // 添加本地列（外键列 / generic join key）
                        String localCol = joinNode.getLocalCols();
                        involvedColumns.add(localCol.contains(".") ? localCol : tablePrefix + localCol);
                        // 添加引用列（主键列 / generic referenced key）
                        if (joinNode.getRefCols() != null) {
                            involvedColumns.add(joinNode.getRefCols());
                        }
                    }
                }
            }
        }

        return involvedColumns;
    }

    /**
     * 当前表在约束链过滤条件中出现的规范列名（仅 Filter 节点），用于 prepareTupleData 与主键段写出。
     */
    private static Set<String> collectFilterCanonicalColumnsForTable(String schemaName, List<ConstraintChain> chains) {
        Set<String> out = new HashSet<>();
        if (chains == null) {
            return out;
        }
        String prefix = schemaName + ".";
        for (ConstraintChain chain : chains) {
            if (!schemaName.equals(chain.getTableName())) {
                continue;
            }
            String tablePrefix = chain.getTableName() + ".";
            for (ConstraintChainNode node : chain.getNodes()) {
                if (node instanceof ConstraintChainFilterNode filterNode) {
                    for (String column : filterNode.getColumns()) {
                        String canonical = column.contains(".") ? column : tablePrefix + column;
                        if (canonical.startsWith(prefix)) {
                            out.add(canonical);
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * 当前表在查询约束中出现的规范列名。用于主键策略判断与额外 prepare：
     * filter 是硬选择率约束，JOIN/groupKey 是计划关键分布约束。
     */
    private static Set<String> collectPlanCriticalCanonicalColumnsForTable(String schemaName, List<ConstraintChain> chains) {
        Set<String> out = collectFilterCanonicalColumnsForTable(schemaName, chains);
        if (chains == null) {
            return out;
        }
        String prefix = schemaName + ".";
        for (ConstraintChain chain : chains) {
            String tablePrefix = chain.getTableName() + ".";
            for (ConstraintChainNode node : chain.getNodes()) {
                if (node instanceof ConstraintChainFkJoinNode fkNode) {
                    addIfBelongsToTable(out, prefix, tablePrefix, fkNode.getLocalCols());
                    addIfBelongsToTable(out, prefix, tablePrefix, fkNode.getRefCols());
                } else if (node instanceof ConstraintChainAggregateNode aggregateNode
                        && aggregateNode.getGroupKey() != null) {
                    for (String groupKey : aggregateNode.getGroupKey()) {
                        addIfBelongsToTable(out, prefix, tablePrefix, groupKey);
                    }
                }
            }
        }
        return out;
    }

    private static void addIfBelongsToTable(Set<String> out, String tablePrefix, String fallbackPrefix, String column) {
        if (column == null || column.isBlank()) {
            return;
        }
        String canonical = column.contains(".") ? column : fallbackPrefix + column;
        if (canonical.startsWith(tablePrefix)) {
            out.add(canonical);
        }
    }

    private static void registerLogicalGenericJoinReferences(Map<String, List<ConstraintChain>> query2chains) {
        LogicalJoinReferenceRegistry.clear();
        int registered = 0;
        for (List<ConstraintChain> chains : query2chains.values()) {
            for (ConstraintChain chain : chains) {
                for (ConstraintChainNode node : chain.getNodes()) {
                    if (!(node instanceof ConstraintChainFkJoinNode fkNode)) {
                        continue;
                    }
                    if (fkNode.requiresPhysicalForeignKeyGeneration()) {
                        continue;
                    }
                    String refTable = LogicalJoinReferenceRegistry.canonicalTableName(fkNode.getRefCols());
                    ConstraintChain refChain = chains.stream()
                            .filter(candidate -> refTable != null && refTable.equals(candidate.getTableName()))
                            .findFirst()
                            .orElse(null);
                    LogicalJoinReferenceRegistry.register(
                            fkNode.getLocalCols(), fkNode.getRefCols(), fkNode.getPkTag(), refChain);
                    registered++;
                }
            }
        }
        if (registered > 0) {
            logger.info("已注册 {} 条 GENERIC 逻辑JOIN引用（不写入 schema foreignKeys）", registered);
        }
    }

    private static Set<String> collectGenericJoinLocalColumnsForTable(String schemaName, List<ConstraintChain> chains) {
        Set<String> out = new HashSet<>();
        if (chains == null) {
            return out;
        }
        String prefix = schemaName + ".";
        for (ConstraintChain chain : chains) {
            for (ConstraintChainNode node : chain.getNodes()) {
                if (node instanceof ConstraintChainFkJoinNode fkNode && !fkNode.requiresPhysicalForeignKeyGeneration()) {
                    String local = fkNode.getLocalCols();
                    if (local != null && local.startsWith(prefix)) {
                        out.add(local);
                    }
                }
            }
        }
        return out;
    }

    private static String safeColumnOutput(String canonicalName, int rowId) {
        Column c = ColumnManager.getInstance().getColumn(canonicalName);
        if (c == null) {
            return "\\N";
        }
        return c.output(rowId);
    }

    private void init() throws IOException {
        configureCpTimeoutSeconds(cpTimeoutSeconds);
        configureFilterEvalDiagnostics(filterEvalDiagnostics);
        // 设置分布模型系统属性
        System.setProperty("mirage.distribution.model", distributionModel);
        logger.info("设置数据生成分布模型: {}", distributionModel);
        logger.info("数据导出字段分隔符: '{}'（varchar 列会去除该字符）", DataExportConstants.FIELD_DELIMITER);

        //载入schema配置文件
        TableManager.getInstance().setResultDir(configPath);
        TableManager.getInstance().loadSchemaInfo();
        //载入分布配置文件
        ColumnManager.getInstance().setResultDir(configPath);
        ColumnManager.getInstance().loadColumnMetaData();
        ColumnManager.getInstance().loadColumnDistribution();
        //载入约束链，并进行transform（需要先加载来确定查询涉及的列）
        ConstraintChainManager.getInstance().setResultDir(configPath);
        Map<String, List<ConstraintChain>> query2chains = ConstraintChainManager.loadConstrainChainResult(configPath);
        ConstraintChainManager.getInstance().cleanConstrainChains(query2chains);
        registerLogicalGenericJoinReferences(query2chains);
        localJoinColumnTags = collectLocalJoinColumnTags(query2chains);
        referencedPhysicalPrimaryKeyTags = collectReferencedPhysicalPrimaryKeyTags(query2chains);
        logger.info("收集到 {} 个被 JOIN 引用的物理主键 tag 映射", referencedPhysicalPrimaryKeyTags.size());

        // 如果提供了统计信息路径，加载统计信息并构建 CDF
        if (statisticsPath != null && !statisticsPath.isEmpty()) {
            logger.info("使用统计信息文件: {}", statisticsPath);

            // 提取查询涉及的所有列（仅用于诊断日志）
            Set<String> involvedColumns = extractQueryInvolvedColumns(query2chains);
            logger.info("查询涉及的列数量: {}", involvedColumns.size());
            
            // ★★★ 诊断：打印partsupp表相关的约束链信息 ★★★
            for (List<ConstraintChain> chains : query2chains.values()) {
                for (ConstraintChain chain : chains) {
                    if (chain.getTableName().equals("public.partsupp")) {
                        logger.info("🔍 partsupp约束链诊断 - Chain[{}]: 节点数={}, 节点类型: {}", 
                            chain.getChainIndex(), chain.getNodes().size(),
                            chain.getNodes().stream()
                                .map(node -> node.getClass().getSimpleName())
                                .collect(java.util.stream.Collectors.joining(", ")));
                        // 检查filter节点
                        List<ConstraintChainFilterNode> filterNodes = chain.getNodes().stream()
                            .filter(node -> node instanceof ConstraintChainFilterNode)
                            .map(node -> (ConstraintChainFilterNode) node)
                            .toList();
                        if (filterNodes.isEmpty()) {
                            logger.warn("⚠️ partsupp Chain[{}] 没有Filter节点！", chain.getChainIndex());
                        } else {
                            for (ConstraintChainFilterNode filterNode : filterNodes) {
                                List<String> columns = filterNode.getColumns();
                                logger.info("  Filter节点列: {}", columns);
                                for (String col : columns) {
                                    String fullColName = col.contains(".") ? col : chain.getTableName() + "." + col;
                                    boolean inInvolved = involvedColumns.contains(fullColName);
                                    logger.info("    列 {} 是否在involvedColumns中: {}", fullColName, inInvolved);
                                }
                            }
                        }
                    }
                }
            }

            try {
                ColumnManager.getInstance().loadStatisticsAndBuildCDF(statisticsPath, true);
            } catch (IOException e) {
                logger.error("加载统计信息失败: {}", e.getMessage(), e);
                throw new RuntimeException("Failed to load statistics from: " + statisticsPath, e);
            }
            // 注意：dataIndex2ActualValue映射已经从 cdfMapping.json 在 loadColumnDistribution() 中加载
            // amendParameters() 会跳过CDF列，不会修改dataIndex，所以映射可以正常使用
        }

        // ★★★ 修复：重新调用amendParameters来设置dataValue ★★★
        // 因为约束链是从JSON加载的，dataValue没有被序列化，需要重新计算
        logger.info("重新计算参数的实际值...");
        for (List<ConstraintChain> chains : query2chains.values()) {
            for (ConstraintChain chain : chains) {
                for (ConstraintChainNode node : chain.getNodes()) {
                    if (node instanceof ConstraintChainFilterNode filterNode) {
                        // 递归查找所有的UniVarFilterOperation
                        findAndAmendUniVarFilters(filterNode.getRoot());
                    }
                }
            }
        }

        schema2chains = getSchema2Chains(query2chains);
        // 删除上次生成的数据
        File dataDir = new File(outputPath);
        if (dataDir.isDirectory() && dataDir.listFiles() != null) {
            Arrays.stream(Objects.requireNonNull(dataDir.listFiles()))
                    .filter(File::delete)
                    .forEach(file -> logger.info(rb.getString("deleteOldData"), file.getName()));
        }
        // 初始化数据生成器
        dataWriter = new DataWriter(outputPath, generatorId);

        stepRange = (long) stepSize * (generatorNum - 1);
    }

    static boolean canGenerateJoinKey(ConstraintChainFkJoinNode fkJoinNode) {
        if (fkJoinNode.requiresPhysicalForeignKeyGeneration()) {
            return true;
        }
        String refCol = LogicalJoinReferenceRegistry.getRefKey(fkJoinNode.getLocalCols());
        return refCol != null && RuleTableManager.getInstance().hasRuleTable(refCol);
    }

    private List<List<String>> classifyFkDependency(List<ConstraintChain> haveFkConstrainChains) {
        Graph<String, DefaultEdge> graph = new DefaultDirectedGraph<>(DefaultEdge.class);
        HashSet<String> allFkCols = new HashSet<>();
        for (ConstraintChain haveFkConstrainChain : haveFkConstrainChains) {
            for (ConstraintChainFkJoinNode fkJoinNode : haveFkConstrainChain.getFkNodes()) {
                if (canGenerateJoinKey(fkJoinNode)) {
                    allFkCols.add(fkJoinNode.getLocalCols());
                }
            }
        }
        if (allFkCols.isEmpty()) {
            return Collections.emptyList();
        }
        if (closeTopologicalReduce) {
            return Collections.singletonList(new ArrayList<>(allFkCols));
        }
        for (String fkCol : allFkCols) {
            graph.addVertex(fkCol);
        }
        for (ConstraintChain haveFkConstrainChain : haveFkConstrainChains) {
            List<ConstraintChainFkJoinNode> fkJoinNodes = haveFkConstrainChain.getFkNodes().stream()
                    .filter(DataGenerator::canGenerateJoinKey)
                    .toList();
            if (fkJoinNodes.isEmpty()) {
                continue;
            }
            String lastColName = fkJoinNodes.getFirst().getLocalCols();
            for (int i = 1; i < fkJoinNodes.size(); i++) {
                String currentColName = fkJoinNodes.get(i).getLocalCols();
                graph.addEdge(lastColName, currentColName);
                lastColName = currentColName;
            }
        }
        List<Set<String>> fkSets = new KosarajuStrongConnectivityInspector<>(graph).stronglyConnectedSets();
        return fkSets.stream().map(fkSet -> fkSet.stream().toList()).toList();
    }

    private void computeStepRange(long tableSize) {
        if ((long) stepSize * generatorNum > tableSize) {
            batchSize = tableSize / generatorNum;
        } else {
            batchSize = stepSize;
        }
        batchStart = batchSize * generatorId;
    }


    private boolean[][] generateStatusViewOfEachRow(List<ConstraintChain> constraintChains, int range) {
        // 计算外键的filter status
        boolean[][] statusVectorOfEachRow = new boolean[range][constraintChains.size()];
        constraintChains.stream().parallel().forEach(chain -> {
            boolean[] statusVector = chain.evaluateFilterStatus(range);
            int chainIndex = chain.getChainIndex();
            // 确保使用range而不是statusVector.length，因为evaluateFilterStatus已经调整了数组长度
            int actualLength = Math.min(statusVector.length, range);
            for (int rowId = 0; rowId < actualLength; rowId++) {
                statusVectorOfEachRow[rowId][chainIndex] = statusVector[rowId];
            }
            // 如果statusVector.length < range，剩余位置保持false（默认值）
            // 如果statusVector.length > range，evaluateFilterStatus应该已经截断了
        });
        return statusVectorOfEachRow;
    }

    private void enforceSingleColumnAggregateGroupKeyDistinctness(String schemaName, List<ConstraintChain> allChains,
                                                                  boolean[][] statusVectorOfEachRow, int range) {
        if (schemaName == null || allChains == null || statusVectorOfEachRow == null || range <= 0) {
            return;
        }
        String tablePrefix = schemaName + ".";
        for (ConstraintChain chain : allChains) {
            if (chain == null || !schemaName.equals(chain.getTableName())) {
                continue;
            }
            int chainIndex = chain.getChainIndex();
            if (chainIndex < 0) {
                continue;
            }
            for (ConstraintChainNode node : chain.getNodes()) {
                if (!(node instanceof ConstraintChainAggregateNode aggregateNode)
                        || !aggregateNode.isSingleGroupKeyDistinctConstraint()) {
                    continue;
                }
                String groupKey = normalizeAggregateGroupKey(aggregateNode.getGroupKey().get(0));
                if (groupKey == null || !groupKey.startsWith(tablePrefix)) {
                    continue;
                }
                if (TableManager.getInstance().isPrimaryKey(groupKey)
                        || TableManager.getInstance().isForeignKey(groupKey)) {
                    continue;
                }
                Column groupColumn = ColumnManager.getInstance().getColumn(groupKey);
                if (groupColumn == null) {
                    logger.warn("AGG groupKey {} 无法应用distinct约束：ColumnManager中不存在该列", groupKey);
                    continue;
                }
                boolean[] matched = new boolean[range];
                long filterRows = 0L;
                for (int rowId = 0; rowId < range; rowId++) {
                    boolean isMatched = chainIndex < statusVectorOfEachRow[rowId].length
                            && statusVectorOfEachRow[rowId][chainIndex];
                    matched[rowId] = isMatched;
                    if (isMatched) {
                        filterRows++;
                    }
                }
                long targetDistinct = aggregateNode.computeDistinctTargetForCp(filterRows);
                if (filterRows == 0L || targetDistinct <= 0L) {
                    logger.info("AGG groupKey {} 跳过distinct约束：filterRows={}, targetDistinct={}",
                            groupKey, filterRows, targetDistinct);
                    continue;
                }
                if (targetDistinct > filterRows) {
                    targetDistinct = filterRows;
                }
                Object[] actual = prepareAggregateOverrideValues(groupKey, range);
                boolean filteredInChain = chainFiltersColumn(chain, groupKey);
                AggDistinctApplyResult res = applySingleGroupKeyDistinctPreservingValues(
                        groupColumn, actual, matched, targetDistinct, filteredInChain, batchStart);
                if (res.modified) {
                    groupColumn.setColumnActualData(actual);
                    logger.info("AGG groupKey {} 已应用保值单列distinct约束：filterRows={}, targetDistinct={}, prevDistinct={}, actualMatchedDistinct={}, inputRows={}, outputRows={}",
                            groupKey, filterRows, targetDistinct, res.prevDistinct, res.finalDistinct,
                            aggregateNode.getInputRows(), aggregateNode.getOutputRows());
                } else {
                    logger.info("AGG groupKey {} 已自然满足或保留原值（跳过覆盖）：filterRows={}, targetDistinct={}, currentDistinct={}, filteredInChain={}",
                            groupKey, filterRows, targetDistinct, res.prevDistinct, filteredInChain);
                }
            }
        }
    }

    static final class AggDistinctApplyResult {
        final boolean modified;
        final int prevDistinct;
        final int finalDistinct;

        AggDistinctApplyResult(boolean modified, int prevDistinct, int finalDistinct) {
            this.modified = modified;
            this.prevDistinct = prevDistinct;
            this.finalDistinct = finalDistinct;
        }
    }

    static AggDistinctApplyResult applySingleGroupKeyDistinctPreservingValues(
            Column groupColumn, Object[] actual, boolean[] matched, long targetDistinct,
            boolean filteredInChain, long batchStart) {
        if (groupColumn == null || actual == null || matched == null || targetDistinct <= 0L) {
            return new AggDistinctApplyResult(false, 0, 0);
        }
        int n = Math.min(actual.length, matched.length);
        Map<Object, Integer> matchedCounts = new LinkedHashMap<>();
        int matchedRows = 0;
        for (int rowId = 0; rowId < n; rowId++) {
            if (!matched[rowId]) {
                continue;
            }
            matchedRows++;
            if (actual[rowId] != null) {
                matchedCounts.merge(actual[rowId], 1, Integer::sum);
            }
        }
        int currentDistinct = matchedCounts.size();
        if (matchedRows == 0) {
            return new AggDistinctApplyResult(false, 0, 0);
        }
        int target = (int) Math.min(targetDistinct, matchedRows);
        long tolerance = target >= 10 ? Math.max(1L, Math.round(target * 0.02)) : 0L;
        if (currentDistinct == target || (tolerance > 0 && Math.abs(currentDistinct - target) <= tolerance)) {
            return new AggDistinctApplyResult(false, currentDistinct, currentDistinct);
        }

        if (currentDistinct > target) {
            List<Map.Entry<Object, Integer>> sorted = new ArrayList<>(matchedCounts.entrySet());
            sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            Set<Object> kept = new HashSet<>(Math.max(16, target * 2));
            List<Object> keptList = new ArrayList<>(target);
            for (int i = 0; i < target && i < sorted.size(); i++) {
                Object val = sorted.get(i).getKey();
                kept.add(val);
                keptList.add(val);
            }
            int rr = 0;
            boolean modified = false;
            for (int rowId = 0; rowId < n; rowId++) {
                if (!matched[rowId]) {
                    continue;
                }
                if (actual[rowId] == null || !kept.contains(actual[rowId])) {
                    actual[rowId] = keptList.get(rr % keptList.size());
                    rr++;
                    modified = true;
                }
            }
            return new AggDistinctApplyResult(modified, currentDistinct, keptList.size());
        }

        // currentDistinct < target
        if (filteredInChain) {
            return new AggDistinctApplyResult(false, currentDistinct, currentDistinct);
        }

        List<Object> pool = new ArrayList<>(matchedCounts.keySet());
        Set<Object> poolSet = new HashSet<>(pool);
        // 1. Existing non-null values from unmatched rows
        for (int rowId = 0; rowId < n && pool.size() < target; rowId++) {
            if (!matched[rowId] && actual[rowId] != null && poolSet.add(actual[rowId])) {
                pool.add(actual[rowId]);
            }
        }
        // 2. Column statistics MCVs & histogram bounds (never invent numeric ordinals for strings/dates)
        EnhancedColumnStatistics stats = groupColumn.getStatistics();
        if (stats != null) {
            if (stats.getMostCommonValues() != null) {
                for (String mcv : stats.getMostCommonValues()) {
                    if (pool.size() >= target) {
                        break;
                    }
                    if (mcv != null && poolSet.add(mcv)) {
                        pool.add(mcv);
                    }
                }
            }
            if (stats.getHistogramBounds() != null) {
                for (String b : stats.getHistogramBounds()) {
                    if (pool.size() >= target) {
                        break;
                    }
                    if (b != null && poolSet.add(b)) {
                        pool.add(b);
                    }
                }
            }
        }
        // 3. Supplement with formatted ordinals for numeric columns, or when no column statistics exist (non-stats mode)
        ColumnType colType = groupColumn.getColumnType();
        boolean isNumeric = colType == ColumnType.INTEGER || colType == ColumnType.DECIMAL;
        if (isNumeric || stats == null) {
            long seq = 0L;
            while (pool.size() < target) {
                String candidate = PrimaryKeyValueFormatter.format(groupColumn, batchStart + seq++);
                if (poolSet.add(candidate)) {
                    pool.add(candidate);
                }
            }
        }
        if (pool.size() <= currentDistinct) {
            return new AggDistinctApplyResult(false, currentDistinct, currentDistinct);
        }

        // Assign pool values across matched rows while keeping at least one occurrence of each existing value
        Map<Object, Integer> assignedCounts = new HashMap<>();
        int nextNewIdx = currentDistinct;
        boolean modified = false;
        for (int rowId = 0; rowId < n && nextNewIdx < pool.size(); rowId++) {
            if (!matched[rowId]) {
                continue;
            }
            Object cur = actual[rowId];
            int count = cur == null ? 0 : matchedCounts.getOrDefault(cur, 0);
            int used = cur == null ? 0 : assignedCounts.getOrDefault(cur, 0);
            if (cur == null || count > 1) {
                if (cur != null) {
                    matchedCounts.put(cur, count - 1);
                }
                Object replacement = pool.get(nextNewIdx++);
                actual[rowId] = replacement;
                assignedCounts.merge(replacement, 1, Integer::sum);
                modified = true;
            } else {
                assignedCounts.put(cur, used + 1);
            }
        }
        return new AggDistinctApplyResult(modified, currentDistinct, pool.size());
    }

    private static boolean chainFiltersColumn(ConstraintChain chain, String canonicalColumnName) {
        if (chain == null || canonicalColumnName == null) {
            return false;
        }
        for (ConstraintChainNode node : chain.getNodes()) {
            if (node instanceof ConstraintChainFilterNode filterNode) {
                List<String> cols = filterNode.getColumns();
                if (cols != null) {
                    for (String col : cols) {
                        if (canonicalColumnName.equals(col)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static String normalizeAggregateGroupKey(String groupKey) {
        if (groupKey == null) {
            return null;
        }
        String normalized = groupKey.trim();
        while (normalized.startsWith("(") && normalized.contains(")::")) {
            int castIndex = normalized.lastIndexOf(")::");
            if (castIndex <= 0) {
                break;
            }
            normalized = normalized.substring(1, castIndex).trim();
        }
        int castIndex = normalized.indexOf("::");
        if (castIndex >= 0) {
            normalized = normalized.substring(0, castIndex).trim();
        }
        while (normalized.startsWith("(") && normalized.endsWith(")") && normalized.length() > 2) {
            normalized = normalized.substring(1, normalized.length() - 1).trim();
        }
        return normalized;
    }

    private static Object[] prepareAggregateOverrideValues(String groupKey, int range) {
        Column column = ColumnManager.getInstance().getColumn(groupKey);
        Object[] current = column == null ? null : column.getColumnActualData();
        Object[] actual = new Object[range];
        if (current != null) {
            System.arraycopy(current, 0, actual, 0, Math.min(current.length, range));
        }
        for (int rowId = 0; rowId < range; rowId++) {
            if (actual[rowId] == null) {
                String output = safeColumnOutput(groupKey, rowId);
                actual[rowId] = isNullOutput(output) ? null : output;
            }
        }
        return actual;
    }

    private void registerGenericReferenceRuleTables(String schemaName, List<ConstraintChain> allChains,
                                                    boolean[][] statusVectorOfEachRow, int range) {
        List<LogicalJoinReferenceRegistry.Reference> references =
                LogicalJoinReferenceRegistry.getReferencesForTable(schemaName);
        if (references.isEmpty()) {
            return;
        }
        Map<String, List<LogicalJoinReferenceRegistry.Reference>> refCol2Refs = new LinkedHashMap<>();
        for (LogicalJoinReferenceRegistry.Reference ref : references) {
            refCol2Refs.computeIfAbsent(ref.refCol(), k -> new ArrayList<>()).add(ref);
        }
        for (Map.Entry<String, List<LogicalJoinReferenceRegistry.Reference>> entry : refCol2Refs.entrySet()) {
            String refCol = entry.getKey();
            List<LogicalJoinReferenceRegistry.Reference> refs = entry.getValue();
            refs.sort((a, b) -> Integer.compare(a.joinTag(), b.joinTag()));
            int statusLength = computeGenericReferenceStatusLength(refs);

            JoinStatus[] statuses = new JoinStatus[range];
            Map<JoinStatus, Long> histogram = new LinkedHashMap<>();
            for (int rowId = 0; rowId < range; rowId++) {
                boolean[] bits = new boolean[statusLength];
                Arrays.fill(bits, true);
                for (LogicalJoinReferenceRegistry.Reference ref : refs) {
                    int tag = ref.joinTag();
                    if (tag < 0 || tag >= bits.length) {
                        continue;
                    }
                    ConstraintChain refChain = ref.refChain();
                    if (refChain == null || allChains == null || !allChains.contains(refChain)) {
                        bits[tag] = true;
                        continue;
                    }
                    int chainIndex = refChain.getChainIndex();
                    bits[tag] = chainIndex >= 0 && chainIndex < statusVectorOfEachRow[rowId].length
                            && statusVectorOfEachRow[rowId][chainIndex];
                }
                JoinStatus status = new JoinStatus(bits);
                statuses[rowId] = status;
                histogram.merge(status, 1L, Long::sum);
            }

            RuleTableManager.getInstance().addRuleTable(refCol, histogram, batchStart);
            logger.info("GENERIC逻辑参照列 {} 注册RuleTable完成: tags={}, histogram={}（先注册状态，待主键/tuple定型后再保存最终 witness rows）",
                    refCol, refs.stream().map(LogicalJoinReferenceRegistry.Reference::joinTag).toList(), histogram);
        }
    }

    private void finalizeGenericReferenceSnapshots(String schemaName, List<ConstraintChain> allChains,
                                                   boolean[][] statusVectorOfEachRow, int range,
                                                   Map<String, Object[]> finalizedPrimaryKeyOutputs) {
        List<LogicalJoinReferenceRegistry.Reference> references =
                LogicalJoinReferenceRegistry.getReferencesForTable(schemaName);
        if (references.isEmpty()) {
            return;
        }
        Map<String, List<LogicalJoinReferenceRegistry.Reference>> refCol2Refs = new LinkedHashMap<>();
        for (LogicalJoinReferenceRegistry.Reference ref : references) {
            refCol2Refs.computeIfAbsent(ref.refCol(), k -> new ArrayList<>()).add(ref);
        }
        for (Map.Entry<String, List<LogicalJoinReferenceRegistry.Reference>> entry : refCol2Refs.entrySet()) {
            String refCol = entry.getKey();
            List<LogicalJoinReferenceRegistry.Reference> refs = entry.getValue();
            refs.sort((a, b) -> Integer.compare(a.joinTag(), b.joinTag()));
            int statusLength = computeGenericReferenceStatusLength(refs);

            JoinStatus[] statuses = new JoinStatus[range];
            Map<JoinStatus, Long> histogram = new LinkedHashMap<>();
            for (int rowId = 0; rowId < range; rowId++) {
                boolean[] bits = new boolean[statusLength];
                Arrays.fill(bits, true);
                for (LogicalJoinReferenceRegistry.Reference ref : refs) {
                    int tag = ref.joinTag();
                    if (tag < 0 || tag >= bits.length) {
                        continue;
                    }
                    ConstraintChain refChain = ref.refChain();
                    if (refChain == null || allChains == null || !allChains.contains(refChain)) {
                        bits[tag] = true;
                        continue;
                    }
                    int chainIndex = refChain.getChainIndex();
                    bits[tag] = chainIndex >= 0 && chainIndex < statusVectorOfEachRow[rowId].length
                            && statusVectorOfEachRow[rowId][chainIndex];
                }
                JoinStatus status = new JoinStatus(bits);
                statuses[rowId] = status;
                histogram.merge(status, 1L, Long::sum);
            }

            Object[] refActual = buildFinalGenericReferenceActualValues(refCol, range, finalizedPrimaryKeyOutputs);
            Object[] orderedValues = buildRuleTableOrderedReferenceValues(refActual, statuses, histogram);
            Map<String, Set<String>> matchValuesByLocalCol = buildGenericMatchValueSets(refActual, statuses, refs);
            Map<String, Map<String, Long>> matchValueCountsByLocalCol =
                    buildGenericMatchValueCounts(refActual, statuses, refs);
            LogicalJoinReferenceRegistry.rememberReferenceValues(
                    refCol, orderedValues, batchStart, matchValuesByLocalCol, matchValueCountsByLocalCol);
            logger.info("GENERIC逻辑参照列 {} 真实值已按最终 tuple 状态顺序保存: rawRows={}, orderedRows={}, matchDomains={}, matchDomainRows={}",
                    refCol, refActual.length, orderedValues.length,
                    matchValuesByLocalCol.entrySet().stream()
                            .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().size())),
                    matchValueCountsByLocalCol.entrySet().stream()
                            .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
                                    e -> e.getValue().values().stream().mapToLong(Long::longValue).sum())));
        }
    }

    private int computeGenericReferenceStatusLength(List<LogicalJoinReferenceRegistry.Reference> refs) {
        int maxTag = 0;
        for (LogicalJoinReferenceRegistry.Reference ref : refs) {
            maxTag = Math.max(maxTag, ref.joinTag());
            Set<Integer> tagsForLocal = localJoinColumnTags.get(ref.localCol());
            if (tagsForLocal != null) {
                for (Integer tag : tagsForLocal) {
                    if (tag != null) {
                        maxTag = Math.max(maxTag, tag);
                    }
                }
            }
        }
        return maxTag + 1;
    }


    static Object[] buildRuleTableOrderedReferenceValues(Object[] refActual, JoinStatus[] statuses,
                                                         Map<JoinStatus, Long> histogram) {
        if (refActual == null || statuses == null || histogram == null) {
            return new Object[0];
        }
        int n = Math.min(refActual.length, statuses.length);
        Object[] ordered = new Object[n];
        int out = 0;
        for (JoinStatus status : histogram.keySet()) {
            for (int rowId = 0; rowId < n; rowId++) {
                if (status.equals(statuses[rowId])) {
                    ordered[out++] = refActual[rowId];
                }
            }
        }
        if (out == ordered.length) {
            return ordered;
        }
        return java.util.Arrays.copyOf(ordered, out);
    }

    private static Object[] buildFinalGenericReferenceActualValues(String refCol, int range,
                                                                   Map<String, Object[]> finalizedPrimaryKeyOutputs) {
        if (finalizedPrimaryKeyOutputs != null) {
            Object[] finalizedPkValues = finalizedPrimaryKeyOutputs.get(refCol);
            if (finalizedPkValues != null) {
                return Arrays.copyOf(finalizedPkValues, Math.min(finalizedPkValues.length, range));
            }
        }
        Object[] finalOutputs = new Object[range];
        for (int rowId = 0; rowId < range; rowId++) {
            String output = safeColumnOutput(refCol, rowId);
            finalOutputs[rowId] = isNullOutput(output) ? null : output;
        }
        return finalOutputs;
    }

    private static Map<String, Set<String>> buildGenericMatchValueSets(Object[] refActual, JoinStatus[] statuses,
                                                                       List<LogicalJoinReferenceRegistry.Reference> refs) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        if (refActual == null || statuses == null || refs == null) {
            return out;
        }
        int n = Math.min(refActual.length, statuses.length);
        for (int refIndex = 0; refIndex < refs.size(); refIndex++) {
            Set<String> values = new HashSet<>();
            int joinTag = refs.get(refIndex).joinTag();
            for (int rowId = 0; rowId < n; rowId++) {
                boolean[] bits = statuses[rowId].status();
                if (joinTag >= 0 && joinTag < bits.length && bits[joinTag] && refActual[rowId] != null) {
                    values.add(String.valueOf(refActual[rowId]));
                }
            }
            out.put(refs.get(refIndex).localCol(), values);
        }
        return out;
    }

    private static Map<String, Map<String, Long>> buildGenericMatchValueCounts(Object[] refActual, JoinStatus[] statuses,
                                                                               List<LogicalJoinReferenceRegistry.Reference> refs) {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        if (refActual == null || statuses == null || refs == null) {
            return out;
        }
        int n = Math.min(refActual.length, statuses.length);
        for (int refIndex = 0; refIndex < refs.size(); refIndex++) {
            Map<String, Long> counts = new LinkedHashMap<>();
            int joinTag = refs.get(refIndex).joinTag();
            for (int rowId = 0; rowId < n; rowId++) {
                boolean[] bits = statuses[rowId].status();
                if (joinTag >= 0 && joinTag < bits.length && bits[joinTag] && refActual[rowId] != null) {
                    counts.merge(String.valueOf(refActual[rowId]), 1L, Long::sum);
                }
            }
            out.put(refs.get(refIndex).localCol(), counts);
        }
        return out;
    }

    private Set<String> materializeGenericLocalJoinColumns(String schemaName, List<ConstraintChain> allChains,
                                                           Map<String, long[]> fkCol2Values) {
        Set<String> genericLocalCols = collectGenericJoinLocalColumnsForTable(schemaName, allChains);
        if (genericLocalCols.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        Set<String> materialized = new HashSet<>();
        for (String genericLocalCol : genericLocalCols) {
            long[] values = fkCol2Values.remove(genericLocalCol);
            if (values == null) {
                continue;
            }
            Object[] actualValues = new Object[values.length];
            int resolved = 0;
            ConstraintChainFkJoinNode joinMeta = findGenericJoinNode(allChains, genericLocalCol);
            long matchedRowsTarget = countPositiveLogicalJoinKeys(values);
            long allowedExtraRows = computeAllowedGenericOuterJoinExtraRows(joinMeta, matchedRowsTarget);
            long usedExtraRows = 0L;
            long matchedOrdinal = 0L;
            for (int i = 0; i < values.length; i++) {
                Object refValue = LogicalJoinReferenceRegistry.resolveReferenceValue(genericLocalCol, values[i]);
                if (refValue != null) {
                    actualValues[i] = refValue;
                    resolved++;
                    usedExtraRows += Math.max(0L,
                            LogicalJoinReferenceRegistry.matchedValueMultiplicity(genericLocalCol, refValue) - 1L);
                    matchedOrdinal++;
                } else if (values[i] >= 0L) {
                    long remainingExtraRows = Math.max(0L, allowedExtraRows - usedExtraRows);
                    long remainingMatchedRows = Math.max(1L, matchedRowsTarget - matchedOrdinal);
                    Object fallbackValue = LogicalJoinReferenceRegistry.fallbackMatchedReferenceValue(
                            genericLocalCol, matchedOrdinal, remainingExtraRows, remainingMatchedRows);
                    if (fallbackValue != null) {
                        actualValues[i] = fallbackValue;
                        resolved++;
                        usedExtraRows += Math.max(0L,
                                LogicalJoinReferenceRegistry.matchedValueMultiplicity(genericLocalCol, fallbackValue) - 1L);
                        matchedOrdinal++;
                    } else {
                        actualValues[i] = values[i];
                    }
                } else {
                    actualValues[i] = values[i] == Long.MIN_VALUE ? null : values[i];
                }
            }
            ColumnManager.getInstance().overrideColumnActualData(genericLocalCol, actualValues);
            long actualMatches = LogicalJoinReferenceRegistry.countMatchingReferenceValues(genericLocalCol, actualValues);
            long innerRows = LogicalJoinReferenceRegistry.countInnerJoinRowsWithReferenceMultiplicity(genericLocalCol, actualValues);
            long leftRows = LogicalJoinReferenceRegistry.countLeftJoinRowsWithReferenceMultiplicity(genericLocalCol, actualValues);
            int matchDomainSize = LogicalJoinReferenceRegistry.matchingReferenceDomainSize(genericLocalCol);
            logger.info("GENERIC本地JOIN列 {} 已覆盖普通属性列输出位置，不作为物理FK字段追加；{} / {} 行解析为参照列真实值；本批实际可JOIN匹配行数={}，匹配域NDV={}，按右表重复度估算innerRows={}，leftRows={}",
                    genericLocalCol, resolved, values.length, actualMatches, matchDomainSize, innerRows, leftRows);
            materialized.add(genericLocalCol);
        }
        return materialized;
    }

    private static ConstraintChainFkJoinNode findGenericJoinNode(List<ConstraintChain> allChains, String localCol) {
        if (allChains == null || localCol == null) {
            return null;
        }
        for (ConstraintChain chain : allChains) {
            if (chain == null) {
                continue;
            }
            for (ConstraintChainNode node : chain.getNodes()) {
                if (!(node instanceof ConstraintChainFkJoinNode fkNode)) {
                    continue;
                }
                if (fkNode.requiresPhysicalForeignKeyGeneration()) {
                    continue;
                }
                if (localCol.equals(fkNode.getLocalCols())) {
                    return fkNode;
                }
            }
        }
        return null;
    }

    private static long countPositiveLogicalJoinKeys(long[] values) {
        if (values == null) {
            return 0L;
        }
        long matched = 0L;
        for (long value : values) {
            if (value >= 0L) {
                matched++;
            }
        }
        return matched;
    }

    private static long computeAllowedGenericOuterJoinExtraRows(ConstraintChainFkJoinNode joinMeta, long matchedRows) {
        if (joinMeta == null || joinMeta.getJoinModel() != JoinConstraintJoinModel.GENERIC
                || joinMeta.getType() != ConstraintNodeJoinType.OUTER_JOIN
                || joinMeta.getTargetJoinRows() == null || joinMeta.getLocalInputRows() == null
                || joinMeta.getLocalInputRows() <= 0L || matchedRows <= 0L) {
            return 0L;
        }
        BigDecimal scaledTarget = BigDecimal.valueOf(matchedRows)
                .multiply(BigDecimal.valueOf(joinMeta.getTargetJoinRows()))
                .divide(BigDecimal.valueOf(joinMeta.getLocalInputRows()), 0, RoundingMode.HALF_UP);
        return Math.max(0L, scaledTarget.longValue() - matchedRows);
    }

    private Map<String, Object[]> captureFinalizedPrimaryKeyOutputs(String schemaName, int[] pkStatusChainIndexes,
                                                                    StringBuilder[] keyData, int range) {
        if (pkStatusChainIndexes != null && pkStatusChainIndexes.length > 0) {
            return Map.of();
        }
        List<String> pkList;
        try {
            pkList = new ArrayList<>(TableManager.getInstance().getPhysicalPrimaryKeysList(schemaName));
        } catch (CannotFindSchemaException e) {
            logger.debug("captureFinalizedPrimaryKeyOutputs({}): {}", schemaName, e.getMessage());
            return Map.of();
        }
        if (pkList.isEmpty() || keyData == null || keyData.length == 0) {
            return Map.of();
        }
        int pkCount = pkList.size();
        Map<String, Object[]> out = new LinkedHashMap<>();
        for (String pkCol : pkList) {
            out.put(pkCol, new Object[range]);
        }
        for (int rowId = 0; rowId < Math.min(range, keyData.length); rowId++) {
            String row = keyData[rowId] == null ? "" : keyData[rowId].toString();
            if (row.isEmpty()) {
                return Map.of();
            }
            String[] fields = row.split(java.util.regex.Pattern.quote(DataExportConstants.FIELD_DELIMITER), -1);
            if (fields.length < pkCount) {
                return Map.of();
            }
            for (int pkIndex = 0; pkIndex < pkCount; pkIndex++) {
                String value = fields[pkIndex];
                out.get(pkList.get(pkIndex))[rowId] = isNullOutput(value) ? null : value;
            }
        }
        return out;
    }

    static final class ParentFkSequenceTracker {
        private static final int MAX_DENSE_SIZE = 50_000_000;
        private int[] denseCounts;
        private Map<Long, Integer> sparseCounts;
        private int maxSeqSeen = 0;

        ParentFkSequenceTracker(long refTableSize) {
            if (refTableSize > 0L && refTableSize <= MAX_DENSE_SIZE) {
                this.denseCounts = new int[(int) refTableSize];
            }
        }

        int nextSeq(long fkRaw) {
            int seq;
            if (denseCounts != null && fkRaw >= 0L && fkRaw < denseCounts.length) {
                seq = ++denseCounts[(int) fkRaw];
            } else {
                if (sparseCounts == null) {
                    sparseCounts = new HashMap<>();
                }
                seq = sparseCounts.merge(fkRaw, 1, Integer::sum);
            }
            if (seq > maxSeqSeen) {
                maxSeqSeen = seq;
            }
            return seq;
        }

        int getMaxSeqSeen() {
            return maxSeqSeen;
        }
    }

    static final class CompositeFkSeenSet {
        private final boolean usePrimitivePairs;
        private long[] keys;
        private byte[] used;
        private int mask;
        private int size;
        private int resizeThreshold;
        private final Set<String> fallbackSet;

        CompositeFkSeenSet(boolean usePrimitivePairs, int expectedCapacity) {
            this.usePrimitivePairs = usePrimitivePairs;
            if (usePrimitivePairs) {
                int cap = 16;
                long target = Math.max(16L, (long) (expectedCapacity / 0.6) + 1L);
                while (cap < target && cap < (1 << 29)) {
                    cap <<= 1;
                }
                this.keys = new long[cap];
                this.used = new byte[cap];
                this.mask = cap - 1;
                this.size = 0;
                this.resizeThreshold = (int) (cap * 0.65);
                this.fallbackSet = null;
            } else {
                this.fallbackSet = new HashSet<>(Math.max(16, expectedCapacity * 2));
            }
        }

        boolean addPair(long a, long b) {
            if (!usePrimitivePairs) {
                return fallbackSet.add(a + "\u001F" + b);
            }
            if (a < Integer.MIN_VALUE || a > Integer.MAX_VALUE || b < Integer.MIN_VALUE || b > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("FK key out of 32-bit range for packed pair set");
            }
            long packed = (a << 32) | (b & 0xFFFFFFFFL);
            if (size >= resizeThreshold) {
                rehash(keys.length << 1);
            }
            int idx = mix(packed) & mask;
            while (used[idx] != 0) {
                if (keys[idx] == packed) {
                    return false;
                }
                idx = (idx + 1) & mask;
            }
            used[idx] = 1;
            keys[idx] = packed;
            size++;
            return true;
        }

        boolean addTuple(long[] values) {
            return fallbackSet.add(Arrays.toString(values));
        }

        private void rehash(int newCap) {
            long[] oldKeys = keys;
            byte[] oldUsed = used;
            keys = new long[newCap];
            used = new byte[newCap];
            mask = newCap - 1;
            resizeThreshold = (int) (newCap * 0.65);
            for (int i = 0; i < oldKeys.length; i++) {
                if (oldUsed[i] != 0) {
                    int idx = mix(oldKeys[i]) & mask;
                    while (used[idx] != 0) {
                        idx = (idx + 1) & mask;
                    }
                    used[idx] = 1;
                    keys[idx] = oldKeys[i];
                }
            }
        }

        private static int mix(long z) {
            z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
            z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
            z = z ^ (z >>> 31);
            return (int) z;
        }
    }

    static int[] repairCompositeFkCollisions(
            List<String> fkCols,
            Map<String, long[]> fkCol2Values,
            SortedMap<String, Long> allFk2TableSize,
            Map<String, FkGenerator> fkColToGenerator,
            CompositeFkSeenSet seenSet,
            int range,
            int maxAttempts) {
        int repaired = 0;
        int unresolved = 0;
        int colCount = fkCols.size();
        if (colCount < 2 || range <= 0) {
            return new int[]{0, 0};
        }
        long[][] arrays = new long[colCount][];
        long[] refSizes = new long[colCount];
        for (int c = 0; c < colCount; c++) {
            String col = fkCols.get(c);
            arrays[c] = fkCol2Values.get(col);
            refSizes[c] = allFk2TableSize.getOrDefault(col, 0L);
            if (arrays[c] == null) {
                return new int[]{0, 0};
            }
        }
        long[] tmp = colCount == 2 ? null : new long[colCount];
        for (int rowId = 0; rowId < range; rowId++) {
            boolean unique;
            if (colCount == 2) {
                unique = seenSet.addPair(arrays[0][rowId], arrays[1][rowId]);
            } else {
                for (int c = 0; c < colCount; c++) {
                    tmp[c] = arrays[c][rowId];
                }
                unique = seenSet.addTuple(tmp);
            }
            if (unique) {
                continue;
            }
            boolean fixed = false;
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                int c = attempt % colCount;
                String col = fkCols.get(c);
                FkGenerator gen = fkColToGenerator == null ? null : fkColToGenerator.get(col);
                long origVal = arrays[c][rowId];
                long candidate = Long.MIN_VALUE;
                if (gen != null && attempt < maxAttempts / 2) {
                    candidate = gen.sampleAlternativeKey(col, rowId);
                }
                if (candidate == Long.MIN_VALUE && refSizes[c] > 0L) {
                    candidate = ThreadLocalRandom.current().nextLong(refSizes[c]);
                }
                if (candidate == Long.MIN_VALUE) {
                    continue;
                }
                arrays[c][rowId] = candidate;
                boolean ok;
                if (colCount == 2) {
                    ok = seenSet.addPair(arrays[0][rowId], arrays[1][rowId]);
                } else {
                    for (int k = 0; k < colCount; k++) {
                        tmp[k] = arrays[k][rowId];
                    }
                    ok = seenSet.addTuple(tmp);
                }
                if (ok) {
                    repaired++;
                    fixed = true;
                    break;
                } else {
                    arrays[c][rowId] = origVal;
                }
            }
            if (!fixed) {
                unresolved++;
            }
        }
        return new int[]{repaired, unresolved};
    }

    /**
     * Compact primitive growable storage for captured 2-column reference tuples.
     */
    static final class CompositeRefCapture {
        final String refCol0;
        final String refCol1;
        private long[] col0;
        private long[] col1;
        private int size;

        CompositeRefCapture(String refCol0, String refCol1, int initialCapacity) {
            this.refCol0 = refCol0;
            this.refCol1 = refCol1;
            int cap = Math.max(16, initialCapacity);
            this.col0 = new long[cap];
            this.col1 = new long[cap];
        }

        void ensureCapacity(int additional) {
            int needed = size + additional;
            if (needed <= col0.length) {
                return;
            }
            int newCap = Math.max(needed, col0.length + (col0.length >>> 1));
            col0 = Arrays.copyOf(col0, newCap);
            col1 = Arrays.copyOf(col1, newCap);
        }

        void appendAll(long[] src0, long[] src1, int len) {
            if (len <= 0 || src0 == null || src1 == null) {
                return;
            }
            ensureCapacity(len);
            System.arraycopy(src0, 0, col0, size, len);
            System.arraycopy(src1, 0, col1, size, len);
            size += len;
        }

        void appendPair(long v0, long v1) {
            ensureCapacity(1);
            col0[size] = v0;
            col1[size] = v1;
            size++;
        }

        int size() {
            return size;
        }

        long[] rawCol0() {
            return col0;
        }

        long[] rawCol1() {
            return col1;
        }
    }

    private static final class IntList {
        int[] data = new int[16];
        int size = 0;

        void add(int v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[size++] = v;
        }

        int[] toShuffledArray(java.util.Random rng) {
            int[] out = Arrays.copyOf(data, size);
            for (int i = out.length - 1; i > 0; i--) {
                int j = rng.nextInt(i + 1);
                int tmp = out[i];
                out[i] = out[j];
                out[j] = tmp;
            }
            return out;
        }
    }

    private static final class RoundRobinBucket {
        final int[] indices;
        int cursor = 0;

        RoundRobinBucket(int[] indices) {
            this.indices = indices;
        }

        int next() {
            int idx = indices[cursor];
            cursor++;
            if (cursor == indices.length) {
                cursor = 0;
            }
            return idx;
        }
    }

    private record StatusPairKey(JoinStatus first, JoinStatus second) {
    }

    static final class CompositeFkIndex {
        final CompositeRefCapture capture;
        final Map<StatusPairKey, RoundRobinBucket> byJointStatus;
        final Map<JoinStatus, RoundRobinBucket> byStatus0;
        final Map<JoinStatus, RoundRobinBucket> byStatus1;
        final RoundRobinBucket allIndices;

        CompositeFkIndex(CompositeRefCapture capture, MergedRuleTable rt0, MergedRuleTable rt1, long seed) {
            this.capture = capture;
            int n = capture.size();
            long[] r0 = capture.rawCol0();
            long[] r1 = capture.rawCol1();
            Map<StatusPairKey, IntList> jointMap = new HashMap<>();
            Map<JoinStatus, IntList> s0Map = new HashMap<>();
            Map<JoinStatus, IntList> s1Map = new HashMap<>();
            IntList allList = new IntList();
            allList.data = new int[Math.max(16, n)];
            for (int i = 0; i < n; i++) {
                JoinStatus s0 = rt0 != null ? rt0.findStatusForKey(r0[i]) : null;
                JoinStatus s1 = rt1 != null ? rt1.findStatusForKey(r1[i]) : null;
                jointMap.computeIfAbsent(new StatusPairKey(s0, s1), ignored -> new IntList()).add(i);
                s0Map.computeIfAbsent(s0, ignored -> new IntList()).add(i);
                s1Map.computeIfAbsent(s1, ignored -> new IntList()).add(i);
                allList.data[i] = i;
            }
            allList.size = n;
            java.util.Random rng = new java.util.Random(seed);
            this.byJointStatus = new HashMap<>(jointMap.size() * 2 + 1);
            for (Map.Entry<StatusPairKey, IntList> e : jointMap.entrySet()) {
                this.byJointStatus.put(e.getKey(), new RoundRobinBucket(e.getValue().toShuffledArray(rng)));
            }
            this.byStatus0 = new HashMap<>(s0Map.size() * 2 + 1);
            for (Map.Entry<JoinStatus, IntList> e : s0Map.entrySet()) {
                this.byStatus0.put(e.getKey(), new RoundRobinBucket(e.getValue().toShuffledArray(rng)));
            }
            this.byStatus1 = new HashMap<>(s1Map.size() * 2 + 1);
            for (Map.Entry<JoinStatus, IntList> e : s1Map.entrySet()) {
                this.byStatus1.put(e.getKey(), new RoundRobinBucket(e.getValue().toShuffledArray(rng)));
            }
            this.allIndices = new RoundRobinBucket(allList.toShuffledArray(rng));
        }
    }

    /**
     * Remaps 2-column composite FK values onto valid captured reference tuples while
     * preserving each row's CP-SAT-assigned JoinStatus pair whenever possible.
     *
     * @return {@code [jointHits, fallback0Hits, fallback1Hits, globalFallbackHits]}
     */
    static long[] enforceCompositeForeignKeys(
            String localCol0,
            String localCol1,
            Map<String, long[]> fkCol2Values,
            Map<String, FkGenerator> fkColToGenerator,
            CompositeFkIndex index,
            int range) {
        long[] stats = new long[4];
        if (index == null || index.capture.size() == 0 || range <= 0) {
            return stats;
        }
        long[] vals0 = fkCol2Values.get(localCol0);
        long[] vals1 = fkCol2Values.get(localCol1);
        if (vals0 == null || vals1 == null) {
            return stats;
        }
        FkGenerator gen0 = fkColToGenerator == null ? null : fkColToGenerator.get(localCol0);
        FkGenerator gen1 = fkColToGenerator == null ? null : fkColToGenerator.get(localCol1);
        long[] r0 = index.capture.rawCol0();
        long[] r1 = index.capture.rawCol1();
        for (int rowId = 0; rowId < range; rowId++) {
            JoinStatus s0 = gen0 != null ? gen0.getAssignedJoinStatus(localCol0, rowId) : null;
            JoinStatus s1 = gen1 != null ? gen1.getAssignedJoinStatus(localCol1, rowId) : null;
            RoundRobinBucket bucket = index.byJointStatus.get(new StatusPairKey(s0, s1));
            int pIdx;
            if (bucket != null) {
                pIdx = bucket.next();
                stats[0]++;
            } else if ((bucket = index.byStatus0.get(s0)) != null) {
                pIdx = bucket.next();
                stats[1]++;
            } else if ((bucket = index.byStatus1.get(s1)) != null) {
                pIdx = bucket.next();
                stats[2]++;
            } else {
                pIdx = index.allIndices.next();
                stats[3]++;
            }
            vals0[rowId] = r0[pIdx];
            vals1[rowId] = r1[pIdx];
        }
        return stats;
    }

    private static boolean isCompositeFkCompatible(Table.CompositeForeignKey cfk) {
        if (cfk == null || cfk.getLocalColumns() == null || cfk.getRefColumns() == null
                || cfk.getLocalColumns().size() != 2 || cfk.getRefColumns().size() != 2) {
            return false;
        }
        TableManager tm = TableManager.getInstance();
        for (int i = 0; i < 2; i++) {
            String localCol = cfk.getLocalColumns().get(i);
            String refCol = cfk.getRefColumns().get(i);
            String localRef = tm.getRefKey(localCol);
            if (refCol.equals(localRef)) {
                continue;
            }
            String refRef = tm.getRefKey(refCol);
            if (localRef != null && localRef.equals(refRef)) {
                continue;
            }
            return false;
        }
        return true;
    }

    static boolean isCompositePkSuffixWithFk(Column pkColumn, long tableSize, int[] pkStatusChainIndexes,
                                             Map<String, long[]> fkCol2Values) {
        if (pkStatusChainIndexes != null && pkStatusChainIndexes.length > 0) {
            return false;
        }
        if (fkCol2Values == null || fkCol2Values.isEmpty() || pkColumn == null || tableSize <= 0L) {
            return false;
        }
        ColumnType type = pkColumn.getColumnType();
        if (type != ColumnType.INTEGER) {
            return false;
        }
        EnhancedColumnStatistics stats = pkColumn.getStatistics();
        if (stats == null) {
            return false;
        }
        double rawDistinct = stats.getNdistinct();
        long resolvedDistinct = rawDistinct > 0
                ? Math.round(rawDistinct)
                : (rawDistinct < 0 ? Math.max(1L, Math.round(-rawDistinct * tableSize)) : 0L);
        return resolvedDistinct > 0L && resolvedDistinct < tableSize * 0.5;
    }

    private StringBuilder[] generatePks(boolean[][] statusVectorOfEachRow, int[] pkStatusChainIndexes, String pkName,
            String schemaName, Set<String> filterCanonicalColumns, Set<String> planCriticalCanonicalColumns) {
        return generatePks(statusVectorOfEachRow, pkStatusChainIndexes, pkName, schemaName,
                filterCanonicalColumns, planCriticalCanonicalColumns, null, null, null, 0L);
    }

    private StringBuilder[] generatePks(boolean[][] statusVectorOfEachRow, int[] pkStatusChainIndexes, String pkName,
            String schemaName, Set<String> filterCanonicalColumns, Set<String> planCriticalCanonicalColumns,
            Map<String, long[]> fkCol2Values, SortedMap<String, Long> allFk2TableSize,
            Map<String, ParentFkSequenceTracker> seqTrackerHolder, long tableSize) {
        // partsupp 兼容标准 TPCH schema：
        // Mirage 原始实现对“复合主键表”仍会额外输出一列单列PK（通常是 0..N-1 的行号），导致输出多一列。
        // 标准 TPCH 的 partsupp 只有 5 列 (ps_partkey, ps_suppkey, ps_availqty, ps_supplycost, ps_comment)，
        // 且 partsupp 的两列主键本身就是外键列，真正的 join 约束也只围绕这两列展开。
        // 因此这里对 public.partsupp 特判：不输出额外 row-id 列，让输出严格对齐标准 schema。
        logger.info("pkname is: {}", pkName);
        if (pkName != null && pkName.contains(",") && pkName.contains(".partsupp.")) {
            int range = statusVectorOfEachRow.length;
            StringBuilder[] rowData = new StringBuilder[range];
            IntStream.range(0, range).parallel().forEach(i -> rowData[i] = new StringBuilder());
            logger.info("检测到 partsupp 复合主键，跳过额外row-id列输出以对齐标准TPCH schema: pkName={}", pkName);
            return rowData;
        }

        int range = statusVectorOfEachRow.length;
        Set<String> pkInFilter = new HashSet<>();
        if (filterCanonicalColumns != null) {
            for (String c : filterCanonicalColumns) {
                if (TableManager.getInstance().isPrimaryKey(c)) {
                    pkInFilter.add(c);
                }
            }
        }
        Set<String> pkPlanCritical = new HashSet<>();
        if (planCriticalCanonicalColumns != null) {
            for (String c : planCriticalCanonicalColumns) {
                if (TableManager.getInstance().isPrimaryKey(c)) {
                    pkPlanCritical.add(c);
                }
            }
        }
 
        List<String> pkList = new ArrayList<>();
        try {
            pkList = new ArrayList<>(TableManager.getInstance().getPhysicalPrimaryKeysList(schemaName));
        } catch (CannotFindSchemaException e) {
            logger.debug("getPhysicalPrimaryKeysList({}): {}", schemaName, e.getMessage());
        }
        // Physical output must not fall back to logical/synthetic PK columns from pkName.
        if (pkStatusChainIndexes.length > 0 && pkList.size() > 1) {
            throw new UnsupportedOperationException(String.format(
                    "Composite primary key JOIN RuleTable requires tuple-coordinated FK generation, "
                            + "which is not implemented yet. table=%s, pkColumns=%s, pkName=%s",
                    schemaName, pkList, pkName));
        }

        // 业务表：查询关键约束命中物理主键列时，主键段与 prepareTupleData 对齐后做必要的唯一性校验/修复。
        if (!pkPlanCritical.isEmpty() && pkStatusChainIndexes.length == 0 && !pkList.isEmpty()) {
            if (pkList.size() == 1 && pkInFilter.contains(pkList.get(0))) {
                final String colName = pkList.get(0);
                StringBuilder[] rowData = generateSingleConstrainedPrimaryKey(range, schemaName, colName);
                registerSinglePhysicalPrimaryKeyRuleTable(schemaName, colName, range);
                logger.info("表 {} 单列主键且出现在过滤中，主键段使用列生成值并校验唯一性: {}", schemaName, colName);
                return rowData;
            }
            if (pkList.size() > 1) {
                List<String> ordered = new ArrayList<>(pkList);
                StringBuilder[] rowData = generateCompositeConstrainedPrimaryKey(range, schemaName, ordered, pkPlanCritical);
                logger.info("表 {} 复合主键含查询关键列 {}，保留关键列分布并修复tuple唯一性，本批 [{}-{})",
                        schemaName, pkPlanCritical, batchStart, batchStart + range);
                return rowData;
            }
        }
        if (!pkPlanCritical.isEmpty() && pkStatusChainIndexes.length > 0) {
            logger.warn("表 {} 同时存在 PK join RuleTable 与查询关键主键列 {}，主键段沿用 RuleTable（可能与列统计/过滤用值不完全一致）",
                    schemaName, pkPlanCritical);
        }

        StringBuilder[] rowData = new StringBuilder[range];
        if (pkStatusChainIndexes.length > 0) {
            //创建主键状态矩阵
            JoinStatus[] allStatuses = new JoinStatus[range];
            Map<JoinStatus, Long> pkHistogram = new HashMap<>();
            FkGenerator.staticsPkStatusHistogram(statusVectorOfEachRow, allStatuses, pkStatusChainIndexes, pkHistogram);
            String showStatusVectorTable = rb.getString("showStatusVectorTable");
            logger.info(showStatusVectorTable, pkName);
            for (Map.Entry<JoinStatus, Long> joinStatusLongEntry : pkHistogram.entrySet()) {
                logger.info("size:{}, status:{}", joinStatusLongEntry.getValue(), joinStatusLongEntry.getKey().status());
            }
            var pkStatus2Location = RuleTableManager.getInstance().addRuleTable(pkName, pkHistogram, batchStart);
            final String singlePkColName = pkList.size() == 1 ? pkList.get(0) : null;
            final Column singlePkColumn = singlePkColName != null
                    ? ColumnManager.getInstance().getColumn(singlePkColName) : null;
            IntStream.range(0, range).parallel().forEach(rowId -> {
                long ordinal = pkStatus2Location.get(allStatuses[rowId]).getAndIncrement();
                String out = singlePkColName != null
                        ? formatPrimaryKeyOutput(singlePkColName, singlePkColumn, ordinal)
                        : Long.toString(ordinal);
                rowData[rowId] = new StringBuilder().append(out).append(DataExportConstants.FIELD_DELIMITER_CHAR);
            });
        }
        //处理不需要外键填充的物理主键状态
        else if (!pkList.isEmpty()) {
            List<String> ordered = new ArrayList<>(pkList);
            if (ordered.size() == 1) {
                String pkColumnName = ordered.get(0);
                Column pkColumn = ColumnManager.getInstance().getColumn(pkColumnName);
                long effectiveTableSize = tableSize > 0L ? tableSize : range;
                if (isCompositePkSuffixWithFk(pkColumn, effectiveTableSize, pkStatusChainIndexes, fkCol2Values)) {
                    String parentFkCol = null;
                    long maxRefSize = -1L;
                    for (String fkCol : fkCol2Values.keySet()) {
                        long refSz = (allFk2TableSize != null) ? allFk2TableSize.getOrDefault(fkCol, 0L) : 0L;
                        if (refSz > maxRefSize || (refSz == maxRefSize && (parentFkCol == null || fkCol.compareTo(parentFkCol) < 0))) {
                            maxRefSize = refSz;
                            parentFkCol = fkCol;
                        }
                    }
                    if (parentFkCol != null) {
                        long[] parentFkValues = fkCol2Values.get(parentFkCol);
                        long minVal = 1L;
                        EnhancedColumnStatistics stats = pkColumn.getStatistics();
                        if (stats != null && stats.getMinValue() != null) {
                            try {
                                minVal = Math.round(Double.parseDouble(stats.getMinValue().trim()));
                            } catch (NumberFormatException ignored) {
                                minVal = 1L;
                            }
                        }
                        ParentFkSequenceTracker tracker = null;
                        if (seqTrackerHolder != null) {
                            tracker = seqTrackerHolder.computeIfAbsent(parentFkCol,
                                    k -> new ParentFkSequenceTracker(allFk2TableSize != null ? allFk2TableSize.getOrDefault(k, 0L) : 0L));
                        } else {
                            tracker = new ParentFkSequenceTracker(allFk2TableSize != null ? allFk2TableSize.getOrDefault(parentFkCol, 0L) : 0L);
                        }
                        for (int i = 0; i < range; i++) {
                            int seq = tracker.nextSeq(parentFkValues[i]);
                            long val = minVal + (seq - 1L);
                            rowData[i] = new StringBuilder(Long.toString(val)).append(DataExportConstants.FIELD_DELIMITER_CHAR);
                        }
                        logger.info("表 {} 复合主键后缀列 {} 按父外键 {} 顺序编号输出 (minVal={}, maxSeq={}), 本批 [{}-{})",
                                schemaName, pkColumnName, parentFkCol, minVal, tracker.getMaxSeqSeen(), batchStart, batchStart + range);
                        return rowData;
                    }
                }
                registerSinglePhysicalPrimaryKeyRuleTable(schemaName, pkColumnName, range);
                IntStream.range(0, range).parallel().forEach(i -> {
                    long ordinal = batchStart + i;
                    String value = formatPrimaryKeyOutput(pkColumnName, pkColumn, ordinal);
                    rowData[i] = new StringBuilder(value).append(DataExportConstants.FIELD_DELIMITER_CHAR);
                });
                logger.info("表 {} 单列物理主键 {} 使用类型感知唯一值输出，本批 [{}-{})",
                        schemaName, pkColumnName, batchStart, batchStart + range);
            } else {
                List<Column> pkColumns = ordered.stream()
                        .map(columnName -> ColumnManager.getInstance().getColumn(columnName))
                        .toList();
                boolean anyFk = ordered.stream().anyMatch(col -> TableManager.getInstance().isForeignKey(col));
                long fullTableSize = 0L;
                try {
                    fullTableSize = TableManager.getInstance().getTableSize(schemaName) * scaleFactor;
                } catch (Exception ignored) {
                    fullTableSize = range;
                }
                PkDomainMapper.CompositeIntPkSpec compositeSpec = (!anyFk && ordered.size() == 2)
                        ? PkDomainMapper.CompositeIntPkSpec.tryBuild(pkColumns, fullTableSize) : null;
                if (compositeSpec != null) {
                    final PkDomainMapper.CompositeIntPkSpec spec = compositeSpec;
                    IntStream.range(0, range).parallel().forEach(i -> {
                        long ordinal = batchStart + i;
                        long[] pair = spec.mapOrdinal(ordinal);
                        rowData[i] = new StringBuilder()
                                .append(pair[0]).append(DataExportConstants.FIELD_DELIMITER_CHAR)
                                .append(pair[1]).append(DataExportConstants.FIELD_DELIMITER_CHAR);
                    });
                    logger.info("表 {} 复合物理主键 {} 使用统计感知唯一tuple输出 (maxGroupCount={}, lowVals={})，本批 [{}-{})",
                            schemaName, ordered, spec.maxGroupCount, spec.lowValues.length, batchStart, batchStart + range);
                } else {
                    IntStream.range(0, range).parallel().forEach(i -> {
                        StringBuilder sb = new StringBuilder();
                        for (int pkIndex = 0; pkIndex < ordered.size(); pkIndex++) {
                            long ordinal = batchStart + i;
                            sb.append(PrimaryKeyValueFormatter.format(pkColumns.get(pkIndex), ordinal, pkIndex))
                                    .append(DataExportConstants.FIELD_DELIMITER_CHAR);
                        }
                        rowData[i] = sb;
                    });
                    logger.info("表 {} 复合物理主键 {} 使用类型感知唯一tuple输出，本批 [{}-{})",
                            schemaName, ordered, batchStart, batchStart + range);
                }
            }
        } else {
            IntStream.range(0, range).parallel().forEach(i -> rowData[i] = new StringBuilder());
        }
        return rowData;
    }

    private StringBuilder[] generateSingleConstrainedPrimaryKey(int range, String schemaName, String pkColumnName) {
        StringBuilder[] rowData = new StringBuilder[range];
        Set<String> seen = new HashSet<>(Math.max(16, range * 2));
        for (int rowId = 0; rowId < range; rowId++) {
            String value = safeColumnOutput(pkColumnName, rowId);
            if (isNullOutput(value) || !seen.add(value)) {
                throw new IllegalStateException(String.format(
                        "Single-column primary key uniqueness infeasible for table %s column %s at row %d, value=%s",
                        schemaName, pkColumnName, rowId, value));
            }
            rowData[rowId] = new StringBuilder(value).append(DataExportConstants.FIELD_DELIMITER_CHAR);
        }
        return rowData;
    }

    private StringBuilder[] generateCompositeConstrainedPrimaryKey(int range, String schemaName, List<String> orderedPkColumns,
                                                                   Set<String> criticalPkColumns) {
        List<Column> pkColumns = orderedPkColumns.stream()
                .map(columnName -> ColumnManager.getInstance().getColumn(columnName))
                .toList();
        List<Integer> repairableIndexes = new ArrayList<>();
        for (int pkIndex = 0; pkIndex < orderedPkColumns.size(); pkIndex++) {
            if (!criticalPkColumns.contains(orderedPkColumns.get(pkIndex))) {
                repairableIndexes.add(pkIndex);
            }
        }

        String[][] values = new String[range][orderedPkColumns.size()];
        for (int rowId = 0; rowId < range; rowId++) {
            for (int pkIndex = 0; pkIndex < orderedPkColumns.size(); pkIndex++) {
                String value = safeColumnOutput(orderedPkColumns.get(pkIndex), rowId);
                if (isNullOutput(value) && criticalPkColumns.contains(orderedPkColumns.get(pkIndex))) {
                    throw new IllegalStateException(String.format(
                            "Composite primary key critical column generated NULL for table %s column %s at row %d",
                            schemaName, orderedPkColumns.get(pkIndex), rowId));
                }
                values[rowId][pkIndex] = value;
            }
        }

        Set<String> usedTuples = new HashSet<>(Math.max(16, range * 2));
        for (int rowId = 0; rowId < range; rowId++) {
            String tuple = compositeTupleKey(values[rowId]);
            if (usedTuples.add(tuple)) {
                continue;
            }
            if (repairableIndexes.isEmpty()) {
                throw compositePkInfeasible(schemaName, orderedPkColumns, criticalPkColumns, rowId, tuple);
            }
            boolean repaired = false;
            long maxAttempts = Math.max(1024L, (long) range + 1024L);
            for (long attempt = 0; attempt < maxAttempts && !repaired; attempt++) {
                for (int repairIndex : repairableIndexes) {
                    long ordinal = batchStart + rowId + (attempt + 1L) * Math.max(1, range);
                    values[rowId][repairIndex] = PrimaryKeyValueFormatter.format(
                            pkColumns.get(repairIndex), ordinal, repairIndex);
                    tuple = compositeTupleKey(values[rowId]);
                    if (usedTuples.add(tuple)) {
                        repaired = true;
                        break;
                    }
                }
            }
            if (!repaired) {
                throw compositePkInfeasible(schemaName, orderedPkColumns, criticalPkColumns, rowId, tuple);
            }
        }

        StringBuilder[] rowData = new StringBuilder[range];
        IntStream.range(0, range).parallel().forEach(rowId -> {
            StringBuilder sb = new StringBuilder();
            for (String value : values[rowId]) {
                sb.append(value).append(DataExportConstants.FIELD_DELIMITER_CHAR);
            }
            rowData[rowId] = sb;
        });
        return rowData;
    }

    private static boolean isNullOutput(String value) {
        return value == null || "\\N".equals(value);
    }

    private static String compositeTupleKey(String[] values) {
        return String.join("\u001F", values);
    }

    private static IllegalStateException compositePkInfeasible(String schemaName, List<String> orderedPkColumns,
                                                              Set<String> criticalPkColumns, int rowId, String tuple) {
        return new IllegalStateException(String.format(
                "Composite primary key uniqueness infeasible for table %s at row %d, pkColumns=%s, criticalColumns=%s, duplicateTuple=%s",
                schemaName, rowId, orderedPkColumns, criticalPkColumns, tuple));
    }

    private Map<String, long[]> generateFks(boolean[][] statusVectorOfEachRow, FkGenerator[] fkGenerators,
                                            List<List<String>> fkGroups) {
        Map<String, long[]> fkCol2Values = new TreeMap<>();
        for (int groupIndex = 0; groupIndex < fkGenerators.length; groupIndex++) {
            long[][] fkValues = fkGenerators[groupIndex].generateFK(statusVectorOfEachRow);
            List<String> fkGroup = fkGroups.get(groupIndex);
            for (int fkColIndex = 0; fkColIndex < fkGroup.size(); fkColIndex++) {
                fkCol2Values.put(fkGroup.get(fkColIndex), fkValues[fkColIndex]);
            }
        }
        return fkCol2Values;
    }

    private void generateFksNoConstraints(Map<String, long[]> fkCol2Values, SortedMap<String, Long> allFk2TableSize,
                                          int range, Set<String> skipColumns) {
        for (Map.Entry<String, Long> fk2TableSize : allFk2TableSize.entrySet()) {
            if (skipColumns != null && skipColumns.contains(fk2TableSize.getKey())) {
                continue;
            }
            if (!fkCol2Values.containsKey(fk2TableSize.getKey())) {
                long[] fks = ThreadLocalRandom.current().longs(range, 0, fk2TableSize.getValue()).toArray();
                fkCol2Values.put(fk2TableSize.getKey(), fks);
            }
        }
    }

    private int[] getPkStatusChainIndexes(List<ConstraintChain> allChains) {
        TreeMap<Integer, Integer> pkJoinTag2ChainIndex = new TreeMap<>();
        for (ConstraintChain constraintChain : allChains) {
            for (ConstraintChainNode node : constraintChain.getNodes()) {
                if (node instanceof ConstraintChainPkJoinNode pkJoinNode) {
                    pkJoinTag2ChainIndex.put(pkJoinNode.getPkTag(), constraintChain.getChainIndex());
                }
            }
        }
        if (pkJoinTag2ChainIndex.isEmpty()) {
            return new int[0];
        }
        int maxTag = pkJoinTag2ChainIndex.lastKey();
        if (maxTag < 0) {
            throw new IllegalStateException("PK join tag must be non-negative: " + pkJoinTag2ChainIndex.keySet());
        }
        int[] tagToChainIndex = new int[maxTag + 1];
        Arrays.fill(tagToChainIndex, -1);
        for (Map.Entry<Integer, Integer> entry : pkJoinTag2ChainIndex.entrySet()) {
            if (entry.getKey() < 0) {
                throw new IllegalStateException("PK join tag must be non-negative: " + entry.getKey());
            }
            tagToChainIndex[entry.getKey()] = entry.getValue();
        }
        return tagToChainIndex;
    }

    private void generateTableWithoutChains(String pkName, long tableSize, String schemaName) {
        while (batchStart < tableSize) {
            int range = (int) (Math.min(batchStart + batchSize, tableSize) - batchStart);
            //生成属性列数据
            long tPrepare = System.currentTimeMillis();
            ColumnManager.getInstance().prepareGeneration(range);
            logger.info("表 {} 本批 [{}-{}) prepareGeneration 结束，耗时 {} ms（各列并行 prepareTupleData）",
                    schemaName, batchStart, batchStart + range, System.currentTimeMillis() - tPrepare);
            long tAtt = System.currentTimeMillis();
            String[] attRows = ColumnManager.getInstance().generateAttRows(range);
            logger.info("表 {} 本批 [{}-{}) generateAttRows 结束，耗时 {} ms（按行拼接各列 output，大表此处常数分钟且无中间日志）",
                    schemaName, batchStart, batchStart + range, System.currentTimeMillis() - tAtt);
            StringBuilder[] rowData = new StringBuilder[range];
            long tRow = System.currentTimeMillis();
            rowData = generatePks(new boolean[range][0], new int[0], pkName, schemaName, Set.of(), Set.of());
            dataWriter.addWriteTask(schemaName, rowData, attRows);
            logger.info("表 {} 本批 [{}-{}) 主键列组装与 addWriteTask 提交，耗时 {} ms",
                    schemaName, batchStart, batchStart + range, System.currentTimeMillis() - tRow);
            batchStart += range + stepRange;
        }
    }

    @Override
    public Integer call() throws Exception {
        configureCpTimeoutSeconds(cpTimeoutSeconds);
        if (expandRules) {
            RuleTable.openExpandRuleMap();
        }
        PkDomainMapper.clear();
        try {
        // 最后的生成过程
        init();
        long generateNonKeyTime = 0;
        long solveCPTime = 0;
        long computeStatusVectorTime = 0;
        long populateKeyTime = 0;
        long freeMemory = Long.MAX_VALUE;
        Runtime runtime = Runtime.getRuntime();

        long start = System.currentTimeMillis();
        List<String> orderedTables = TableManager.getInstance().createTopologicalOrder();
        Map<String, List<CompositeRefCapture>> refTableCaptures = new HashMap<>();
        Map<String, Map<String, CompositeRefCapture>> refCaptureLookup = new HashMap<>();
        Map<String, Integer> refLastConsumerIdx = new HashMap<>();
        for (int tIdx = 0; tIdx < orderedTables.size(); tIdx++) {
            String tbl = orderedTables.get(tIdx);
            Table tSchema = TableManager.getInstance().getSchema(tbl);
            for (Table.CompositeForeignKey cfk : tSchema.getCompositeForeignKeys()) {
                if (!isCompositeFkCompatible(cfk)) {
                    continue;
                }
                String refTbl = cfk.getRefTable();
                String rc0 = cfk.getRefColumns().get(0);
                String rc1 = cfk.getRefColumns().get(1);
                String key = rc0 + "|" + rc1;
                Map<String, CompositeRefCapture> perRef = refCaptureLookup.computeIfAbsent(refTbl, ignored -> new HashMap<>());
                perRef.computeIfAbsent(key, ignored -> {
                    long estRows = 16L;
                    try {
                        estRows = TableManager.getInstance().getTableSize(refTbl) * scaleFactor;
                    } catch (CannotFindSchemaException ignored2) {
                    }
                    CompositeRefCapture cap = new CompositeRefCapture(rc0, rc1, (int) Math.min(estRows, 20_000_000L));
                    refTableCaptures.computeIfAbsent(refTbl, ignored3 -> new ArrayList<>()).add(cap);
                    return cap;
                });
                refLastConsumerIdx.put(refTbl, Math.max(refLastConsumerIdx.getOrDefault(refTbl, -1), tIdx));
            }
        }
        for (int currentTableIdx = 0; currentTableIdx < orderedTables.size(); currentTableIdx++) {
            String schemaName = orderedTables.get(currentTableIdx);
            clearGenericJoinHistogramAccumulators(genericJoinHistogramAccumulators);
            long tableSize = TableManager.getInstance().getTableSize(schemaName) * scaleFactor;
            String pkName = TableManager.getInstance().getPrimaryKeys(schemaName);
            try {
                List<String> singlePkCheck = TableManager.getInstance().getPhysicalPrimaryKeysList(schemaName);
                if (singlePkCheck != null && singlePkCheck.size() == 1) {
                    String pkCol = singlePkCheck.get(0);
                    PkDomainMapper.registerSingleIntPk(pkCol, ColumnManager.getInstance().getColumn(pkCol), tableSize);
                }
            } catch (CannotFindSchemaException e) {
                logger.debug("跳过 PkDomainMapper 注册 ({}): {}", schemaName, e.getMessage());
            }
            computeStepRange(tableSize);
            String startDataOutPut = rb.getString("startDataOutPut");
            logger.info(startDataOutPut, schemaName, tableSize);
            // 获得所有约束链
            List<ConstraintChain> allChains = schema2chains.get(schemaName);
            // ★★★ 修复：确保表的所有列都被加载（stats模式下需要） ★★★
            List<String> attColumnNames = new ArrayList<>(TableManager.getInstance().getAttributeColumnNames(schemaName));
            // GENERIC join 的 local key 仍保持普通属性列输出位置；FkGenerator 只覆盖该列本批实际值。
            // 准备生成的属性列生成器
            ColumnManager.getInstance().cacheAttributeColumn(attColumnNames);
            logger.info("used memory before GN(MB): {}", (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024);
            if (allChains == null) {
                // todo 当前假设主键是连续的
                long start1 = System.currentTimeMillis();
                logger.info("generateTableWithoutChains, schemaName: {}, pkName: {}, tableSize: {}", schemaName, pkName, tableSize);
                generateTableWithoutChains(pkName, tableSize, schemaName);
                generateNonKeyTime = (System.currentTimeMillis() - start1);
                logger.info("used memory after GN(MB): {}", (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024);
                continue;
            }
            // 设置chain的索引
            for (int i = 0; i < allChains.size(); i++) {
                allChains.get(i).setChainIndex(i);
            }
            // logger.info("表 {} 的约束链总数: {}", schemaName, allChains.size());
            // for (int i = 0; i < allChains.size(); i++) {
            //     ConstraintChain chain = allChains.get(i);
            //     String filterCondition = chain.getNodes().stream()
            //             .filter(node -> node instanceof ConstraintChainFilterNode)
            //             .map(node -> ((ConstraintChainFilterNode) node).getRoot().toString())
            //             .findFirst().orElse("无过滤条件");
            //     logger.info("  约束链[{}]: 表={}, 节点数={}, 过滤条件: {}", 
            //         i, chain.getTableName(), chain.getNodes().size(), filterCondition);
            // }
            
            // 日志：输出加载的ACC参数值 
            // logLoadedAccParameters(allChains, schemaName);

            Set<String> filterColsForTable = collectFilterCanonicalColumnsForTable(schemaName, allChains);
            Set<String> planCriticalColsForTable = collectPlanCriticalCanonicalColumnsForTable(schemaName, allChains);
            // if (!filterColsForTable.isEmpty()) {
            //     logger.info("表 {} 约束链过滤涉及列（含主键等）: {}", schemaName, filterColsForTable);
            // }
            
            // 获取外键约束链
            List<ConstraintChain> haveFkConstrainChains = allChains.stream().filter(ConstraintChain::hasJoinKeyNode).toList();
            // 根据外键列的连接依赖性划外键列生成组
            List<List<String>> fkGroups = classifyFkDependency(haveFkConstrainChains);
            SortedMap<String, Long> allFk2TableSize = TableManager.getInstance().getFk2PkTableSize(schemaName);
            FkGenerator[] fkGenerators = new FkGenerator[fkGroups.size()];
            Map<String, FkGenerator> fkColToGenerator = new HashMap<>();
            for (int i = 0; i < fkGenerators.length; i++) {
                fkGenerators[i] = new FkGenerator(allChains, fkGroups.get(i), tableSize);
                for (String fkCol : fkGroups.get(i)) {
                    fkColToGenerator.put(fkCol, fkGenerators[i]);
                }
            }
            int[] pkStatusChainIndexes = getPkStatusChainIndexes(allChains);
            Map<String, ParentFkSequenceTracker> seqTrackerHolder = new HashMap<>();
            boolean isPureCompositeFkPkTable = false;
            try {
                isPureCompositeFkPkTable = TableManager.getInstance().getPhysicalPrimaryKeysList(schemaName).isEmpty()
                        && allFk2TableSize.size() >= 2;
            } catch (CannotFindSchemaException ignored) {
            }
            CompositeFkSeenSet compositeFkSeenSet = null;
            if (isPureCompositeFkPkTable) {
                boolean twoCols32Bit = allFk2TableSize.size() == 2;
                if (twoCols32Bit) {
                    for (long refSz : allFk2TableSize.values()) {
                        if (refSz > Integer.MAX_VALUE) {
                            twoCols32Bit = false;
                            break;
                        }
                    }
                }
                int expected = (int) Math.min(tableSize, 20_000_000L);
                compositeFkSeenSet = new CompositeFkSeenSet(twoCols32Bit, expected);
            }
            Map<String, CompositeFkIndex> compositeFkIndexCache = new HashMap<>();
            List<Table.CompositeForeignKey> activeCompositeFks = new ArrayList<>();
            for (Table.CompositeForeignKey cfk : TableManager.getInstance().getSchema(schemaName).getCompositeForeignKeys()) {
                if (isCompositeFkCompatible(cfk)) {
                    activeCompositeFks.add(cfk);
                }
            }
            // 开始生成
            while (batchStart < tableSize) {
                int range = (int) (Math.min(batchStart + batchSize, tableSize) - batchStart);
                String generateFromTo = rb.getString("generateFromTo");
                logger.info(generateFromTo, batchStart, batchStart + range);
                // 属性列 + 查询关键列（及任一关键主键时整表主键列）prepare，供 evaluate 与主键段写出
                long start1 = System.currentTimeMillis();
                Set<String> prepareExtra = new HashSet<>(planCriticalColsForTable);
                boolean anyCriticalPk = planCriticalColsForTable.stream().anyMatch(TableManager.getInstance()::isPrimaryKey);
                if (anyCriticalPk) {
                    try {
                        prepareExtra.addAll(TableManager.getInstance().getPhysicalPrimaryKeysList(schemaName));
                    } catch (CannotFindSchemaException e) {
                        logger.warn("表 {} 扩展主键列 prepare 失败: {}", schemaName, e.getMessage());
                    }
                }
                ColumnManager.getInstance().prepareGeneration(range, prepareExtra);
                generateNonKeyTime += (System.currentTimeMillis() - start1);

                // // ★★★ 测试：基于实际数据重新估计ACC参数（硬编码三个约束）★★★
                // if (schemaName.equals("public.lineitem")) {
                //     testReestimateAccParametersFromActualData(range);
                // }

                // 计算每一行的状态向量 哪些行满足哪些约束
                long startComputeStatusVector = System.currentTimeMillis();
                boolean[][] statusVectorOfEachRow = generateStatusViewOfEachRow(allChains, range);
                computeStatusVectorTime += System.currentTimeMillis() - startComputeStatusVector;

                // 记录 status vector 统计（已注释，需排查时再取消块注释）
                
                if (statusVectorDiagnostics && logger.isInfoEnabled()) {
                    logger.info("=== Status Vector详细分析 (表: {}, 范围: 0-{}) ===", schemaName, batchStart + range);

                    // 打印每个Chain对应的查询信息（每一位的含义）
                    logger.info("Status Vector每一位含义:");
                    for (int chainIndex = 0; chainIndex < allChains.size(); chainIndex++) {
                        ConstraintChain chain = allChains.get(chainIndex);
                        String filterCondition = chain.getNodes().stream()
                                .filter(node -> node instanceof ConstraintChainFilterNode)
                                .map(node -> ((ConstraintChainFilterNode) node).getRoot().toString())
                                .findFirst().orElse("无过滤条件");
                        logger.info("  位[{}]: Chain[{}] - 表={}, 节点数={}, 过滤条件: {}",
                            chainIndex, chainIndex, chain.getTableName(), chain.getNodes().size(), filterCondition);
                    }

                    // 打印详细的status vector分布（每一位的占比）
                    logger.info("Status Vector每一位占比:");
                    for (int chainIndex = 0; chainIndex < allChains.size(); chainIndex++) {
                        int trueCount = 0;
                        for (int rowId = 0; rowId < range; rowId++) {
                            if (statusVectorOfEachRow[rowId][chainIndex]) {
                                trueCount++;
                            }
                        }
                        double ratio = range > 0 ? (double) trueCount / range : 0.0;
                        double percentage = ratio * 100.0;
                        ConstraintChain chain = allChains.get(chainIndex);
                        String filterCondition = chain.getNodes().stream()
                                .filter(node -> node instanceof ConstraintChainFilterNode)
                                .map(node -> ((ConstraintChainFilterNode) node).getRoot().toString())
                                .findFirst().orElse("无过滤条件");
                        logger.info("  位[{}]: true={}, false={}, ratio={} ({}%), 约束: {}",
                            chainIndex, trueCount, range - trueCount, String.format("%.4f", ratio), String.format("%.2f", percentage), filterCondition);
                    }

                    // 统计所有可能的status vector组合及其占比
                    Map<String, Integer> statusVectorCombinations = new HashMap<>();
                    for (int rowId = 0; rowId < range; rowId++) {
                        StringBuilder sb = new StringBuilder();
                        for (int chainIndex = 0; chainIndex < allChains.size(); chainIndex++) {
                            sb.append(statusVectorOfEachRow[rowId][chainIndex] ? "1" : "0");
                        }
                        String statusStr = sb.toString();
                        statusVectorCombinations.put(statusStr, statusVectorCombinations.getOrDefault(statusStr, 0) + 1);
                    }

                    // 不打印输出
                    logger.info("Status Vector组合分布 (共{}种组合):", statusVectorCombinations.size());
                    statusVectorCombinations.entrySet().stream()
                            .sorted((a, b) -> b.getValue().compareTo(a.getValue())) // 按数量降序
                            .forEach(entry -> {
                                double comboRatio = range > 0 ? (double) entry.getValue() / range : 0.0;
                                double comboPercentage = comboRatio * 100.0;
                                // 构建组合的详细说明
                                StringBuilder comboDesc = new StringBuilder();
                                for (int i = 0; i < entry.getKey().length(); i++) {
                                    if (entry.getKey().charAt(i) == '1') {
                                        ConstraintChain chain = allChains.get(i);
                                        String filterCondition = chain.getNodes().stream()
                                                .filter(node -> node instanceof ConstraintChainFilterNode)
                                                .map(node -> ((ConstraintChainFilterNode) node).getRoot().toString())
                                                .findFirst().orElse("无过滤条件");
                                        if (comboDesc.length() > 0) comboDesc.append(" AND ");
                                        comboDesc.append("位[").append(i).append("]:").append(filterCondition);
                                    }
                                }
                                if (comboDesc.length() == 0) {
                                    comboDesc.append("所有约束都不满足");
                                }
                                logger.info("  组合[{}]: 行数={}, 占比={} ({}%), 含义: {}",
                                    entry.getKey(), entry.getValue(), String.format("%.4f", comboRatio), String.format("%.2f", comboPercentage), comboDesc.toString());
                            });

                    // 打印前10行的status vector示例
                    logger.info("Status Vector前10行示例:");
                    for (int rowId = 0; rowId < Math.min(10, range); rowId++) {
                        StringBuilder sb = new StringBuilder();
                        for (int chainIndex = 0; chainIndex < allChains.size(); chainIndex++) {
                            sb.append(statusVectorOfEachRow[rowId][chainIndex] ? "1" : "0");
                        }
                        logger.info("  行{}: [{}]", rowId, sb.toString());
                    }

                    logger.info("=== Status Vector分析结束 ===\n");
                }
                
                enforceSingleColumnAggregateGroupKeyDistinctness(schemaName, allChains, statusVectorOfEachRow, range);
                
                registerGenericReferenceRuleTables(schemaName, allChains, statusVectorOfEachRow, range);

                // 生成外键列数据
                Map<String, long[]> fkCol2Values = generateFks(statusVectorOfEachRow, fkGenerators, fkGroups);
                refreshGenericJoinWeightsAfterBatch(genericJoinHistogramAccumulators, allChains, fkCol2Values);
                Set<String> materializedGenericLocalCols =
                        materializeGenericLocalJoinColumns(schemaName, allChains, fkCol2Values);
                generateFksNoConstraints(fkCol2Values, allFk2TableSize, range, materializedGenericLocalCols);

                for (Table.CompositeForeignKey cfk : activeCompositeFks) {
                    String refTbl = cfk.getRefTable();
                    String rc0 = cfk.getRefColumns().get(0);
                    String rc1 = cfk.getRefColumns().get(1);
                    String lc0 = cfk.getLocalColumns().get(0);
                    String lc1 = cfk.getLocalColumns().get(1);
                    Map<String, CompositeRefCapture> perRef = refCaptureLookup.get(refTbl);
                    CompositeRefCapture cap = perRef == null ? null : perRef.get(rc0 + "|" + rc1);
                    if (cap == null || cap.size() == 0) {
                        logger.warn("复合外键 {} -> {}({}) 无可用参照元组缓存，跳过强制修复", schemaName, refTbl, cfk.getConstraintName());
                        continue;
                    }
                    String cacheKey = refTbl + "|" + rc0 + "|" + rc1 + "|" + lc0 + "|" + lc1;
                    CompositeFkIndex cfkIndex = compositeFkIndexCache.computeIfAbsent(cacheKey, ignored -> {
                        FkGenerator g0 = fkColToGenerator.get(lc0);
                        FkGenerator g1 = fkColToGenerator.get(lc1);
                        MergedRuleTable rt0 = g0 != null ? g0.getRuleTableForCol(lc0) : null;
                        MergedRuleTable rt1 = g1 != null ? g1.getRuleTableForCol(lc1) : null;
                        return new CompositeFkIndex(cap, rt0, rt1, 42L);
                    });
                    long[] cfkStats = enforceCompositeForeignKeys(lc0, lc1, fkCol2Values, fkColToGenerator, cfkIndex, range);
                    logger.info("表 {} 复合外键 {} ({}, {}) -> {}({}, {}) 强制匹配完成: jointHits={}, fb0={}, fb1={}, globalFb={} / {}",
                            schemaName, cfk.getConstraintName(), lc0, lc1, refTbl, rc0, rc1,
                            cfkStats[0], cfkStats[1], cfkStats[2], cfkStats[3], range);
                }

                if (compositeFkSeenSet != null) {
                    List<String> fkCols = new ArrayList<>(allFk2TableSize.keySet());
                    int[] repairStats = repairCompositeFkCollisions(
                            fkCols, fkCol2Values, allFk2TableSize, fkColToGenerator,
                            compositeFkSeenSet, range, 64);
                    logger.info("表 {} 复合外键主键去重完成: 修复碰撞={} / 本批={}, 残留碰撞={}",
                            schemaName, repairStats[0], range, repairStats[1]);
                }

                List<CompositeRefCapture> capturesForThisTable = refTableCaptures.get(schemaName);
                if (capturesForThisTable != null && !capturesForThisTable.isEmpty()) {
                    List<String> physPks = Collections.emptyList();
                    try {
                        physPks = TableManager.getInstance().getPhysicalPrimaryKeysList(schemaName);
                    } catch (CannotFindSchemaException ignored) {
                    }
                    String singlePkCol = physPks.size() == 1 ? physPks.get(0) : null;
                    for (CompositeRefCapture cap : capturesForThisTable) {
                        long[] c0 = fkCol2Values.get(cap.refCol0);
                        long[] c1 = fkCol2Values.get(cap.refCol1);
                        if (c0 != null && c1 != null) {
                            cap.appendAll(c0, c1, range);
                        } else if ((c0 != null && cap.refCol1.equals(singlePkCol))
                                || (c1 != null && cap.refCol0.equals(singlePkCol))) {
                            cap.ensureCapacity(range);
                            for (int r = 0; r < range; r++) {
                                long v0 = c0 != null ? c0[r] : (batchStart + r);
                                long v1 = c1 != null ? c1[r] : (batchStart + r);
                                cap.appendPair(v0, v1);
                            }
                        } else {
                            logger.warn("跳过表 {} 复合外键参照元组捕获 ({}, {}): 列值不可用", schemaName, cap.refCol0, cap.refCol1);
                        }
                    }
                }

                // 生成主键列数据
                long startPopulatePK = System.currentTimeMillis();
                StringBuilder[] keyData = generatePks(statusVectorOfEachRow, pkStatusChainIndexes, pkName,
                        schemaName, filterColsForTable, planCriticalColsForTable,
                        fkCol2Values, allFk2TableSize, seqTrackerHolder, tableSize);
                populateKeyTime += System.currentTimeMillis() - startPopulatePK;
                Map<String, Object[]> finalizedPrimaryKeyOutputs =
                        captureFinalizedPrimaryKeyOutputs(schemaName, pkStatusChainIndexes, keyData, range);
                finalizeGenericReferenceSnapshots(schemaName, allChains, statusVectorOfEachRow, range,
                        finalizedPrimaryKeyOutputs);

                // 组合外键列数据和主键列数据
	                IntStream.range(0, keyData.length).parallel().forEach(index -> {
	                    StringBuilder row = keyData[index];
	                    for (String fkColumnName : allFk2TableSize.keySet()) {
                            if (materializedGenericLocalCols.contains(fkColumnName)) {
                                row.append(formatMaterializedLocalColumnOutput(fkColumnName, index))
                                        .append(DataExportConstants.FIELD_DELIMITER_CHAR);
                                continue;
                            }
                            long[] values = fkCol2Values.get(fkColumnName);
                            if (values == null) {
                                throw new IllegalStateException("Missing FK values for output column " + fkColumnName);
                            }
                            row.append(formatForeignKeyOutput(fkColumnName, values[index]))
                                    .append(DataExportConstants.FIELD_DELIMITER_CHAR);
	                    }
	                });
                //转换为字符串准备输出
                String[] data = ColumnManager.getInstance().generateAttRows(range);
                dataWriter.addWriteTask(schemaName, keyData, data);
                batchStart += range + stepRange;
            }
            freeMemory = Math.min(freeMemory, runtime.freeMemory());
            computeStatusVectorTime += Arrays.stream(fkGenerators).mapToLong(FkGenerator::getConstructHistogram).sum();
            populateKeyTime += Arrays.stream(fkGenerators).mapToLong(FkGenerator::getPopulateFKTime).sum();
            solveCPTime += Arrays.stream(fkGenerators).mapToLong(FkGenerator::getSolveCPTime).sum();
            // Free captured composite reference tuples once the last consumer table finishes.
            final int finishedIdx = currentTableIdx;
            refLastConsumerIdx.entrySet().removeIf(e -> {
                if (e.getValue() <= finishedIdx) {
                    refTableCaptures.remove(e.getKey());
                    refCaptureLookup.remove(e.getKey());
                    return true;
                }
                return false;
            });
        }
        logger.info("GN:{}", generateNonKeyTime);
        logger.info("CS:{}", computeStatusVectorTime);
        logger.info("CP:{}", solveCPTime);
        logger.info("PK:{}", populateKeyTime);
        logger.info("total time: {}", System.currentTimeMillis() - start);
        logger.info("used memory (MB): {}", (runtime.totalMemory() - freeMemory) / 1024 / 1024);
        if (dataWriter.waitWriteFinish()) {
            logger.info("Output table data completed");
        }
        return 0;
        } finally {
            PkDomainMapper.clear();
        }
    }

    /**
     * 递归查找并修正所有UniVarFilterOperation的参数
     */
    private void findAndAmendUniVarFilters(ruc.db.generator.constraintchain.filter.BoolExprNode node) {
        if (node instanceof UniVarFilterOperation uniFilter) {
            uniFilter.amendParameters();
        } else if (node instanceof ruc.db.generator.constraintchain.filter.operation.MultiVarFilterOperation) {
            // MultiVarFilterOperation也可能需要amend，但这里先只处理UniVar
        } else if (node instanceof ruc.db.generator.constraintchain.filter.LogicNode logicNode) {
            // 递归处理逻辑节点的所有子节点
            for (ruc.db.generator.constraintchain.filter.BoolExprNode child : logicNode.getChildren()) {
                findAndAmendUniVarFilters(child);
            }
        }
        // 其他类型的节点不需要处理
    }

    /**
     * 测试方法：基于实际数据重新估计ACC参数（硬编码四个约束）
     * 输出参数值供手动替换到JSON文件中
     * 
     * @param range 数据量
     */
    private void testReestimateAccParametersFromActualData(int range) {
        logger.info("═══════════════════════════════════════════════════════════════");
        logger.info("开始基于实际数据重新估计ACC参数（测试模式）");
        logger.info("数据量: {}", range);
        
        try {
            // 获取列的实际数据（sampleSize = -1 表示使用实际数据）
            double[] receiptdateData = ColumnManager.getInstance().calculate("public.lineitem.l_receiptdate", -1);
            double[] commitdateData = ColumnManager.getInstance().calculate("public.lineitem.l_commitdate", -1);
            double[] shipdateData = ColumnManager.getInstance().calculate("public.lineitem.l_shipdate", -1);
            
            // 确保数据长度匹配
            int actualLength = Math.min(Math.min(receiptdateData.length, commitdateData.length), shipdateData.length);
            actualLength = Math.min(actualLength, range);
            
            logger.info("获取的实际数据长度: l_receiptdate={}, l_commitdate={}, l_shipdate={}, 使用长度={}", 
                       receiptdateData.length, commitdateData.length, shipdateData.length, actualLength);
            
            // 计算差值向量
            double[] diff1 = new double[actualLength]; // l_receiptdate - l_commitdate
            double[] diff2 = new double[actualLength]; // l_commitdate - l_receiptdate
            double[] diff3 = new double[actualLength]; // l_shipdate - l_commitdate
            
            int nanCount1 = 0, nanCount2 = 0, nanCount3 = 0;
            for (int i = 0; i < actualLength; i++) {
                diff1[i] = receiptdateData[i] - commitdateData[i];
                diff2[i] = commitdateData[i] - receiptdateData[i];
                diff3[i] = shipdateData[i] - commitdateData[i];
                
                if (Double.isNaN(diff1[i])) nanCount1++;
                if (Double.isNaN(diff2[i])) nanCount2++;
                if (Double.isNaN(diff3[i])) nanCount3++;
            }
            
            logger.info("差值向量统计:");
            logger.info("  diff1 (l_receiptdate - l_commitdate): NaN={}/{}", nanCount1, actualLength);
            logger.info("  diff2 (l_commitdate - l_receiptdate): NaN={}/{}", nanCount2, actualLength);
            logger.info("  diff3 (l_shipdate - l_commitdate): NaN={}/{}", nanCount3, actualLength);
            
            // 过滤NaN值
            double[] diff1Valid = Arrays.stream(diff1).filter(d -> !Double.isNaN(d) && !Double.isInfinite(d)).toArray();
            double[] diff2Valid = Arrays.stream(diff2).filter(d -> !Double.isNaN(d) && !Double.isInfinite(d)).toArray();
            double[] diff3Valid = Arrays.stream(diff3).filter(d -> !Double.isNaN(d) && !Double.isInfinite(d)).toArray();
            
            logger.info("过滤NaN后有效数据: diff1={}, diff2={}, diff3={}", 
                       diff1Valid.length, diff2Valid.length, diff3Valid.length);
            
            if (diff1Valid.length == 0 || diff2Valid.length == 0 || diff3Valid.length == 0) {
                logger.error("有效数据不足，无法重新估计参数");
                return;
            }
            
            // 约束1: l_receiptdate - l_commitdate > param
            // ConstraintChainNode的目标概率: 0.6320880021 (63.21%)
            // 对于GT操作符：P(x > param) = 0.6320880021
            // 所以应该选择(1 - 0.6320880021)分位数，即36.79%分位数
            Arrays.sort(diff1Valid);
            BigDecimal prob1 = new BigDecimal("0.6320880021");
            BigDecimal adjustedProb1 = BigDecimal.ONE.subtract(prob1); // 0.3679119979
            int pos1 = adjustedProb1.multiply(BigDecimal.valueOf(diff1Valid.length))
                .setScale(0, RoundingMode.HALF_UP).intValue();
            pos1 = Math.min(pos1, diff1Valid.length - 1);
            double param1 = diff1Valid[pos1];
            
            // ★★★ 验证：检查有多少数据大于param1 ★★★
            int countGreater = 0;
            for (double v : diff1Valid) {
                if (v > param1) countGreater++;
            }
            double actualRatio = (double) countGreater / diff1Valid.length;
            logger.info("约束1参数估计验证: 参数值={} (位置={}), 大于参数的数据占比={}, 期望占比={}", 
                       param1, pos1, actualRatio, prob1.doubleValue());
            
            // ★★★ 如果实际占比远小于期望，说明参数值太大，需要选择更小的值 ★★★
            if (actualRatio < prob1.doubleValue() * 0.9) {
                // 选择更小的参数值，从大到小的角度就是选择更小位置
                int newPos = adjustedProb1.multiply(BigDecimal.valueOf(diff1Valid.length))
                    .setScale(0, RoundingMode.HALF_UP).intValue();
                newPos = Math.min(newPos, diff1Valid.length - 1);
                param1 = diff1Valid[newPos];
                logger.warn("约束1参数调整: 原参数值太大（实际占比={}% < 期望{}%），调整为={} (位置={})", 
                           actualRatio * 100, prob1.doubleValue() * 100, param1, newPos);
            }
            long param1Internal = (long) (param1 * CommonUtils.SAMPLE_DOUBLE_PRECISION);
            long param1Days = param1Internal / CommonUtils.SAMPLE_DOUBLE_PRECISION;
            String param1Value = "interval '" + param1Days + "' day";
            
            // 约束2: l_commitdate - l_receiptdate < param, 概率 0.6320880021
            Arrays.sort(diff2Valid);
            BigDecimal prob2 = new BigDecimal("0.6320880021");
            int pos2 = prob2.multiply(BigDecimal.valueOf(diff2Valid.length))
                .setScale(0, RoundingMode.HALF_UP).intValue();
            pos2 = Math.min(pos2, diff2Valid.length - 1);
            double param2 = diff2Valid[pos2];
            long param2Internal = (long) (param2 * CommonUtils.SAMPLE_DOUBLE_PRECISION);
            long param2Days = param2Internal / CommonUtils.SAMPLE_DOUBLE_PRECISION;
            String param2Value = "interval '" + param2Days + "' day";
            
            // 约束3: l_commitdate - l_receiptdate < param, 概率 1.0
            // 注意：约束2和约束3使用相同的差值向量diff2，但概率不同
            int pos3 = diff2Valid.length - 1; // 概率1.0选择最大值（最后一个位置）
            double param3 = diff2Valid[pos3];
            long param3Internal = (long) (param3 * CommonUtils.SAMPLE_DOUBLE_PRECISION);
            long param3Days = param3Internal / CommonUtils.SAMPLE_DOUBLE_PRECISION;
            String param3Value = "interval '" + param3Days + "' day";
            
            // 约束4: l_shipdate - l_commitdate < param, 概率 1.0
            Arrays.sort(diff3Valid);
            int pos4 = diff3Valid.length - 1; // 概率1.0选择最大值（最后一个位置）
            double param4 = diff3Valid[pos4];
            long param4Internal = (long) (param4 * CommonUtils.SAMPLE_DOUBLE_PRECISION);
            long param4Days = param4Internal / CommonUtils.SAMPLE_DOUBLE_PRECISION;
            String param4Value = "interval '" + param4Days + "' day";
            
            // 输出结果
            logger.info("");
            logger.info("═══════════════════════════════════════════════════════════════");
            logger.info("ACC 参数重新估计结果（基于实际数据，手动替换使用）");
            logger.info("═══════════════════════════════════════════════════════════════");
            logger.info("约束1: public.lineitem.l_receiptdate - public.lineitem.l_commitdate > param");
            logger.info("  目标概率(ConstraintChainNode): 0.6320880021 (63.21%)");
            logger.info("  估计参数: {} (internalValue: {}, days: {})", param1Value, param1Internal, param1Days);
            logger.info("  用于JSON: \"data\": {}, \"dataValue\": \"{}\"", param1Internal, param1Value);
            logger.info("  参数ID: 68 (文件: 21_1.sql.json)");
            logger.info("");
            logger.info("约束2: public.lineitem.l_commitdate - public.lineitem.l_receiptdate < param");
            logger.info("  概率: 0.6320880021");
            logger.info("  估计参数: {} (internalValue: {}, days: {})", param2Value, param2Internal, param2Days);
            logger.info("  用于JSON: \"data\": {}, \"dataValue\": \"{}\"", param2Internal, param2Value);
            logger.info("  参数ID: 90");
            logger.info("");
            logger.info("约束3: public.lineitem.l_commitdate - public.lineitem.l_receiptdate < param");
            logger.info("  概率: 1.0");
            logger.info("  估计参数: {} (internalValue: {}, days: {})", param3Value, param3Internal, param3Days);
            logger.info("  用于JSON: \"data\": {}, \"dataValue\": \"{}\"", param3Internal, param3Value);
            logger.info("  参数ID: 10");
            logger.info("");
            logger.info("约束4: public.lineitem.l_shipdate - public.lineitem.l_commitdate < param");
            logger.info("  概率: 1.0");
            logger.info("  估计参数: {} (internalValue: {}, days: {})", param4Value, param4Internal, param4Days);
            logger.info("  用于JSON: \"data\": {}, \"dataValue\": \"{}\"", param4Internal, param4Value);
            logger.info("  参数ID: 11");
            logger.info("═══════════════════════════════════════════════════════════════");
            
            // ★★★ 输出数据文件到logs目录 ★★★
            // outputAccConstraintDataFiles(configPath, receiptdateData, commitdateData, shipdateData, 
            //                             diff1, diff2, diff3, diff1Valid, diff2Valid, diff3Valid, actualLength);
            
        } catch (Exception e) {
            logger.error("ACC参数重新估计失败: {}", e.getMessage(), e);
        }
    }
    
    /**
     * 输出ACC约束的详细数据文件
     */
    private void outputAccConstraintDataFiles(String configPath, double[] receiptdateData, double[] commitdateData, 
                                             double[] shipdateData, double[] diff1, double[] diff2, double[] diff3,
                                             double[] diff1Valid, double[] diff2Valid, double[] diff3Valid, int actualLength) {
        try {
            // 创建logs目录
            String logsDir = configPath + "/logs";
            File logsDirFile = new File(logsDir);
            if (!logsDirFile.exists()) {
                logsDirFile.mkdirs();
            }
            
            // 获取原始数据（通过反射访问columnActualData）
            Object[] receiptdateRaw = getColumnActualData("public.lineitem.l_receiptdate");
            Object[] commitdateRaw = getColumnActualData("public.lineitem.l_commitdate");
            Object[] shipdateRaw = getColumnActualData("public.lineitem.l_shipdate");
            
            // 输出约束1的数据文件: l_receiptdate - l_commitdate > param
            outputConstraintDataFile(logsDir + "/acc_constraint_1_data.csv",
                "约束1: l_receiptdate - l_commitdate > param",
                receiptdateRaw, commitdateRaw, null, diff1, diff1Valid, actualLength, "l_receiptdate", "l_commitdate", null);
            
            // 输出约束2的数据文件: l_commitdate - l_receiptdate < param
            outputConstraintDataFile(logsDir + "/acc_constraint_2_data.csv",
                "约束2: l_commitdate - l_receiptdate < param",
                commitdateRaw, receiptdateRaw, null, diff2, diff2Valid, actualLength, "l_commitdate", "l_receiptdate", null);
            
            // 输出约束3的数据文件: l_commitdate - l_receiptdate < param (与约束2相同，但概率不同)
            outputConstraintDataFile(logsDir + "/acc_constraint_3_data.csv",
                "约束3: l_commitdate - l_receiptdate < param (概率1.0)",
                commitdateRaw, receiptdateRaw, null, diff2, diff2Valid, actualLength, "l_commitdate", "l_receiptdate", null);
            
            // 输出约束4的数据文件: l_shipdate - l_commitdate < param
            outputConstraintDataFile(logsDir + "/acc_constraint_4_data.csv",
                "约束4: l_shipdate - l_commitdate < param",
                shipdateRaw, commitdateRaw, null, diff3, diff3Valid, actualLength, "l_shipdate", "l_commitdate", null);
            
            logger.info("ACC约束数据文件已输出到: {}", logsDir);
            
        } catch (Exception e) {
            logger.error("输出ACC约束数据文件失败: {}", e.getMessage(), e);
        }
    }
    
    /**
     * 通过反射获取列的columnActualData
     */
    private Object[] getColumnActualData(String columnName) {
        try {
            ruc.db.schema.Column column = ColumnManager.getInstance().getColumn(columnName);
            if (column == null) {
                logger.warn("列 {} 不存在", columnName);
                return null;
            }
            
            Field field = ruc.db.schema.Column.class.getDeclaredField("columnActualData");
            field.setAccessible(true);
            return (Object[]) field.get(column);
        } catch (Exception e) {
            logger.warn("获取列 {} 的columnActualData失败: {}", columnName, e.getMessage());
            return null;
        }
    }
    
    /**
     * 输出单个约束的数据文件
     */
    private void outputConstraintDataFile(String filePath, String header, Object[] col1Raw, Object[] col2Raw, Object[] col3Raw,
                                         double[] diff, double[] diffValid, int actualLength,
                                         String col1Name, String col2Name, String col3Name) {
        try (PrintWriter writer = new PrintWriter(new FileWriter(filePath))) {
            // 写入表头
            writer.println("# " + header);
            if (col3Name != null) {
                writer.println("# 列: " + col1Name + ", " + col2Name + ", " + col3Name + ", diff, diff_sorted");
                writer.println(col1Name + "," + col2Name + "," + col3Name + ",diff,diff_sorted");
            } else {
                writer.println("# 列: " + col1Name + ", " + col2Name + ", diff, diff_sorted");
                writer.println(col1Name + "," + col2Name + ",diff,diff_sorted");
            }
            
            // 将diffValid排序（从小到大）
            double[] diffSorted = Arrays.copyOf(diffValid, diffValid.length);
            Arrays.sort(diffSorted);
            
            // 写入原始数据（只写入有效数据，排除NaN）
            int validIndex = 0; // 有效数据的索引（用于访问排序后的数组）
            for (int i = 0; i < actualLength; i++) {
                if (Double.isNaN(diff[i]) || Double.isInfinite(diff[i])) {
                    continue; // 跳过NaN和Infinity
                }
                
                // 格式化原始数据
                String col1Str = formatColumnValue(col1Raw != null && i < col1Raw.length ? col1Raw[i] : null);
                String col2Str = formatColumnValue(col2Raw != null && i < col2Raw.length ? col2Raw[i] : null);
                String col3Str = col3Name != null ? formatColumnValue(col3Raw != null && i < col3Raw.length ? col3Raw[i] : null) : "";
                
                // 写入数据行：原始数据列、计算差值、排序后的差值（对应有效数据索引位置）
                if (col3Name != null) {
                    writer.printf("%s,%s,%s,%.6f,%.6f%n", col1Str, col2Str, col3Str, diff[i], 
                                validIndex < diffSorted.length ? diffSorted[validIndex] : diff[i]);
                } else {
                    writer.printf("%s,%s,%.6f,%.6f%n", col1Str, col2Str, diff[i], 
                                validIndex < diffSorted.length ? diffSorted[validIndex] : diff[i]);
                }
                validIndex++;
            }
            
            logger.info("已输出约束数据文件: {} ({} 行有效数据)", filePath, diffValid.length);
            
        } catch (Exception e) {
            logger.error("输出约束数据文件 {} 失败: {}", filePath, e.getMessage(), e);
        }
    }
    
    /**
     * 格式化列值为字符串
     */
    private String formatColumnValue(Object value) {
        if (value == null) {
            return "NULL";
        }
        
        if (value instanceof java.time.LocalDate) {
            return ((java.time.LocalDate) value).toString();
        } else if (value instanceof java.time.LocalDateTime) {
            return ((java.time.LocalDateTime) value).toString();
        } else if (value instanceof String) {
            return (String) value;
        } else {
            return value.toString();
        }
    }

    /**
     * 递归查找并输出所有ACC约束的参数值（用于诊断）
     */
    private void logLoadedAccParameters(List<ConstraintChain> chains, String schemaName) {
        logger.info("═══════════════════════════════════════════════════════════════");
        logger.info("加载的ACC参数值（表: {}）", schemaName);
        logger.info("═══════════════════════════════════════════════════════════════");
        
        int accCount = 0;
        for (ConstraintChain chain : chains) {
            for (ConstraintChainNode node : chain.getNodes()) {
                if (node instanceof ConstraintChainFilterNode filterNode) {
                    accCount = collectAndLogAccParameters(filterNode.getRoot(), accCount);
                }
            }
        }
        
        if (accCount == 0) {
            logger.info("未找到ACC约束");
        }
        logger.info("═══════════════════════════════════════════════════════════════");
    }

    /**
     * 递归收集并输出ACC参数
     */
    private int collectAndLogAccParameters(BoolExprNode node, int accIndex) {
        if (node instanceof MultiVarFilterOperation accOp) {
            Parameter param = accOp.getParameters().getFirst();
            String arithmeticTreeStr = accOp.getArithmeticTree().toString();
            long paramData = param.getData();
            String paramDataValue = param.getDataValue();
            long paramDays = paramData / CommonUtils.SAMPLE_DOUBLE_PRECISION;
            double paramValue = (double) paramData / CommonUtils.SAMPLE_DOUBLE_PRECISION;
            
            logger.info("ACC[{}]: 表达式: {}, 操作符: {}, 参数ID: {}, data: {}, dataValue: \"{}\", 天数: {}, 数值: {}", 
                       accIndex, arithmeticTreeStr, accOp.getOperator().toString(), param.getId(), 
                       paramData, paramDataValue, paramDays, paramValue);
            return accIndex + 1;
        } else if (node instanceof LogicNode logicNode) {
            for (BoolExprNode child : logicNode.getChildren()) {
                accIndex = collectAndLogAccParameters(child, accIndex);
            }
        }
        return accIndex;
    }
}
