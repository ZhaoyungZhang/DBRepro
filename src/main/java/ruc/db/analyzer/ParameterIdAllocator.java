package ruc.db.analyzer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ruc.db.generator.constraintchain.filter.Parameter;

/** Assigns stable, workload-wide parameter IDs before plans and SQL templates are persisted. */
final class ParameterIdAllocator {

    private ParameterIdAllocator() {
    }

    /**
     * Renumber all parameters belonging to one SQL statement.
     *
     * <p>Plan branches may be parsed by independent parser instances and therefore all start
     * at ID 0. IDs must be made unique before QueryWriter emits Mirage markers. Semantically
     * identical parameters in the same SQL statement intentionally share an ID because
     * QueryWriter replaces all matching occurrences with one marker.</p>
     *
     * @return the next unused workload-wide ID
     */
    static int assign(List<Parameter> parameters, int nextId) {
        nextId = Math.max(1, nextId);
        Map<LogicalParameterKey, Integer> logicalIds = new HashMap<>();
        for (Parameter parameter : parameters) {
            LogicalParameterKey key = new LogicalParameterKey(
                    parameter.getOperand(),
                    parameter.getRealDataValue(),
                    parameter.getType(),
                    parameter.isSubPlan(),
                    parameter.getSubstringStart(),
                    parameter.getSubstringLength());
            Integer assigned = logicalIds.get(key);
            if (assigned == null) {
                assigned = nextId++;
                logicalIds.put(key, assigned);
            }
            parameter.setId(assigned);
        }
        return nextId;
    }

    private record LogicalParameterKey(String operand,
                                       String value,
                                       Parameter.ParameterType type,
                                       boolean subPlan,
                                       int substringStart,
                                       int substringLength) {
    }
}
