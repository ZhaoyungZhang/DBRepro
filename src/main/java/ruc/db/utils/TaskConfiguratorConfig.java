package ruc.db.utils;

/**
 * TaskConfigurator 相关配置（POJO），本身不包含日志输出；双语日志在 {@code TaskConfigurator} 命令与
 * {@link ruc.db.analyzer.SchemaStatsExtractor} 等入口中通过 {@link ruc.db.LanguageManager} 处理。
 *
 * @author qingshuai.wang
 */
public class TaskConfiguratorConfig {
    private DatabaseConnectorConfig databaseConnectorConfig;
    private String resultDirectory;
    private String queriesDirectory;
    private Double skipNodeThreshold = 0.01;
    private String defaultSchemaName;
    /** 单个 EXPLAIN JSON 绝对路径（与 --local-plan-json 一致） */
    private String localPlanJson;
    /** 目录：每个查询 &lt;stem&gt;_plan.json */
    private String localPlanJsonDir;
    /**
     * RSGen 导出的 enhanced_column_statistics.json。
     * prepare 优先从该文件读取表大小、主键标记和列分布，避免再次扫描源表。
     */
    private String statisticsPath;

    public String getLocalPlanJson() {
        return localPlanJson;
    }

    public void setLocalPlanJson(String localPlanJson) {
        this.localPlanJson = localPlanJson;
    }

    public String getLocalPlanJsonDir() {
        return localPlanJsonDir;
    }

    public void setLocalPlanJsonDir(String localPlanJsonDir) {
        this.localPlanJsonDir = localPlanJsonDir;
    }

    public String getStatisticsPath() {
        return statisticsPath;
    }

    public void setStatisticsPath(String statisticsPath) {
        this.statisticsPath = statisticsPath;
    }

    public String getDefaultSchemaName() {
        return defaultSchemaName;
    }

    public void setDefaultSchemaName(String defaultSchemaName) {
        this.defaultSchemaName = defaultSchemaName;
    }

    public DatabaseConnectorConfig getDatabaseConnectorConfig() {
        return databaseConnectorConfig;
    }

    public void setDatabaseConnectorConfig(DatabaseConnectorConfig databaseConnectorConfig) {
        this.databaseConnectorConfig = databaseConnectorConfig;
    }

    public String getResultDirectory() {
        return resultDirectory;
    }

    public void setResultDirectory(String resultDirectory) {
        this.resultDirectory = resultDirectory;
    }

    public String getQueriesDirectory() {
        return queriesDirectory;
    }

    public void setQueriesDirectory(String queriesDirectory) {
        this.queriesDirectory = queriesDirectory;
    }

    public Double getSkipNodeThreshold() {
        return skipNodeThreshold;
    }

    public void setSkipNodeThreshold(Double skipNodeThreshold) {
        this.skipNodeThreshold = skipNodeThreshold;
    }
}
