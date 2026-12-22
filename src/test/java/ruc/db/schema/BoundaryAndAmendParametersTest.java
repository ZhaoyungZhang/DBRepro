package ruc.db.schema;

import org.junit.jupiter.api.Test;
import ruc.db.generator.constraintchain.filter.Parameter;
import ruc.db.generator.constraintchain.filter.operation.CompareOperator;
import ruc.db.generator.constraintchain.filter.operation.UniVarFilterOperation;
import ruc.db.utils.exception.TouchstoneException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundaryAndAmendParametersTest {

    private static String uniqueCol(String suffix) {
        return "test.ba." + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "_" + suffix;
    }

    private static EnhancedColumnStatistics intStats(String colName, List<String> mcvs, List<Double> freqs,
                                                     String minValue, String maxValue) {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName(colName);
        stats.setTableName("t");
        stats.setDataType("integer");
        stats.setMostCommonValues(new ArrayList<>(mcvs));
        stats.setMostCommonFrequencies(new ArrayList<>(freqs));
        stats.setMcvCount(mcvs.size());
        stats.setMinValue(minValue);
        stats.setMaxValue(maxValue);
        stats.setTableSize(1000L);
        return stats;
    }

    @Test
    void amendParameters_multipleValuesUseDataIndexAndVirtualKey() throws TouchstoneException {
        String colName = uniqueCol("d_year");
        Column column = new Column(ColumnType.INTEGER);
        column.init();
        column.buildCDFFromStatistics(intStats("d_year",
                List.of("1992", "1993", "1996", "1998"),
                List.of(0.25, 0.25, 0.25, 0.25),
                "1992", "1998"));
        ColumnCDF.ParameterConstraint pc = new ColumnCDF.ParameterConstraint("1998", new BigDecimal("0.0027"), CompareOperator.EQ);
        pc.addValue("1993", new BigDecimal("0.1428"), CompareOperator.EQ);
        pc.addValue("1996", new BigDecimal("0.2852"), CompareOperator.EQ);
        column.getColumnCDF().setParameterConstraint(pc);
        column.getDataIndex2ActualValue().put(3L, "1993");
        column.getDataIndex2ActualValue().put(-42L, "1996");
        ColumnManager.getInstance().addColumn(colName, column);

        Parameter p1 = new Parameter();
        p1.setId(10);
        p1.setData(3L);
        UniVarFilterOperation op1 = new UniVarFilterOperation(colName, CompareOperator.EQ, List.of(p1));
        op1.setProbability(new BigDecimal("0.1428"));
        op1.amendParameters();
        assertEquals("1993", p1.getDataValue());

        Parameter p2 = new Parameter();
        p2.setId(42);
        p2.setData(-1L);
        UniVarFilterOperation op2 = new UniVarFilterOperation(colName, CompareOperator.EQ, List.of(p2));
        op2.setProbability(new BigDecimal("0.2852"));
        op2.amendParameters();
        assertEquals("1996", p2.getDataValue());
    }

    @Test
    void resolveDomainBoundaryValue_integerAndDateAndVarchar() {
        Column intCol = new Column(ColumnType.INTEGER);
        intCol.init();
        intCol.buildCDFFromStatistics(intStats("lo_quantity", List.of("1", "50"), List.of(0.5, 0.5), null, null));
        assertEquals("51", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.LE, true));
        assertEquals("51", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.LT, true));
        assertEquals("0", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.GE, true));
        assertEquals("0", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.GT, true));
        assertEquals("0", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.LE, false));
        assertEquals("0", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.LT, false));
        assertEquals("51", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.GE, false));
        assertEquals("51", ColumnManager.resolveDomainBoundaryValue(intCol, CompareOperator.GT, false));

        // Float-formatted integer stats (e.g., from PG metadata) must normalize to exact integer strings.
        Column intFloatStatsCol = new Column(ColumnType.INTEGER);
        intFloatStatsCol.init();
        intFloatStatsCol.buildCDFFromStatistics(intStats("lo_quantity", List.of("1", "50"), List.of(0.5, 0.5), "1.0", "50.0"));
        assertEquals("51", ColumnManager.resolveDomainBoundaryValue(intFloatStatsCol, CompareOperator.LE, true));
        assertEquals("51", ColumnManager.resolveDomainBoundaryValue(intFloatStatsCol, CompareOperator.LT, true));
        assertEquals("0", ColumnManager.resolveDomainBoundaryValue(intFloatStatsCol, CompareOperator.GE, true));
        assertEquals("0", ColumnManager.resolveDomainBoundaryValue(intFloatStatsCol, CompareOperator.GT, true));

        EnhancedColumnStatistics dateStats = new EnhancedColumnStatistics();
        dateStats.setColumnName("d_date");
        dateStats.setDataType("date");
        dateStats.setMinValue("1992-01-01");
        dateStats.setMaxValue("1998-12-31");
        Column dateCol = new Column(ColumnType.DATE);
        dateCol.init();
        dateCol.buildCDFFromStatistics(dateStats);
        assertEquals("1999-01-01", ColumnManager.resolveDomainBoundaryValue(dateCol, CompareOperator.LT, true));
        assertEquals("1999-01-01", ColumnManager.resolveDomainBoundaryValue(dateCol, CompareOperator.LE, true));
        assertEquals("1991-12-31", ColumnManager.resolveDomainBoundaryValue(dateCol, CompareOperator.GT, true));
        assertEquals("1991-12-31", ColumnManager.resolveDomainBoundaryValue(dateCol, CompareOperator.GE, true));

        EnhancedColumnStatistics strStats = new EnhancedColumnStatistics();
        strStats.setColumnName("s_name");
        strStats.setDataType("varchar");
        strStats.setMinValue("AAA");
        strStats.setMaxValue("ZZZ");
        Column strCol = new Column(ColumnType.VARCHAR);
        strCol.init();
        strCol.buildCDFFromStatistics(strStats);
        assertEquals("ZZZ~", ColumnManager.resolveDomainBoundaryValue(strCol, CompareOperator.LE, true));
        assertEquals("ZZZ~", ColumnManager.resolveDomainBoundaryValue(strCol, CompareOperator.LT, true));
        assertEquals("", ColumnManager.resolveDomainBoundaryValue(strCol, CompareOperator.GE, true));
        assertEquals("", ColumnManager.resolveDomainBoundaryValue(strCol, CompareOperator.GT, true));
    }

    @Test
    void applyUniVarConstraint_boundaryRangeUsesDomainBoundaryWithoutRecording() throws TouchstoneException {
        String colName = uniqueCol("lo_quantity");
        Column column = new Column(ColumnType.INTEGER);
        column.init();
        List<String> mcvs = new ArrayList<>();
        List<Double> freqs = new ArrayList<>();
        for (int v = 1; v <= 50; v++) {
            mcvs.add(Integer.toString(v));
            freqs.add(0.02);
        }
        column.buildCDFFromStatistics(intStats(colName, mcvs, freqs, "1", "50"));
        ColumnManager.getInstance().addColumn(colName, column);

        Parameter p = new Parameter();
        p.setId(7);
        p.setData(70L);
        ColumnManager.getInstance().applyUniVarConstraint(colName, BigDecimal.ONE, CompareOperator.LT, List.of(p));

        assertEquals("51", p.getDataValue());
        long expectedKey = p.getData() == -1 ? -(long) p.getId() : p.getData();
        assertEquals("51", column.getDataIndex2ActualValue().get(expectedKey));
        assertTrue(column.getColumnCDF().getParameterConstraint() == null
                || column.getColumnCDF().getParameterConstraint().selectedValues.isEmpty());
    }

    @Test
    void shuffleArrayInPlace_preservesMultiset() {
        Object[] arr = new Object[1000];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = i / 100;
        }
        Object[] before = arr.clone();
        Column.shuffleArrayInPlace(arr);
        assertFalse(Arrays.equals(before, arr));
        int[] cBefore = new int[10];
        int[] cAfter = new int[10];
        for (int i = 0; i < arr.length; i++) {
            cBefore[(Integer) before[i]]++;
            cAfter[(Integer) arr[i]]++;
        }
        assertTrue(Arrays.equals(cBefore, cAfter));
    }

    @Test
    void uniqueHistogramOnlyColumn_assignsDistinctValuesForEqualProbabilities() throws TouchstoneException {
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.nation.n_name");
        stats.setTableName("public.nation");
        stats.setDataType("bpchar");
        stats.setNdistinct(-1.0);
        stats.setTableSize(25L);
        stats.setHistogramBounds(List.of("ALGERIA", "ARGENTINA", "BRAZIL", "CANADA", "EGYPT", "ETHIOPIA"));

        Column col = new Column(ColumnType.VARCHAR);
        col.init();
        col.buildCDFFromStatistics(stats);
        String colName = uniqueCol("n_name");
        ColumnManager.getInstance().addColumn(colName, col);

        Parameter p1 = new Parameter(); p1.setId(101); p1.setData(1L);
        Parameter p2 = new Parameter(); p2.setId(102); p2.setData(1L);
        Parameter p3 = new Parameter(); p3.setId(103); p3.setData(1L);
        ColumnManager.getInstance().resetInstantiationValueCaches();
        ColumnManager.getInstance().applyUniVarConstraint(colName, new BigDecimal("0.04"), CompareOperator.EQ, List.of(p1));
        ColumnManager.getInstance().applyUniVarConstraint(colName, new BigDecimal("0.04"), CompareOperator.EQ, List.of(p2));
        ColumnManager.getInstance().applyUniVarConstraint(colName, new BigDecimal("0.04"), CompareOperator.EQ, List.of(p3));

        java.util.Set<String> picked = new java.util.HashSet<>(List.of(p1.getDataValue(), p2.getDataValue(), p3.getDataValue()));
        assertEquals(3, picked.size(), "Expected 3 distinct values on unique-like column, got " + picked);
    }
}
