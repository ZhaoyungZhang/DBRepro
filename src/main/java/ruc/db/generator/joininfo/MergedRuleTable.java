package ruc.db.generator.joininfo;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class MergedRuleTable {
    Map<JoinStatus, Rule> status2Rule = new HashMap<>();
    private volatile long[] rangeStarts;
    private volatile long[] rangeEnds;
    private volatile JoinStatus[] rangeStatuses;

    private static class Rule {
        long[] beforeNums;
        long[] delta;
        int totalSize;
        long assignCounter;
        long assignMaxIndexForTheBatchCounter;

        public Rule(long[] beforeNums, long[] delta, int totalSize, long assignCounter, long assignMaxIndexForTheBatchCounter) {
            this.beforeNums = beforeNums;
            this.delta = delta;
            this.totalSize = totalSize;
            this.assignCounter = assignCounter;
            this.assignMaxIndexForTheBatchCounter = assignMaxIndexForTheBatchCounter;
        }

        public long findDelta(long fkIndex) {
            int left = 0;
            int right = beforeNums.length - 1;
            int index = 0; // 初始值为-1，表示没有找到小于等于a的元素

            while (left <= right) {
                int mid = left + (right - left) / 2;

                if (beforeNums[mid] <= fkIndex) {
                    index = mid; // 更新结果
                    left = mid + 1; // 继续在右侧查找更大的元素
                } else {
                    right = mid - 1; // 在左侧查找
                }
            }

            return delta[index];
        }
    }

    public MergedRuleTable(Map<JoinStatus, List<PkRange>> mergedRules) {
        for (Map.Entry<JoinStatus, List<PkRange>> status2PkRanges : mergedRules.entrySet()) {
            int totalNum = 0;
            long[] beforeNums = new long[status2PkRanges.getValue().size()];
            long[] delta = new long[status2PkRanges.getValue().size()];
            int i = 0;
            for (PkRange pkRange : status2PkRanges.getValue()) {
                beforeNums[i] = totalNum;
                delta[i] = pkRange.start() - totalNum;
                totalNum += (int) (pkRange.end() - pkRange.start());
                i++;
            }
            status2Rule.put(status2PkRanges.getKey(), new Rule(beforeNums, delta, totalNum, 0L, 0L));
        }
    }

    public JoinStatus[] getPkStatus(boolean withNull) {
        JoinStatus[] pkStatuses = new JoinStatus[status2Rule.size()];
        int i = 0;
        for (JoinStatus joinStatus : status2Rule.keySet()) {
            pkStatuses[i++] = joinStatus;
        }
        // deal with null
        if (withNull) {
            int statusLength = new ArrayList<>(status2Rule.keySet()).getFirst().status().length;
            JoinStatus allFalseStatus = new JoinStatus(new boolean[statusLength]);
            if (!status2Rule.containsKey(allFalseStatus)) {
                JoinStatus[] copy = new JoinStatus[pkStatuses.length + 1];
                System.arraycopy(pkStatuses, 0, copy, 0, pkStatuses.length);
                copy[copy.length - 1] = allFalseStatus;
                pkStatuses = copy;
            }
        }
        return pkStatuses;
    }

    public boolean containsStatus(JoinStatus status) {
        return status2Rule.containsKey(status);
    }

    public long getStatusSize(JoinStatus status) {
        Rule rule = status2Rule.get(status);
        return rule == null ? 0L : rule.totalSize;
    }

    public void refreshRuleCounter() {
        status2Rule.values().forEach(rule -> {
            rule.assignCounter += rule.assignMaxIndexForTheBatchCounter;
            rule.assignMaxIndexForTheBatchCounter = 0;
        });
    }

    public long getKey(JoinStatus joinStatus, long index) {
        Rule rule = status2Rule.get(joinStatus);
        if (rule == null) {
            return Long.MIN_VALUE;
        }
        if (index < 0) {
            index = ThreadLocalRandom.current().nextInt(rule.totalSize);
        } else {
            if (rule.assignMaxIndexForTheBatchCounter < index) {
                rule.assignMaxIndexForTheBatchCounter = index;
            }
            index += rule.assignCounter;
        }
        return index + rule.findDelta(index);
    }

    private void ensureIntervalIndex() {
        if (rangeStarts != null) {
            return;
        }
        synchronized (this) {
            if (rangeStarts != null) {
                return;
            }
            int totalIntervals = 0;
            for (Rule rule : status2Rule.values()) {
                totalIntervals += rule.beforeNums.length;
            }
            long[][] raw = new long[totalIntervals][2];
            JoinStatus[] rawStatus = new JoinStatus[totalIntervals];
            int idx = 0;
            for (Map.Entry<JoinStatus, Rule> e : status2Rule.entrySet()) {
                JoinStatus st = e.getKey();
                Rule rule = e.getValue();
                for (int i = 0; i < rule.beforeNums.length; i++) {
                    long start = rule.beforeNums[i] + rule.delta[i];
                    long nextBefore = (i + 1 < rule.beforeNums.length) ? rule.beforeNums[i + 1] : rule.totalSize;
                    long end = start + (nextBefore - rule.beforeNums[i]);
                    raw[idx][0] = start;
                    raw[idx][1] = end;
                    rawStatus[idx] = st;
                    idx++;
                }
            }
            Integer[] order = new Integer[totalIntervals];
            for (int i = 0; i < totalIntervals; i++) {
                order[i] = i;
            }
            Arrays.sort(order, Comparator.comparingLong(i -> raw[i][0]));
            long[] starts = new long[totalIntervals];
            long[] ends = new long[totalIntervals];
            JoinStatus[] statuses = new JoinStatus[totalIntervals];
            for (int i = 0; i < totalIntervals; i++) {
                int o = order[i];
                starts[i] = raw[o][0];
                ends[i] = raw[o][1];
                statuses[i] = rawStatus[o];
            }
            this.rangeEnds = ends;
            this.rangeStatuses = statuses;
            this.rangeStarts = starts;
        }
    }

    public JoinStatus findStatusForKey(long key) {
        ensureIntervalIndex();
        long[] starts = this.rangeStarts;
        if (starts.length == 0) {
            return null;
        }
        int pos = Arrays.binarySearch(starts, key);
        if (pos < 0) {
            pos = -pos - 2;
        }
        if (pos >= 0 && pos < starts.length && key >= starts[pos] && key < this.rangeEnds[pos]) {
            return this.rangeStatuses[pos];
        }
        return null;
    }


}
