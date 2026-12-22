package ruc.db.generator.constraintchain.agg;

import org.junit.jupiter.api.Test;
import ruc.db.generator.ConstructCpModel;
import ruc.db.generator.joininfo.JoinStatus;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ConstraintChainAggregateNodeCapacityClampTest {

    @Test
    void clampsOverscaledAggregateDistinctTargetToAvailablePkShareCapacity() {
        ConstructCpModel cp = new ConstructCpModel();
        Map<JoinStatus, Long> hist = new LinkedHashMap<>();
        hist.put(new JoinStatus(new boolean[]{true}), 231446L);
        cp.initModel(hist, 1, 231446);
        cp.initDistinctModel(0, 10000L, 231446L);

        ConstraintChainAggregateNode agg = new ConstraintChainAggregateNode(
                List.of("public.lineitem.l_suppkey"),
                new BigDecimal("0.0434265266"),
                230274L,
                10000L);
        agg.joinStatusIndex = 0;

        // Without clamping, computeDistinctTargetForCp(231446) = 10051 > 10000 (share cap) -> INFEASIBLE!
        assertEquals(10051L, agg.computeDistinctTargetForCp(231446L));

        boolean[][] canBeInput = new boolean[][]{{true}};
        agg.addJoinDistinctConstraint(cp, 231446L, canBeInput, 10000L);

        Map<ArrayList<Integer>, Long> shareLimit = new LinkedHashMap<>();
        shareLimit.put(new ArrayList<>(List.of(0)), 10000L);
        cp.applyFKShareConstraint(0, shareLimit);

        long[][] sol = assertDoesNotThrow(cp::solve);
        assertEquals(231446L, sol[0][0]);
    }
}
