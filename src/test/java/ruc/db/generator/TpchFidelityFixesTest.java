package ruc.db.generator;

import org.junit.jupiter.api.Test;
import ruc.db.generator.constraintchain.filter.BoolExprNode;
import ruc.db.generator.constraintchain.filter.BoolExprType;
import ruc.db.generator.constraintchain.filter.LogicNode;
import ruc.db.generator.constraintchain.filter.Parameter;
import ruc.db.generator.constraintchain.filter.operation.AbstractFilterOperation;
import ruc.db.generator.constraintchain.filter.operation.CompareOperator;
import ruc.db.generator.constraintchain.filter.operation.UniVarFilterOperation;
import ruc.db.generator.constraintchain.join.ConstraintChainFkJoinNode;
import ruc.db.generator.constraintchain.join.ConstraintNodeJoinType;
import ruc.db.generator.constraintchain.join.JoinConstraintJoinModel;
import ruc.db.generator.joininfo.JoinStatus;
import ruc.db.generator.joininfo.MergedRuleTable;
import ruc.db.generator.joininfo.PkRange;
import ruc.db.rsgen.EnhancedStatsExtractor;
import ruc.db.rsgen.VarcharDataGenerator;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnCDF;
import ruc.db.schema.ColumnManager;
import ruc.db.schema.ColumnType;
import ruc.db.schema.EnhancedColumnStatistics;
import ruc.db.schema.Table;
import ruc.db.schema.TableManager;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

public class TpchFidelityFixesTest {

    private static void setColumnStats(Column col, EnhancedColumnStatistics stats) throws Exception {
        Field f = Column.class.getDeclaredField("statistics");
        f.setAccessible(true);
        f.set(col, stats);
    }

    @Test
    public void testColumnManagerGetNdvUsesStatsAndFkTableFallback() throws Exception {
        String parentTable = "public.t_ndv_parent";
        String childTable = "public.t_ndv_child";
        String fkCol = childTable + ".fk_id";
        String attrCol = childTable + ".attr_id";

        Table parent = new Table(List.of(parentTable + ".id"), 50_000L);
        parent.setPrimaryKeys(List.of(parentTable + ".id"));
        Table child = new Table(List.of(fkCol, attrCol), 200_000L);
        child.getForeignKeys().put(fkCol, parentTable + ".id");

        TableManager.getInstance().addSchema(parentTable, parent);
        TableManager.getInstance().addSchema(childTable, child);

        Column cFk = new Column(ColumnType.INTEGER);
        cFk.setRange(1L); // simulates stats mode where range wasn't initialized
        ColumnManager.getInstance().addColumn(fkCol, cFk);
        assertEquals(50_000, ColumnManager.getInstance().getNdv(fkCol),
                "FK with range=1 should fall back to referenced table size");

        EnhancedColumnStatistics fkStats = new EnhancedColumnStatistics();
        fkStats.setNdistinct(12_345.0);
        setColumnStats(cFk, fkStats);
        assertEquals(12_345, ColumnManager.getInstance().getNdv(fkCol),
                "Positive stats NDV > 1 should be returned");

        Column cAttr = new Column(ColumnType.INTEGER);
        cAttr.setRange(1L);
        EnhancedColumnStatistics negStats = new EnhancedColumnStatistics();
        negStats.setNdistinct(-0.25);
        setColumnStats(cAttr, negStats);
        ColumnManager.getInstance().addColumn(attrCol, cAttr);
        assertEquals(50_000, ColumnManager.getInstance().getNdv(attrCol),
                "Negative PG n_distinct should resolve relative to tableSize");
    }

