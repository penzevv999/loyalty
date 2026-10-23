package dev.loyalty.platform.loyalty.points;

import java.sql.SQLException;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataRetrievalFailureException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransientConflictRetryTest {

    @Test
    void retriesDeadlockAndSerializationFailureWithinThreeAttempts() {
        TransientConflictRetry retry = new TransientConflictRetry(attempt -> { }, 3);
        int[] calls = {0};
        String value = retry.execute(() -> {
            calls[0]++;
            if (calls[0] == 1) {
                throw transientFailure("40P01");
            }
            if (calls[0] == 2) {
                throw transientFailure("40001");
            }
            return "committed";
        });
        assertThat(value).isEqualTo("committed");
        assertThat(calls[0]).isEqualTo(3);
    }

    @Test
    void thirdTransientFailureBecomesTransientConflict() {
        TransientConflictRetry retry = new TransientConflictRetry(attempt -> { }, 3);
        int[] calls = {0};
        assertThatThrownBy(() -> retry.execute(() -> {
            calls[0]++;
            throw transientFailure("40P01");
        }))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.TRANSIENT_CONFLICT);
        assertThat(calls[0]).isEqualTo(3);
    }

    @Test
    void businessAndConstraintFailuresAreNotRetried() {
        TransientConflictRetry retry = new TransientConflictRetry(attempt -> { }, 3);
        int[] business = {0};
        assertThatThrownBy(() -> retry.execute(() -> {
            business[0]++;
            throw new LoyaltyFailure(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        }))
                .isInstanceOf(LoyaltyFailure.class)
                .extracting(error -> ((LoyaltyFailure) error).code())
                .isEqualTo(LoyaltyErrorCode.INSUFFICIENT_POINTS);
        assertThat(business[0]).isEqualTo(1);

        int[] constraint = {0};
        assertThatThrownBy(() -> retry.execute(() -> {
            constraint[0]++;
            throw new DataRetrievalFailureException("fk", new SQLException("fk", "23503"));
        })).isInstanceOf(DataRetrievalFailureException.class);
        assertThat(constraint[0]).isEqualTo(1);
    }

    private static RuntimeException transientFailure(String sqlState) {
        return new DataRetrievalFailureException("conflict", new SQLException("conflict", sqlState));
    }
}
