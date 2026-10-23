package dev.loyalty.platform.pr002;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

final class LockWaitGraph {

    record Waiter(int pid, int[] blockingPids) {
    }

    private LockWaitGraph() {
    }

    static Set<Integer> pidsTransitivelyBlockedBy(int holderPid, Collection<Waiter> waiters) {
        Map<Integer, int[]> blocking = new HashMap<>();
        for (Waiter waiter : waiters) {
            blocking.put(waiter.pid(), waiter.blockingPids() == null ? new int[0] : waiter.blockingPids());
        }
        Set<Integer> matched = new LinkedHashSet<>();
        for (int pid : blocking.keySet()) {
            if (pid != holderPid && reaches(pid, holderPid, blocking, new HashSet<>())) {
                matched.add(pid);
            }
        }
        return matched;
    }

    private static boolean reaches(int pid, int holderPid, Map<Integer, int[]> blocking, Set<Integer> visiting) {
        if (!visiting.add(pid)) {
            return false;
        }
        for (int blocker : blocking.getOrDefault(pid, new int[0])) {
            if (blocker == holderPid || reaches(blocker, holderPid, blocking, visiting)) {
                return true;
            }
        }
        return false;
    }
}
