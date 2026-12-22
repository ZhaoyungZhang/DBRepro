package ruc.db.analyzer.online;

import org.junit.jupiter.api.Test;
import ruc.db.analyzer.online.adapter.pg.PgAnalyzer;
import ruc.db.analyzer.online.node.ExecutionNode;
import ruc.db.analyzer.online.node.FilterNode;
import ruc.db.analyzer.online.node.JoinNode;
import ruc.db.generator.constraintchain.ConstraintChain;
import ruc.db.generator.constraintchain.filter.ConstraintChainFilterNode;
import ruc.db.generator.constraintchain.join.ConstraintChainFkJoinNode;
import ruc.db.generator.constraintchain.join.ConstraintChainPkJoinNode;
import ruc.db.generator.constraintchain.join.ConstraintNodeJoinType;
import ruc.db.generator.constraintchain.join.JoinConstraintJoinModel;
import ruc.db.schema.Column;
import ruc.db.schema.ColumnManager;
import ruc.db.schema.ColumnType;
import ruc.db.schema.Table;
import ruc.db.schema.TableManager;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class QueryAnalyzerFkJoinProbabilityTest {

    @Test
    void fkJoinAfterPkJoin_usesLocalInputRowsAsDenominator() throws Exception {
        String u = UUID.randomUUID().toString().substring(0, 8);
        String tCust = "public.cust_" + u;
        String tNat = "public.nat_" + u;
        String tOrd = "public.ord_" + u;

        TableManager tm = TableManager.getInstance();
        tm.addSchema(tCust, new Table(List.of(tCust + ".c_custkey"), 150000L));
        tm.addSchema(tNat, new Table(List.of(tNat + ".n_nationkey"), 25L));
        tm.addSchema(tOrd, new Table(List.of(tOrd + ".o_orderkey"), 1500000L));
        tm.setTmpForeignKeys(tCust, "c_nationkey", tNat, "n_nationkey");

        ColumnManager cm = ColumnManager.getInstance();
        for (String col : List.of(
                tCust + ".c_custkey", tCust + ".c_nationkey",
                tNat + ".n_nationkey", tOrd + ".o_orderkey")) {
            Column c = new Column(ColumnType.INTEGER);
            c.setRange(100);
            c.setNullPercentage(BigDecimal.ZERO);
            cm.addColumn(col, c);
        }

        // Total PK-FK join: (orders ⋈ customer)[113037] ⋈ nation[25] -> 113037
        FilterNode custScan = new FilterNode("c1", 150000L, null);
        custScan.setTableName(tCust);
        JoinNode ordCust = new JoinNode("j1", 113037L,
                "Hash Cond: (" + tOrd + ".o_custkey = " + tCust + ".c_custkey)", false, false, BigDecimal.ZERO);
        ordCust.setLeftNode(custScan);
        FilterNode natScan = new FilterNode("n1", 25L, null);
        natScan.setTableName(tNat);
        JoinNode custNat = new JoinNode("j2", 113037L,
                "Hash Cond: (" + tCust + ".c_nationkey = " + tNat + ".n_nationkey)", false, false, BigDecimal.ZERO);
        custNat.setLeftNode(ordCust);
        custNat.setRightNode(natScan);
        custNat.setLeftInputRows(113037L);
        custNat.setRightInputRows(25L);
        custNat.setJoinTag(1);
        custNat.setJoinStatus(0);

        ConstraintChain chain = new ConstraintChain(tCust);
        chain.addNode(new ConstraintChainPkJoinNode(0, new String[]{"c_custkey"}));

        QueryAnalyzer qa = new QueryAnalyzer(new PgAnalyzer(), null);
        Method analyzeJoinNode = QueryAnalyzer.class.getDeclaredMethod(
                "analyzeJoinNode", JoinNode.class, ConstraintChain.class, long.class);
        analyzeJoinNode.setAccessible(true);
        analyzeJoinNode.invoke(qa, custNat, chain, 150000L);

        ConstraintChainFkJoinNode fk = chain.getNodes().stream()
                .filter(ConstraintChainFkJoinNode.class::isInstance)
                .map(ConstraintChainFkJoinNode.class::cast)
                .findFirst().orElseThrow();
        assertEquals(0, BigDecimal.ONE.compareTo(fk.getProbability()),
                "Total PK-FK join after PK_JOIN should have probability 1, got " + fk.getProbability());

        // Filtered-ref case: nation filtered to 5 rows -> output 22607 out of 113037 => ~0.2
        FilterNode natFiltered = new FilterNode("n2", 5L, null);
        natFiltered.setTableName(tNat);
        JoinNode custNatFiltered = new JoinNode("j3", 22607L,
                "Hash Cond: (" + tCust + ".c_nationkey = " + tNat + ".n_nationkey)", false, false, BigDecimal.ZERO);
        custNatFiltered.setLeftNode(ordCust);
        custNatFiltered.setRightNode(natFiltered);
        custNatFiltered.setLeftInputRows(113037L);
        custNatFiltered.setRightInputRows(5L);
        custNatFiltered.setJoinTag(2);
        custNatFiltered.setJoinStatus(0);

        ConstraintChain chain2 = new ConstraintChain(tCust);
        chain2.addNode(new ConstraintChainPkJoinNode(0, new String[]{"c_custkey"}));
        analyzeJoinNode.invoke(qa, custNatFiltered, chain2, 150000L);

        ConstraintChainFkJoinNode fk2 = chain2.getNodes().stream()
                .filter(ConstraintChainFkJoinNode.class::isInstance)
                .map(ConstraintChainFkJoinNode.class::cast)
                .findFirst().orElseThrow();
        double p2 = fk2.getProbability().doubleValue();
        assertEquals(22607.0 / 113037.0, p2, 1e-4);
    }

    @Test
    void filterlessIndexScanHeadNode_usesTableSizeInsteadOfJoinedInnerRows() throws Exception {
        String u = UUID.randomUUID().toString().substring(0, 8);
        String tOrd = "public.ord2_" + u;
        String tLine = "public.line2_" + u;

        TableManager tm = TableManager.getInstance();
        tm.addSchema(tOrd, new Table(List.of(tOrd + ".o_orderkey"), 1500000L));
        tm.addSchema(tLine, new Table(List.of(tLine + ".l_orderkey", tLine + ".l_linenumber"), 6001215L));
        tm.setTmpForeignKeys(tLine, "l_orderkey", tOrd, "o_orderkey");

        ColumnManager cm = ColumnManager.getInstance();
        for (String col : List.of(tOrd + ".o_orderkey", tLine + ".l_orderkey", tLine + ".l_linenumber")) {
            Column c = new Column(ColumnType.INTEGER);
            c.setRange(100);
            c.setNullPercentage(BigDecimal.ZERO);
            cm.addColumn(col, c);
        }

        FilterNode lineIndexScan = new FilterNode("l1", 181465L, null);
        lineIndexScan.setTableName(tLine);
        lineIndexScan.setIndexScan(true);
        FilterNode ordScan = new FilterNode("o1", 45280L, null);
        ordScan.setTableName(tOrd);
        JoinNode join = new JoinNode("j1", 181464L,
                "Index Cond: (" + tLine + ".l_orderkey = " + tOrd + ".o_orderkey)", false, false, BigDecimal.ZERO);
        join.setLeftNode(ordScan);
        join.setRightNode(lineIndexScan);
        join.setLeftInputRows(45280L);
        join.setRightInputRows(181465L);
        join.setJoinTag(3);
        join.setJoinStatus(0);

        QueryAnalyzer qa = new QueryAnalyzer(new PgAnalyzer(), null);
        Method extract = QueryAnalyzer.class.getDeclaredMethod(
                "extractConstraintChain", List.class, Set.class);
        extract.setAccessible(true);
        ConstraintChain chain = (ConstraintChain) extract.invoke(
                qa, List.<ExecutionNode>of(lineIndexScan, join), new HashSet<ExecutionNode>());

        assertNotNull(chain);
        ConstraintChainFkJoinNode fk = chain.getNodes().stream()
                .filter(ConstraintChainFkJoinNode.class::isInstance)
                .map(ConstraintChainFkJoinNode.class::cast)
                .findFirst().orElseThrow();
        assertEquals(181464.0 / 6001215.0, fk.getProbability().doubleValue(), 1e-4,
                "Filterless IndexScan head node should divide by full table size, got " + fk.getProbability());
        if (fk.getProbabilityWithFailFilter() != null) {
            assertEquals(0, BigDecimal.ZERO.compareTo(fk.getProbabilityWithFailFilter()));
        }
    }

    @Test
    void computeMatchProbability_usesSharedDeclaredReferenceDomainSize() throws Exception {
        String u = UUID.randomUUID().toString().substring(0, 8);
        String tNat = "public.nat_mp_" + u;
        String tCust = "public.cust_mp_" + u;
        String tSupp = "public.supp_mp_" + u;

        TableManager tm = TableManager.getInstance();
        tm.addSchema(tNat, new Table(List.of(tNat + ".n_nationkey"), 25L));
        tm.addSchema(tCust, new Table(List.of(tCust + ".c_custkey"), 150000L));
        tm.addSchema(tSupp, new Table(List.of(tSupp + ".s_suppkey"), 10000L));
        tm.setTmpForeignKeys(tCust, "c_nationkey", tNat, "n_nationkey");
        tm.setTmpForeignKeys(tSupp, "s_nationkey", tNat, "n_nationkey");

        ColumnManager cm = ColumnManager.getInstance();
        Column c1 = new Column(ColumnType.INTEGER);
        c1.setRange(25);
        c1.setNullPercentage(BigDecimal.ZERO);
        cm.addColumn(tCust + ".c_nationkey", c1);
        Column c2 = new Column(ColumnType.INTEGER);
        c2.setRange(25);
        c2.setNullPercentage(BigDecimal.ZERO);
        cm.addColumn(tSupp + ".s_nationkey", c2);

        PgAnalyzer pg = new PgAnalyzer();
        double p = pg.computeMatchProbability(tCust + ".c_nationkey", tSupp + ".s_nationkey");
        assertEquals(1.0 / 25.0, p, 1e-9);
    }

    @Test
    void reconcileTreeConstraintChains_prunesOrphanFkAndClampsUnfilteredTotalJoin() throws Exception {
        String u = UUID.randomUUID().toString().substring(0, 8);
        String tSupp = "public.supp_rc_" + u;
        String tLine = "public.line_rc_" + u;
        String tPartSupp = "public.ps_rc_" + u;
        String tPart = "public.part_rc_" + u;

        ColumnManager cm = ColumnManager.getInstance();
        for (String col : List.of(tLine + ".l_suppkey", tLine + ".l_partkey", tPartSupp + ".ps_suppkey")) {
            Column c = new Column(ColumnType.INTEGER);
            c.setRange(100);
            c.setNullPercentage(BigDecimal.ZERO);
            cm.addColumn(col, c);
        }

        // Unfiltered PK_JOIN on supplier (tag=6)
        ConstraintChain suppChain = new ConstraintChain(tSupp);
        suppChain.addNode(new ConstraintChainPkJoinNode(6, new String[]{"s_suppkey"}));

        // Filtered PK_JOIN on part (tag=7)
        ConstraintChain partChain = new ConstraintChain(tPart);
        partChain.addNode(new ConstraintChainFilterNode(new BigDecimal("0.2"), null));
        partChain.addNode(new ConstraintChainPkJoinNode(7, new String[]{"p_partkey"}));

        // Lineitem: FK to unfiltered supplier (should clamp 0.04 -> 1) and filtered part (keep 0.2)
        ConstraintChain lineChain = new ConstraintChain(tLine);
        ConstraintChainFkJoinNode fkSupp = new ConstraintChainFkJoinNode(
                tLine + ".l_suppkey", tSupp + ".s_suppkey", 6, new BigDecimal("0.04"));
        fkSupp.setJoinModel(JoinConstraintJoinModel.PK_FK);
        fkSupp.setType(ConstraintNodeJoinType.INNER_JOIN);
        ConstraintChainFkJoinNode fkPart = new ConstraintChainFkJoinNode(
                tLine + ".l_partkey", tPart + ".p_partkey", 7, new BigDecimal("0.2"));
        fkPart.setJoinModel(JoinConstraintJoinModel.PK_FK);
        fkPart.setType(ConstraintNodeJoinType.INNER_JOIN);
        lineChain.addNode(fkSupp);
        lineChain.addNode(fkPart);

        // Partsupp: orphan FK to supplier tag=99 (no PK_JOIN emitted) -> entire chain dropped
        ConstraintChain orphanChain = new ConstraintChain(tPartSupp);
        ConstraintChainFkJoinNode fkOrphan = new ConstraintChainFkJoinNode(
                tPartSupp + ".ps_suppkey", tSupp + ".s_suppkey", 99, BigDecimal.ONE);
        fkOrphan.setJoinModel(JoinConstraintJoinModel.PK_FK);
        orphanChain.addNode(fkOrphan);

        List<ConstraintChain> chains = new java.util.ArrayList<>(List.of(suppChain, partChain, lineChain, orphanChain));
        QueryAnalyzer.reconcileTreeConstraintChains(chains);

        assertEquals(3, chains.size(), "Orphan-only chain should be removed");
        assertEquals(0, BigDecimal.ONE.compareTo(fkSupp.getProbability()),
                "Unfiltered total PK-FK INNER_JOIN must clamp to 1");
        assertEquals(0, new BigDecimal("0.2").compareTo(fkPart.getProbability()),
                "Filtered PK-FK INNER_JOIN must NOT clamp to 1");
    }
}
