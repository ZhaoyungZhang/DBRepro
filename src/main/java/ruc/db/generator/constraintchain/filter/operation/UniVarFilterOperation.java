package ruc.db.generator.constraintchain.filter.operation;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import ruc.db.generator.constraintchain.filter.BoolExprType;
import ruc.db.generator.constraintchain.filter.Parameter;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnCDF;
import ruc.db.schema.ColumnManager;
import ruc.db.schema.TableManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static ruc.db.generator.constraintchain.filter.operation.CompareOperator.*;


/**
 * @author wangqingshuai
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class UniVarFilterOperation extends AbstractFilterOperation {
    private static final Logger logger = LoggerFactory.getLogger(UniVarFilterOperation.class);
    
    protected String canonicalColumnName;

    @JsonIgnore
    private List<UniVarFilterOperation> disjointEqGroup;

    @JsonIgnore
    private BigDecimal disjointEqGroupTotalProbability;

    public UniVarFilterOperation() {
        super(null);
    }

    public UniVarFilterOperation(String canonicalColumnName, CompareOperator operator, List<Parameter> parameters) {
        super(operator);
        this.canonicalColumnName = canonicalColumnName;
        this.parameters = parameters;
    }

    public void amendParameters() {
        Column column = ColumnManager.getInstance().getColumn(canonicalColumnName);
        if (column == null) {
            logger.warn("列 {} 不存在，无法修正参数", canonicalColumnName);
            return;
        }
        
        // ★★★ 关键修复：对于使用CDF的列，完全跳过（值已经是实际值，不需要虚拟索引调整）★★★
        // amendParameters() 的设计初衷是为原始Mirage的虚拟索引系统服务的（左开右闭区间调整）
        // 对于CDF列，值已经是数据库的真实值，不需要这种调整
        if (column.hasCDF()) {
            ColumnCDF.ParameterConstraint pc = column.getColumnCDF() != null
                    ? column.getColumnCDF().getParameterConstraint() : null;
            List<String> matchingCdfKeys = findAllConstraintValuesForOperator(pc, operator);
            boolean isBoundaryProbability = probability != null
                    && (probability.compareTo(BigDecimal.ZERO) == 0 || probability.compareTo(BigDecimal.ONE) == 0);
            for (Parameter parameter : parameters) {
                boolean needRecover = parameter.getDataValue() == null || parameter.getDataValue().isEmpty();
                // applyConstraint/finalizeParameterValues 已经为当前谓词选出了值时必须保留。
                // ParameterConstraint 是“列级”聚合结构，同一列的其它分支可能也有 EQ 值；
                // 仅按 operator 取第一个值会把当前分支的 C 错换成其它分支的 D。
                if (!needRecover) {
                    logger.info("CDF列 {} amendParameters: 保留当前谓词值 [{}]，parameterId={}，operator={}",
                            canonicalColumnName, parameter.getDataValue(), parameter.getId(), operator);
                    continue;
                }
                String mappedValue = lookupMappedValue(column, parameter);
                String chosen = null;
                if (matchingCdfKeys.size() == 1) {
                    if (mappedValue != null && !mappedValue.isEmpty() && isBoundaryProbability) {
                        chosen = formatLiteralForOperator(mappedValue, operator);
                        logger.debug("参数 ID {} (列 {}): 边界概率 {} 使用映射值 {} (dataIndex={})",
                                parameter.getId(), canonicalColumnName, probability, chosen, parameter.getData());
                    } else {
                        String cdfKey = matchingCdfKeys.get(0);
                        chosen = formatLiteralForOperator(cdfKey, operator);
                        logger.info("CDF列 {} amendParameters: {} 使用唯一 ParameterConstraint 键 [{}] → 评估字面量 [{}]（不使用 dataIndex 映射）",
                                canonicalColumnName, operator, cdfKey, chosen);
                    }
                } else if (mappedValue != null && !mappedValue.isEmpty()) {
                    chosen = formatLiteralForOperator(mappedValue, operator);
                    logger.debug("参数 ID {} (列 {}): 从映射恢复 dataValue={} (dataIndex={})",
                            parameter.getId(), canonicalColumnName, chosen, parameter.getData());
                } else if (!matchingCdfKeys.isEmpty()) {
                    String cdfKey = selectClosestConstraintKey(pc, matchingCdfKeys, probability);
                    chosen = formatLiteralForOperator(cdfKey, operator);
                    logger.info("CDF列 {} amendParameters: {} 映射缺失，按选择率 {} 从 {} 个 ParameterConstraint 键中选择 [{}] → [{}]",
                            canonicalColumnName, operator, probability, matchingCdfKeys.size(), cdfKey, chosen);
                }
                if (chosen != null) {
                    parameter.setDataValue(chosen);
                }
            }
            return;  // CDF列完全跳过，不进行边界调整
        }
        
        // 只对使用原始方法的列进行边界调整
        if (operator == GE || operator == LT) {
            for (Parameter parameter : parameters) {
                    parameter.setData(parameter.getData() + 1);
                    parameter.setDataValue(column.transferDataToValue(parameter.getData()));
            }
        }

        for (Parameter parameter : parameters) {
            if (parameter.getDataValue() == null || parameter.getDataValue().isEmpty()) {
                parameter.setDataValue(column.transferDataToValue(parameter.getData()));
            }
        }
    }

    @Override
    public boolean hasKeyColumn() {
        return TableManager.getInstance().isPrimaryKey(canonicalColumnName) || TableManager.getInstance().isForeignKey(canonicalColumnName);
    }

    @Override
    public void getColumn2ParameterBucket(Map<String, Map<String, List<Integer>>> column2Value2ParameterList) {
        if (operator != IN && operator != EQ) {
            return;
        }
        for (Parameter parameter : parameters) {
            String dataValue = parameter.getDataValue();
            if (column2Value2ParameterList.containsKey(canonicalColumnName)) {
                Map<String, List<Integer>> dataValue2ID = column2Value2ParameterList.get(canonicalColumnName);
                if (dataValue2ID.containsKey(dataValue)) {
                    List<Integer> idList = dataValue2ID.get(dataValue);
                    idList.add(parameter.getId());
                } else {
                    List<Integer> idList = new ArrayList<>();
                    idList.add(parameter.getId());
                    dataValue2ID.put(dataValue, idList);
                }
            } else {
                Map<String, List<Integer>> dataValue2ID = new HashMap<>();
                List<Integer> idList = new ArrayList<>();
                idList.add(parameter.getId());
                dataValue2ID.put(dataValue, idList);
                column2Value2ParameterList.put(canonicalColumnName, dataValue2ID);
            }
        }
    }

    @Override
    public BoolExprType getType() {
        return BoolExprType.UNI_FILTER_OPERATION;
    }

    public String getCanonicalColumnName() {
        return canonicalColumnName;
    }

    public void setCanonicalColumnName(String canonicalColumnName) {
        this.canonicalColumnName = canonicalColumnName;
    }

    @JsonIgnore
    public void setDisjointEqGroup(List<UniVarFilterOperation> group, BigDecimal totalProbability) {
        this.disjointEqGroup = group;
        this.disjointEqGroupTotalProbability = totalProbability;
    }

    @JsonIgnore
    public List<UniVarFilterOperation> getDisjointEqGroup() {
        return disjointEqGroup;
    }

    @JsonIgnore
    public BigDecimal getDisjointEqGroupTotalProbability() {
        return disjointEqGroupTotalProbability;
    }

    private static String lookupMappedValue(Column column, Parameter parameter) {
        Map<Long, String> mapping = column.getDataIndex2ActualValue();
        if (mapping == null || mapping.isEmpty()) {
            return null;
        }
        String value = mapping.get(parameter.getData());
        if ((value == null || value.isEmpty()) && parameter.getData() == -1 && parameter.getId() > 0) {
            value = mapping.get(-(long) parameter.getId());
        }
        return value;
    }

    private static String formatLiteralForOperator(String value, CompareOperator op) {
        if (value == null) {
            return null;
        }
        return (op == LIKE || op == NOT_LIKE) ? likePatternLiteralForEvaluate(value) : value;
    }

    private static List<String> findAllConstraintValuesForOperator(ColumnCDF.ParameterConstraint pc, CompareOperator op) {
        if (pc == null) {
            return List.of();
        }
        List<String> keys = collectConstraintValuesForExactOperator(pc, op);
        if (keys.isEmpty()) {
            if (op == LIKE || op == NE || op == NOT_IN) {
                keys = collectConstraintValuesForExactOperator(pc, EQ);
            } else if (op == NOT_LIKE) {
                keys = collectConstraintValuesForExactOperator(pc, LIKE);
            }
        }
        return keys;
    }

    private static List<String> collectConstraintValuesForExactOperator(ColumnCDF.ParameterConstraint pc, CompareOperator op) {
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        if (pc.valueToOperator != null) {
            for (Map.Entry<String, CompareOperator> e : pc.valueToOperator.entrySet()) {
                if (e.getValue() == op && e.getKey() != null) {
                    result.add(e.getKey());
                }
            }
        }
        if (pc.selectedValues != null) {
            for (String v : pc.selectedValues) {
                if (v != null && pc.getOperatorForValue(v) == op) {
                    result.add(v);
                }
            }
        }
        return new ArrayList<>(result);
    }

    private static String selectClosestConstraintKey(ColumnCDF.ParameterConstraint pc,
                                                       List<String> candidates,
                                                       BigDecimal targetProbability) {
        if (candidates.size() == 1 || targetProbability == null || pc == null || pc.valueToSelectivity == null) {
            return candidates.get(0);
        }
        String bestKey = candidates.get(0);
        BigDecimal bestDiff = null;
        for (String key : candidates) {
            BigDecimal sel = pc.valueToSelectivity.get(key);
            if (sel == null) {
                continue;
            }
            BigDecimal diff = sel.subtract(targetProbability).abs();
            if (bestDiff == null || diff.compareTo(bestDiff) < 0) {
                bestDiff = diff;
                bestKey = key;
            }
        }
        return bestKey;
    }

    /**
     * cdf 键无通配符时补成 {@code %key}，与常见 SQL {@code col LIKE '%514013202'} 一致；键已含 %/_ 则原样用于评估。
     */
    private static String likePatternLiteralForEvaluate(String cdfKey) {
        if (cdfKey == null) {
            return null;
        }
        if (cdfKey.indexOf('%') >= 0 || cdfKey.indexOf('_') >= 0) {
            return cdfKey;
        }
        return "%" + cdfKey;
    }

    @Override
    public String toString() {
        String parametersSQL;
        if (parameters.size() == 1) {
            parametersSQL = "'" + parameters.get(0).getDataValue() + "'";
        } else {
            parametersSQL = "('" + parameters.stream().map(Parameter::getDataValue).collect(Collectors.joining("','")) + "')";
        }
        return canonicalColumnName.split("\\.")[2] + CompareOperator.toSQL(operator) + parametersSQL;
    }

    /**
     * 初始化等值filter的参数
     */
    public void applyConstraint() {
        ColumnManager.getInstance().applyUniVarConstraint(canonicalColumnName, probability, operator, parameters);
    }

    @Override
    public boolean[] evaluate() {
        return ColumnManager.getInstance().evaluate(canonicalColumnName, operator, parameters);
    }

    @Override
    public List<String> getColumns() {
        return new ArrayList<>(List.of(canonicalColumnName));
    }

    @JsonIgnore
    @Override
    public boolean isDifferentTable(String tableName) {
        return !canonicalColumnName.contains(tableName);
    }

    @Override
    public BigDecimal getNullProbability() {
        return ColumnManager.getInstance().getNullPercentage(canonicalColumnName);
    }
}