    @Test
    public void testAggGroupKeyPreservesStringValuesInsteadOfOrdinals() throws Exception {
        Column col = new Column(ColumnType.VARCHAR);
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setMostCommonValues(List.of("1-URGENT", "2-HIGH", "3-MEDIUM", "4-NOT SPECIFIED", "5-LOW"));
        setColumnStats(col, stats);

        // Case 1: Already matches targetDistinct=5 -> untouched
        Object[] actual1 = new Object[]{"1-URGENT", "2-HIGH", "3-MEDIUM", "4-NOT SPECIFIED", "5-LOW", "1-URGENT"};
        boolean[] matched1 = new boolean[]{true, true, true, true, true, true};
        DataGenerator.AggDistinctApplyResult r1 = DataGenerator.applySingleGroupKeyDistinctPreservingValues(
                col, actual1, matched1, 5, false, 0L);
        assertFalse(r1.modified);
        assertEquals(5, r1.finalDistinct);

        // Case 2: Has 5 values, targetDistinct=2 -> keeps top 2 most frequent existing strings, never writes "0","1"
        Object[] actual2 = new Object[]{"MAIL", "MAIL", "MAIL", "FOB", "FOB", "FOB", "AIR", "SHIP", "RAIL"};
        boolean[] matched2 = new boolean[]{true, true, true, true, true, true, true, true, true};
        DataGenerator.AggDistinctApplyResult r2 = DataGenerator.applySingleGroupKeyDistinctPreservingValues(
                col, actual2, matched2, 2, false, 0L);
        assertTrue(r2.modified);
        Set<Object> distinct2 = new HashSet<>(Arrays.asList(actual2));
        assertEquals(Set.of("MAIL", "FOB"), distinct2, "Should preserve top existing string values");

        // Case 3: Has 2 values, targetDistinct=5, not filtered -> draws from unmatched / MCVs, never ordinals
        Object[] actual3 = new Object[]{"1-URGENT", "1-URGENT", "1-URGENT", "2-HIGH", "2-HIGH", "3-MEDIUM"};
        boolean[] matched3 = new boolean[]{true, true, true, true, true, false};
        DataGenerator.AggDistinctApplyResult r3 = DataGenerator.applySingleGroupKeyDistinctPreservingValues(
                col, actual3, matched3, 5, false, 0L);
        assertTrue(r3.modified);
        Set<Object> distinct3 = new HashSet<>();
        for (int i = 0; i < 5; i++) distinct3.add(actual3[i]);
        assertEquals(5, distinct3.size());
        for (Object v : distinct3) {
            assertFalse(v.toString().matches("\\d+"), "Must not invent numeric ordinal strings: " + v);
        }

        // Case 4: Has 2 values, targetDistinct=5, filtered in chain -> do NOT inject out-of-filter values
        Object[] actual4 = new Object[]{"MAIL", "MAIL", "FOB", "FOB"};
        boolean[] matched4 = new boolean[]{true, true, true, true};
        DataGenerator.AggDistinctApplyResult r4 = DataGenerator.applySingleGroupKeyDistinctPreservingValues(
                col, actual4, matched4, 5, true, 0L);
        assertFalse(r4.modified);
        assertEquals(Set.of("MAIL", "FOB"), new HashSet<>(Arrays.asList(actual4)));
    }

    @Test
    public void testParentFkSequenceTrackerIsUniquePerParentAndAcrossBatches() {
        DataGenerator.ParentFkSequenceTracker tracker = new DataGenerator.ParentFkSequenceTracker(100);
        assertEquals(1, tracker.nextSeq(5));
        assertEquals(1, tracker.nextSeq(10));
        assertEquals(2, tracker.nextSeq(5));
        assertEquals(3, tracker.nextSeq(5));
        assertEquals(2, tracker.nextSeq(10));
        assertEquals(1, tracker.nextSeq(10_000)); // sparse fallback
        assertEquals(2, tracker.nextSeq(10_000));
        assertEquals(3, tracker.getMaxSeqSeen());
    }

