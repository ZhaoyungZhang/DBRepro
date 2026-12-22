package ruc.db.generator;

import org.junit.jupiter.api.Test;
import ruc.db.generator.joininfo.JoinStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConstructCpModelMarginalBalanceTest {

    @Test
    void marginalBalanceSpreadsSlackRowsProportionally() {
        ConstructCpModel cp = new ConstructCpModel();
        Map<JoinStatus, Long> filterHist = new LinkedHashMap<>();
        filterHist.put(new JoinStatus(new boolean[]{true}), 1000L);
        cp.initModel(filterHist, 3, 1000);

        var vars = cp.getStatusVars();
        cp.addMarginalBalanceTargets(List.of(
                new ConstructCpModel.MarginalTarget(List.of(vars[0][0]), 200L),
                new ConstructCpModel.MarginalTarget(List.of(vars[0][1]), 300L),
                new ConstructCpModel.MarginalTarget(List.of(vars[0][2]), 500L)
        ), 1000L);

        long[][] sol = cp.solve();
        assertEquals(1000L, sol[0][0] + sol[0][1] + sol[0][2]);
        assertTrue(Math.abs(sol[0][0] - 200L) <= 20L, "Expected ~200, got " + sol[0][0]);
        assertTrue(Math.abs(sol[0][1] - 300L) <= 20L, "Expected ~300, got " + sol[0][1]);
        assertTrue(Math.abs(sol[0][2] - 500L) <= 20L, "Expected ~500, got " + sol[0][2]);
    }

    @Test
    void marginalBalanceFeasibilityBandReadsBothStatusAndDistinctFromActiveSolver() {
        ConstructCpModel cp = new ConstructCpModel();
        cp.setMarginalBandVarThresholdForTest(0); // force feasibility-band solver path
        Map<JoinStatus, Long> filterHist = new LinkedHashMap<>();
        filterHist.put(new JoinStatus(new boolean[]{true}), 1000L);
        cp.initModel(filterHist, 3, 1000);
        cp.initDistinctModel(0, 1000L, 2000L);
        cp.addJoinDistinctValidVar(0, 0, 0);
        cp.addJoinDistinctValidVar(0, 0, 1);
        cp.addJoinDistinctValidVar(0, 0, 2);
        cp.addJoinCardinalityConstraint(500L, 1000L);
        cp.applyFKShareConstraint(0, Map.of(new java.util.ArrayList<>(List.of(0, 1, 2)), 1000L));

        var vars = cp.getStatusVars();
        cp.addMarginalBalanceTargets(List.of(
                new ConstructCpModel.MarginalTarget(List.of(vars[0][0]), 200L),
                new ConstructCpModel.MarginalTarget(List.of(vars[0][1]), 300L),
                new ConstructCpModel.MarginalTarget(List.of(vars[0][2]), 500L)
        ), 1000L);

        long[][] sol = cp.solve();
        assertEquals(1000L, sol[0][0] + sol[0][1] + sol[0][2]);
        assertTrue(Math.abs(sol[0][0] - 200L) <= 30L, "Expected 200 +/- 15%, got " + sol[0][0]);
        assertTrue(Math.abs(sol[0][1] - 300L) <= 45L, "Expected 300 +/- 15%, got " + sol[0][1]);
        assertTrue(Math.abs(sol[0][2] - 500L) <= 75L, "Expected 500 +/- 15%, got " + sol[0][2]);

        FkRange[][] distinct = cp.getDistinctResult(0);
        int totalDistinctRange = distinct[0][0].totalRange + distinct[0][1].totalRange + distinct[0][2].totalRange;
        assertTrue(totalDistinctRange >= 500 && totalDistinctRange <= 1000,
                "Expected distinct range in [500, 1000] from activeSolver, got " + totalDistinctRange);
    }

    @Test
    void distinctFkSkewMatchesTightenedBound() throws Exception {
        java.lang.reflect.Field f = ConstructCpModel.class.getDeclaredField("DISTINCT_FK_SKEW");
        f.setAccessible(true);
        double skew = f.getDouble(null);
        assertEquals(1.58, skew, 1e-9);
    }
}
