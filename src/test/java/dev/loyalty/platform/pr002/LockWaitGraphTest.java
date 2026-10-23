package dev.loyalty.platform.pr002;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LockWaitGraphTest {

    @Test
    void foreignWaiterWithAnotherHolderIsNotCountedAsCompetition() {
        List<LockWaitGraph.Waiter> waiters = List.of(
                new LockWaitGraph.Waiter(20, new int[] {10}),
                new LockWaitGraph.Waiter(21, new int[] {20}),
                new LockWaitGraph.Waiter(99, new int[] {50}));

        assertThat(LockWaitGraph.pidsTransitivelyBlockedBy(10, waiters)).containsExactly(20, 21);
    }
}