    @Test
    public void testCompositeFkCollisionRepairEliminatesDuplicates() {
        List<String> cols = List.of("public.j.a", "public.j.b");
        Map<String, long[]> fkVals = new HashMap<>();
        fkVals.put("public.j.a", new long[]{1, 1, 1, 1, 2});
        fkVals.put("public.j.b", new long[]{10, 10, 10, 10, 20});
        SortedMap<String, Long> refSizes = new TreeMap<>();
        refSizes.put("public.j.a", 50L);
        refSizes.put("public.j.b", 50L);

        DataGenerator.CompositeFkSeenSet seen = new DataGenerator.CompositeFkSeenSet(true, 10);
        int[] stats = DataGenerator.repairCompositeFkCollisions(cols, fkVals, refSizes, Map.of(), seen, 5, 64);
        assertEquals(3, stats[0], "Should repair all 3 colliding rows");
        assertEquals(0, stats[1], "Should leave 0 unresolved collisions");

        Set<String> pairs = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            assertTrue(pairs.add(fkVals.get("public.j.a")[i] + ":" + fkVals.get("public.j.b")[i]));
        }
    }

    @Test
    public void testVarcharExactDomainPreservesAllLookupValuesDespiteAddMcv() {
        VarcharDataGenerator gen = new VarcharDataGenerator();
        List<String> nations = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            nations.add("NATION_" + i);
        }
        nations.set(5, "ETHIOPIA");
        nations.set(8, "INDIA");

        EnhancedStatsExtractor.EnhancedColumnStatistics stats = new EnhancedStatsExtractor.EnhancedColumnStatistics();
        stats.setColumnName("public.nation.n_name");
        stats.setDataType("bpchar");
        stats.setNDistinct(-1.0);
        stats.setHistogramBounds(nations);
        stats.setMostCommonValues(List.of("NATION_0", "NATION_1", "NATION_2", "NATION_3", "NATION_4", "NATION_6"));
        stats.setMostCommonFrequencies(List.of(0.08, 0.08, 0.08, 0.08, 0.04, 0.04));

        Object[] out = gen.generateSmartVarcharColumnData(stats, 25);
        assertEquals(25, out.length);
        Set<String> values = new HashSet<>();
        for (Object o : out) {
            values.add(o.toString().trim());
        }
        assertEquals(25, values.size(), "All 25 unique lookup values must be preserved");
        assertTrue(values.contains("ETHIOPIA"));
        assertTrue(values.contains("INDIA"));
    }

    @Test
    public void testFkGeneratorSampleAlternativeKeyPreservesStatusAndHandlesEmptyRange() throws Exception {
        Map<JoinStatus, List<PkRange>> merged = new HashMap<>();
        JoinStatus stTrue = new JoinStatus(new boolean[]{true});
        JoinStatus stFalse = new JoinStatus(new boolean[]{false});
        merged.put(stTrue, List.of(new PkRange(100, 120)));
        merged.put(stFalse, List.of(new PkRange(200, 210)));
        MergedRuleTable rt = new MergedRuleTable(merged);

        // Allocate FkGenerator without invoking full DB constructor
        sun.misc.Unsafe unsafe = getUnsafe();
        FkGenerator gen = (FkGenerator) unsafe.allocateInstance(FkGenerator.class);
        setField(gen, "fkGroup", List.of("public.child.fk"));
        setField(gen, "ruleTables", new MergedRuleTable[]{rt});
        setField(gen, "jointPkStatus", new JoinStatus[][]{{stTrue}, {stFalse}});
        setField(gen, "lastPkStatuses", new int[]{0, 1});
        setField(gen, "lastFilterIndexes", new int[]{0, 0});
        Map<Integer, FkRange[][]> rangeMap = new HashMap<>();
        rangeMap.put(0, new FkRange[][]{{new FkRange(5, 3), new FkRange(-1, -1)}});
        setField(gen, "lastFkIndex2Range", rangeMap);

        for (int i = 0; i < 30; i++) {
            long k0 = gen.sampleAlternativeKey("public.child.fk", 0);
            assertTrue(k0 >= 105 && k0 < 108, "Row 0 must sample inside solved FkRange [105,108), got " + k0);
            long k1 = gen.sampleAlternativeKey("public.child.fk", 1);
            assertTrue(k1 >= 200 && k1 < 210, "Row 1 with (-1,-1) range must sample within stFalse [200,210), got " + k1);
        }
    }

    @Test
    public void testColumnManagerDistinctSubstringInSelection() throws Exception {
        Column col = new Column(ColumnType.VARCHAR);
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        List<String> bounds = new ArrayList<>();
        for (int cc = 10; cc <= 34; cc++) {
            bounds.add(cc + "-123-456-7890");
        }
        stats.setHistogramBounds(bounds);
        setColumnStats(col, stats);
        // Stub CDF returning identical prefix '10-...' every time to verify collision avoidance
        EnhancedColumnStatistics cdfStats = new EnhancedColumnStatistics();
        cdfStats.setColumnName("public.customer.c_phone");
        cdfStats.setDataType("bpchar");
        cdfStats.setMostCommonValues(List.of("10-111-111-1111"));
        cdfStats.setMostCommonFrequencies(List.of(1.0));
        ColumnCDF cdf = new ColumnCDF();
        cdf.buildFromStatistics(cdfStats);
        col.setColumnCDF(cdf);

        List<Parameter> params = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            Parameter p = new Parameter(i, "public.customer.c_phone", String.valueOf(10 + i));
            p.setType(Parameter.ParameterType.SUBSTRING);
            p.setSubstringStart(1);
            p.setSubstringLength(2);
            params.add(p);
        }
        List<String> resolved = ColumnManager.resolveMultiParameterValues(
                col, CompareOperator.IN, params, new BigDecimal("0.04"), true);
        assertEquals(7, resolved.size());
        Set<String> prefixes = new HashSet<>();
        for (int i = 0; i < 7; i++) {
            prefixes.add(ColumnManager.projectParameterValue(resolved.get(i), params.get(i)));
        }
        assertEquals(7, prefixes.size(), "All 7 SUBSTRING IN parameters must map to distinct 2-char prefixes: " + resolved);
        // Must be read-only (no ghost constraints recorded) and consistent across calls
        assertNull(cdf.getParameterConstraint(),
                "Read-only multi-param resolution must not record ghost CDF constraints");
        List<String> resolvedSecond = ColumnManager.resolveMultiParameterValues(
                col, CompareOperator.IN, params, new BigDecimal("0.04"), true);
        assertEquals(resolved, resolvedSecond, "Consecutive calls must return consistent candidates");
    }

    @Test
    public void testColumnEvaluateSubstringInAndNotIn() throws Exception {
        Column col = new Column(ColumnType.VARCHAR);
        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName("public.customer.c_phone");
        col.setColumnCDF(new ColumnCDF());
        setColumnStats(col, stats);
        col.setColumnActualData(new Object[]{"10-332-494-7746", "25-111-222-3333", null});

        Parameter p1 = new Parameter(1, "public.customer.c_phone", "10");
        p1.setType(Parameter.ParameterType.SUBSTRING);
        p1.setSubstringStart(1);
        p1.setSubstringLength(2);
        Parameter p2 = new Parameter(2, "public.customer.c_phone", "12");
        p2.setType(Parameter.ParameterType.SUBSTRING);
        p2.setSubstringStart(1);
        p2.setSubstringLength(2);

        boolean[] inRes = col.evaluate(CompareOperator.IN, List.of(p1, p2));
        assertArrayEquals(new boolean[]{true, false, false}, inRes);
        boolean[] notInRes = col.evaluate(CompareOperator.NOT_IN, List.of(p1, p2));
        assertArrayEquals(new boolean[]{false, true, false}, notInRes);
    }

    @Test
    public void testPkFkSemiJoinAddsClampedDistinctConstraintWhileGenericSkips() {
        Map<JoinStatus, Long> hist = new LinkedHashMap<>();
        hist.put(new JoinStatus(new boolean[]{true}), 100L);
        ConstructCpModel cpModel = new ConstructCpModel();
        cpModel.initModel(hist, 1, 100);
        cpModel.initDistinctModel(0, 100, 200);
        boolean[][] canBeInput = new boolean[][]{{true}};

        ConstraintChainFkJoinNode pkFkSemi = new ConstraintChainFkJoinNode(
                "public.orders.o_orderkey", "public.lineitem.l_orderkey", 0, new BigDecimal("0.8"));
        pkFkSemi.setPkDistinctProbability(new BigDecimal("0.8"));
        pkFkSemi.setType(ConstraintNodeJoinType.SEMI_JOIN);
        pkFkSemi.setJoinModel(JoinConstraintJoinModel.PK_FK);
        pkFkSemi.joinStatusIndex = 0;
        pkFkSemi.setJoinResultStatusForTest(new boolean[]{true});
        Map<ArrayList<Integer>, Long> shareMap = new HashMap<>();
        shareMap.put(new ArrayList<>(List.of(0)), 60L);
        pkFkSemi.addJoinDistinctConstraint(cpModel, 100L, canBeInput, 60L);
        // After clamping pkSize 80 -> 60, applying share cap 60 and solving must be feasible
        cpModel.applyFKShareConstraint(0, shareMap);
        long[][] sol = cpModel.solve();
        assertNotNull(sol);

        // GENERIC SEMI_JOIN must skip distinct constraint entirely
        ConstructCpModel cpModel2 = new ConstructCpModel();
        cpModel2.initModel(hist, 1, 100);
        boolean[][] canBeInput2 = new boolean[][]{{true}};
        ConstraintChainFkJoinNode genericSemi = new ConstraintChainFkJoinNode(
                "public.other.k", "public.local.k", 0, new BigDecimal("0.5"));
        genericSemi.setPkDistinctProbability(new BigDecimal("0.5"));
        genericSemi.setType(ConstraintNodeJoinType.SEMI_JOIN);
        genericSemi.setJoinModel(JoinConstraintJoinModel.GENERIC);
        genericSemi.joinStatusIndex = 0;
        genericSemi.setJoinResultStatusForTest(new boolean[]{true});
        // Would throw NPE if it tried to touch uninitialized fkDistinctVars!
        assertDoesNotThrow(() -> genericSemi.addJoinDistinctConstraint(cpModel2, 100L, canBeInput2, 10L));
    }

    @Test
    public void testPkFkOuterJoinUsesExactDistinctWhileGenericUsesUpperBound() {
        Map<JoinStatus, Long> hist = new LinkedHashMap<>();
        hist.put(new JoinStatus(new boolean[]{true}), 100L);
        boolean[][] canBeInput = new boolean[][]{{true}};

        // PK_FK OUTER_JOIN must enforce exact distinct target (60 +/- tol)
        ConstructCpModel cpPkFk = new ConstructCpModel();
        cpPkFk.initModel(hist, 1, 100);
        cpPkFk.initDistinctModel(0, 60, 100);
        ConstraintChainFkJoinNode pkFkOuter = new ConstraintChainFkJoinNode(
                "public.orders.o_custkey", "public.customer.c_custkey", 0, new BigDecimal("1"));
        pkFkOuter.setPkDistinctProbability(new BigDecimal("0.6"));
        pkFkOuter.setType(ConstraintNodeJoinType.OUTER_JOIN);
        pkFkOuter.setJoinModel(JoinConstraintJoinModel.PK_FK);
        pkFkOuter.joinStatusIndex = 0;
        pkFkOuter.setJoinResultStatusForTest(new boolean[]{true});
        pkFkOuter.addJoinDistinctConstraint(cpPkFk, 100L, canBeInput, 100L);
        cpPkFk.applyFKShareConstraint(0, Map.of(new ArrayList<>(List.of(0)), 100L));
        cpPkFk.solve();
        FkRange[][] pkFkRanges = cpPkFk.getDistinctResult(0);
        assertTrue(Math.abs(pkFkRanges[0][0].totalRange - 60) <= 1,
                "PK_FK OUTER_JOIN distinct count must match target ~60, got " + pkFkRanges[0][0].totalRange);

        // GENERIC OUTER_JOIN must allow [0, pkSize] upper bound: share cap 45 is >= skew lower bound
        // ceil(100 * 60 / 158) = 38, yet < exact target 60 (so exact constraint would be INFEASIBLE).
        ConstructCpModel cpGeneric = new ConstructCpModel();
        cpGeneric.initModel(hist, 1, 100);
        cpGeneric.initDistinctModel(0, 60, 100);
        ConstraintChainFkJoinNode genericOuter = new ConstraintChainFkJoinNode(
                "public.a.k", "public.b.k", 0, new BigDecimal("1"));
        genericOuter.setPkDistinctProbability(new BigDecimal("0.6"));
        genericOuter.setType(ConstraintNodeJoinType.OUTER_JOIN);
        genericOuter.setJoinModel(JoinConstraintJoinModel.GENERIC);
        genericOuter.joinStatusIndex = 0;
        genericOuter.setJoinResultStatusForTest(new boolean[]{true});
        genericOuter.addJoinDistinctConstraint(cpGeneric, 100L, canBeInput, 100L);
        cpGeneric.applyFKShareConstraint(0, Map.of(new ArrayList<>(List.of(0)), 45L));
        assertDoesNotThrow(cpGeneric::solve,
                "GENERIC OUTER_JOIN distinct constraint must stay upper-bound [0, pkSize]");
        FkRange[][] genericRanges = cpGeneric.getDistinctResult(0);
        assertTrue(genericRanges[0][0].totalRange <= 45,
                "GENERIC OUTER_JOIN distinct count must stay <= share cap 45, got " + genericRanges[0][0].totalRange);
    }

    @Test
    public void testMergedRuleTableFindStatusForKeyAcrossDisjointRanges() {
        JoinStatus sA = new JoinStatus(new boolean[]{true, false});
        JoinStatus sB = new JoinStatus(new boolean[]{false, true});
        Map<JoinStatus, List<PkRange>> merged = new HashMap<>();
        merged.put(sA, List.of(new PkRange(10, 20), new PkRange(100, 110)));
        merged.put(sB, List.of(new PkRange(30, 50)));
        MergedRuleTable rt = new MergedRuleTable(merged);

        assertEquals(sA, rt.findStatusForKey(10));
        assertEquals(sA, rt.findStatusForKey(19));
        assertEquals(sA, rt.findStatusForKey(105));
        assertEquals(sB, rt.findStatusForKey(30));
        assertEquals(sB, rt.findStatusForKey(49));
        assertNull(rt.findStatusForKey(9));
        assertNull(rt.findStatusForKey(20));
        assertNull(rt.findStatusForKey(50));
        assertNull(rt.findStatusForKey(110));
    }

    @Test
    public void testTableManagerTopologicalOrderIncludesCompositeForeignKey() {
        String p = "public.t_topo_part";
        String s = "public.t_topo_supp";
        String ps = "public.t_topo_partsupp";
        String li = "public.t_topo_lineitem";

        Table tP = new Table(List.of(p + ".pk"), 10);
        Table tS = new Table(List.of(s + ".sk"), 5);
        Table tPs = new Table(List.of(ps + ".pk", ps + ".sk"), 20);
        tPs.getForeignKeys().put(ps + ".pk", p + ".pk");
        tPs.getForeignKeys().put(ps + ".sk", s + ".sk");
        Table tLi = new Table(List.of(li + ".pk", li + ".sk"), 100);
        tLi.setCompositeForeignKeys(List.of(new Table.CompositeForeignKey(
                "fk_li_ps", ps, List.of(li + ".pk", li + ".sk"), List.of(ps + ".pk", ps + ".sk"))));

        TableManager tm = TableManager.getInstance();
        tm.addSchema(li, tLi); // intentionally add child first
        tm.addSchema(ps, tPs);
        tm.addSchema(p, tP);
        tm.addSchema(s, tS);

        List<String> order = tm.createTopologicalOrder();
        assertTrue(order.indexOf(ps) < order.indexOf(li),
                "Composite FK parent " + ps + " must precede child " + li + " in " + order);
        assertTrue(order.indexOf(p) < order.indexOf(ps));
        assertTrue(order.indexOf(s) < order.indexOf(ps));
    }

    @Test
    public void testEnforceCompositeForeignKeysPreservesPairsAndJoinStatuses() throws Exception {
        JoinStatus t = new JoinStatus(new boolean[]{true});
        JoinStatus f = new JoinStatus(new boolean[]{false});
        MergedRuleTable rt0 = new MergedRuleTable(Map.of(t, List.of(new PkRange(0, 10)), f, List.of(new PkRange(10, 20))));
        MergedRuleTable rt1 = new MergedRuleTable(Map.of(t, List.of(new PkRange(0, 5)), f, List.of(new PkRange(5, 10))));

        DataGenerator.CompositeRefCapture cap = new DataGenerator.CompositeRefCapture("ps_p", "ps_s", 8);
        Set<String> validPairs = new HashSet<>();
        long[][] pairs = {{1, 1}, {2, 2}, {1, 6}, {3, 7}, {11, 1}, {12, 2}, {11, 6}, {15, 9}};
        for (long[] pair : pairs) {
            cap.appendPair(pair[0], pair[1]);
            validPairs.add(pair[0] + ":" + pair[1]);
        }
        DataGenerator.CompositeFkIndex index = new DataGenerator.CompositeFkIndex(cap, rt0, rt1, 42L);

        sun.misc.Unsafe unsafe = getUnsafe();
        FkGenerator gen0 = (FkGenerator) unsafe.allocateInstance(FkGenerator.class);
        setField(gen0, "fkGroup", List.of("li_p"));
        setField(gen0, "ruleTables", new MergedRuleTable[]{rt0});
        setField(gen0, "jointPkStatus", new JoinStatus[][]{{t}, {f}});
        setField(gen0, "lastPkStatuses", new int[]{0, 0, 1, 1, 0, 1});

        FkGenerator gen1 = (FkGenerator) unsafe.allocateInstance(FkGenerator.class);
        setField(gen1, "fkGroup", List.of("li_s"));
        setField(gen1, "ruleTables", new MergedRuleTable[]{rt1});
        setField(gen1, "jointPkStatus", new JoinStatus[][]{{t}, {f}});
        setField(gen1, "lastPkStatuses", new int[]{0, 1, 0, 1, 0, 1});

        Map<String, long[]> fkVals = new HashMap<>();
        fkVals.put("li_p", new long[6]);
        fkVals.put("li_s", new long[6]);
        Map<String, FkGenerator> gens = Map.of("li_p", gen0, "li_s", gen1);

        long[] stats = DataGenerator.enforceCompositeForeignKeys("li_p", "li_s", fkVals, gens, index, 6);
        assertEquals(6, stats[0], "All 6 rows must hit exact joint-status buckets");
        assertEquals(0, stats[1] + stats[2] + stats[3]);
        for (int r = 0; r < 6; r++) {
            long p = fkVals.get("li_p")[r];
            long s = fkVals.get("li_s")[r];
            assertTrue(validPairs.contains(p + ":" + s), "Pair must exist in captured ref tuples: " + p + ":" + s);
            assertEquals(gen0.getAssignedJoinStatus("li_p", r), rt0.findStatusForKey(p));
            assertEquals(gen1.getAssignedJoinStatus("li_s", r), rt1.findStatusForKey(s));
        }
    }

    private static UniVarFilterOperation makeUniEq(String col, int paramId) {
        Parameter p = new Parameter();
        p.setId(paramId);
        return new UniVarFilterOperation(col, CompareOperator.EQ, List.of(p));
    }

    private static LogicNode makeLogic(BoolExprType type, List<BoolExprNode> children) {
        LogicNode node = new LogicNode();
        node.setType(type);
        node.setChildren(new ArrayList<>(children));
        return node;
    }

    @Test
    public void testLogicNodeSplitsSameColumnEqDisjunctionEvenly() {
        // Case 1: AND([OR(col=?1, col=?2)]) -> split evenly and linked via disjointEqGroup
        UniVarFilterOperation a1 = makeUniEq("public.part.p_mfgr", 101);
        UniVarFilterOperation a2 = makeUniEq("public.part.p_mfgr", 102);
        LogicNode orNode = makeLogic(BoolExprType.OR, List.of(a1, a2));
        LogicNode rootAnd = makeLogic(BoolExprType.AND, List.of(orNode));
        List<AbstractFilterOperation> ops = rootAnd.pushDownProbability(new BigDecimal("0.400225"));
        assertEquals(2, ops.size());
        assertEquals(0, new BigDecimal("0.2001125").compareTo(a1.getProbability()));
        assertEquals(0, new BigDecimal("0.2001125").compareTo(a2.getProbability()));
        assertNotNull(a1.getDisjointEqGroup());
        assertSame(a1.getDisjointEqGroup(), a2.getDisjointEqGroup());
        assertEquals(2, a1.getDisjointEqGroup().size());

        // Case 2: AND([OR(colA=?1, colA=?2), colB=?3]) -> multi-column bound, must NOT split
        UniVarFilterOperation b1 = makeUniEq("public.part.p_mfgr", 201);
        UniVarFilterOperation b2 = makeUniEq("public.part.p_mfgr", 202);
        UniVarFilterOperation c1 = makeUniEq("public.part.p_brand", 203);
        LogicNode boundAnd = makeLogic(BoolExprType.AND,
                List.of(makeLogic(BoolExprType.OR, List.of(b1, b2)), c1));
        boundAnd.pushDownProbability(new BigDecimal("0.400225"));
        assertEquals(0, new BigDecimal("0.400225").compareTo(b1.getProbability()));
        assertEquals(0, BigDecimal.ZERO.compareTo(b2.getProbability()));
        assertNull(b1.getDisjointEqGroup());
        assertNull(b2.getDisjointEqGroup());

        // Case 3: Mixed-column OR(colA=?1, colB=?2) -> must NOT split
        UniVarFilterOperation m1 = makeUniEq("public.part.p_mfgr", 301);
        UniVarFilterOperation m2 = makeUniEq("public.part.p_brand", 302);
        LogicNode mixedOr = makeLogic(BoolExprType.OR, List.of(m1, m2));
        mixedOr.pushDownProbability(new BigDecimal("0.4"));
        assertEquals(0, new BigDecimal("0.4").compareTo(m1.getProbability()));
        assertEquals(0, BigDecimal.ZERO.compareTo(m2.getProbability()));
        assertNull(m1.getDisjointEqGroup());
    }

    @Test
    public void testDisjointEqGroupInstantiatesDistinctMcvValuesAndReusesAcrossQueries() throws Exception {
        String colName = "public.t_disjoint_mcv.c_cat";
        Table t = new Table(List.of(colName), 100_000L);
        TableManager.getInstance().addSchema("public.t_disjoint_mcv", t);

        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName(colName);
        stats.setDataType("bpchar");
        stats.setNdistinct(6.0);
        stats.setMostCommonValues(List.of("M1", "M2", "M3", "M4", "M5", "RARE"));
        stats.setMostCommonFrequencies(List.of(0.20, 0.20, 0.20, 0.199, 0.199, 0.002));

        Column col = new Column(ColumnType.VARCHAR);
        col.setRange(100_000L);
        setField(col, "distribution", new ruc.db.schema.Distribution(BigDecimal.ZERO, 100_000L));
        setColumnStats(col, stats);
        ColumnCDF cdf = new ColumnCDF();
        cdf.buildFromStatistics(stats);
        col.setColumnCDF(cdf);
        ColumnManager.getInstance().addColumn(colName, col);
        ColumnManager.getInstance().resetInstantiationValueCaches();

        // Pre-claim rare MCV at 0.002 (simulates a separate low-selectivity query)
        UniVarFilterOperation rareOp = makeUniEq(colName, 400);
        rareOp.setProbability(new BigDecimal("0.002"));
        ColumnManager.getInstance().applyUniVarConstraint(colName, new BigDecimal("0.002"), CompareOperator.EQ, rareOp.getParameters());
        assertEquals("RARE", rareOp.getParameters().get(0).getDataValue());

        // First OR(EQ, EQ) group with P = 0.400225
        UniVarFilterOperation q1a = makeUniEq(colName, 401);
        UniVarFilterOperation q1b = makeUniEq(colName, 402);
        LogicNode q1 = makeLogic(BoolExprType.AND, List.of(makeLogic(BoolExprType.OR, List.of(q1a, q1b))));
        q1.pushDownProbability(new BigDecimal("0.400225"));
        ColumnManager.getInstance().applyDisjointEqGroupConstraint(
                colName, q1a.getDisjointEqGroupTotalProbability(), q1a.getDisjointEqGroup());

        String v1a = q1a.getParameters().get(0).getDataValue();
        String v1b = q1b.getParameters().get(0).getDataValue();
        assertNotEquals(v1a, v1b, "Disjoint OR branches must pick distinct values");
        assertNotEquals("RARE", v1a, "Must not overwrite pre-claimed MCV");
        assertNotEquals("RARE", v1b, "Must not overwrite pre-claimed MCV");
        assertTrue(stats.getMostCommonValues().contains(v1a));
        assertTrue(stats.getMostCommonValues().contains(v1b));

        // Second identical OR(EQ, EQ) group with P = 0.400225 should reuse the exact same pair
        UniVarFilterOperation q2a = makeUniEq(colName, 403);
        UniVarFilterOperation q2b = makeUniEq(colName, 404);
        LogicNode q2 = makeLogic(BoolExprType.AND, List.of(makeLogic(BoolExprType.OR, List.of(q2a, q2b))));
        q2.pushDownProbability(new BigDecimal("0.400225"));
        ColumnManager.getInstance().applyDisjointEqGroupConstraint(
                colName, q2a.getDisjointEqGroupTotalProbability(), q2a.getDisjointEqGroup());

        assertEquals(v1a, q2a.getParameters().get(0).getDataValue());
        assertEquals(v1b, q2b.getParameters().get(0).getDataValue());

        // Verify ParameterConstraint records EQ with per-branch selectivity (~0.2001125)
        ColumnCDF.ParameterConstraint pc = cdf.getParameterConstraint();
        assertNotNull(pc);
        assertEquals(CompareOperator.EQ, pc.getOperatorForValue(v1a));
        assertEquals(CompareOperator.EQ, pc.getOperatorForValue(v1b));
        assertEquals(0, new BigDecimal("0.2001125").compareTo(pc.valueToSelectivity.get(v1a)));
        assertEquals(0, new BigDecimal("0.2001125").compareTo(pc.valueToSelectivity.get(v1b)));
    }

    @Test
    public void testDisjointEqGroupReusesParameterIdsAcrossSwappedChains() throws Exception {
        String colName = "public.t_disjoint_unique.n_name";
        Table t = new Table(List.of(colName), 25L);
        TableManager.getInstance().addSchema("public.t_disjoint_unique", t);

        EnhancedColumnStatistics stats = new EnhancedColumnStatistics();
        stats.setColumnName(colName);
        stats.setDataType("bpchar");
        stats.setNdistinct(-1.0);
        stats.setHistogramBounds(List.of("ARGENTINA", "BRAZIL", "CANADA", "ETHIOPIA", "FRANCE", "GERMANY", "INDIA", "JAPAN"));

        Column col = new Column(ColumnType.VARCHAR);
        col.setRange(25L);
        setField(col, "distribution", new ruc.db.schema.Distribution(BigDecimal.ZERO, 25L));
        setColumnStats(col, stats);
        ColumnCDF cdf = new ColumnCDF();
        cdf.buildFromStatistics(stats);
        col.setColumnCDF(cdf);
        ColumnManager.getInstance().addColumn(colName, col);
        ColumnManager.getInstance().resetInstantiationValueCaches();

        // Chain 1: [id=97, id=98]
        UniVarFilterOperation c1a = makeUniEq(colName, 97);
        UniVarFilterOperation c1b = makeUniEq(colName, 98);
        LogicNode l1 = makeLogic(BoolExprType.AND, List.of(makeLogic(BoolExprType.OR, List.of(c1a, c1b))));
        l1.pushDownProbability(new BigDecimal("0.08"));
        ColumnManager.getInstance().applyDisjointEqGroupConstraint(
                colName, c1a.getDisjointEqGroupTotalProbability(), c1a.getDisjointEqGroup());

        String val97 = c1a.getParameters().get(0).getDataValue();
        String val98 = c1b.getParameters().get(0).getDataValue();
        assertNotNull(val97);
        assertNotNull(val98);
        assertNotEquals(val97, val98, "Swapped unique-column OR branches must be distinct");

        // Chain 2: [id=98, id=97]
        UniVarFilterOperation c2a = makeUniEq(colName, 98);
        UniVarFilterOperation c2b = makeUniEq(colName, 97);
        LogicNode l2 = makeLogic(BoolExprType.AND, List.of(makeLogic(BoolExprType.OR, List.of(c2a, c2b))));
        l2.pushDownProbability(new BigDecimal("0.08"));
        ColumnManager.getInstance().applyDisjointEqGroupConstraint(
                colName, c2a.getDisjointEqGroupTotalProbability(), c2a.getDisjointEqGroup());

        assertEquals(val98, c2a.getParameters().get(0).getDataValue());
        assertEquals(val97, c2b.getParameters().get(0).getDataValue());
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static sun.misc.Unsafe getUnsafe() throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (sun.misc.Unsafe) f.get(null);
    }
}
