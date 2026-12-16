package com.bitbi.dfm.delta.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The checkpoint request a full session leaves on its site (issue #408).
 *
 * <p>A request names the seq a checkpoint must reach and the baseline epoch it was opened in. It
 * is durable, one per site, cleared by whatever discards the baseline it names, and settled once a
 * checkpoint of the same epoch reaches its seq.</p>
 */
@DisplayName("SiteSyncState — checkpoint request after a full session")
class SiteSyncStateCheckpointDueTest {

    private static SiteSyncState rebaselined(long lastAppliedSeq) {
        SiteSyncState state = SiteSyncState.initial(UUID.randomUUID());
        state.resetForRebaseline(lastAppliedSeq);
        return state;
    }

    @Test
    @DisplayName("a new site carries no request")
    void shouldStartWithoutARequest() {
        SiteSyncState state = SiteSyncState.initial(UUID.randomUUID());

        assertThat(state.hasCheckpointDue()).isFalse();
        assertThat(state.getCheckpointDueSeq()).isNull();
        assertThat(state.getCheckpointDueEpoch()).isNull();
        assertThat(state.getCheckpointDueAt()).isNull();
        assertThat(state.getCheckpointDueAttempts()).isZero();
        assertThat(state.getCheckpointDueRetryAt()).isNull();
    }

    @Test
    @DisplayName("a request records the seq, the current epoch and when, with no attempt spent")
    void shouldRecordTheRequest() {
        SiteSyncState state = rebaselined(0L);
        state.advanceWatermark(5_020_646L);
        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);

        state.requestCheckpoint(5_020_646L);

        assertThat(state.hasCheckpointDue()).isTrue();
        assertThat(state.getCheckpointDueSeq()).isEqualTo(5_020_646L);
        assertThat(state.getCheckpointDueEpoch()).isEqualTo(state.getBaselineEpoch());
        assertThat(state.getCheckpointDueAt()).isAfter(before);
        assertThat(state.getCheckpointDueAttempts()).isZero();
        assertThat(state.getCheckpointDueRetryAt()).isNull();
    }

    @Test
    @DisplayName("a new request replaces the old one and resets its backoff (one request per site)")
    void shouldReplaceTheRequest() {
        SiteSyncState state = rebaselined(0L);
        state.requestCheckpoint(100L);
        state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0,
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));

        state.resetForRebaseline(100L);
        state.requestCheckpoint(250L);

        assertThat(state.getCheckpointDueSeq()).isEqualTo(250L);
        assertThat(state.getCheckpointDueEpoch()).isEqualTo(state.getBaselineEpoch());
        assertThat(state.getCheckpointDueAttempts()).isZero();
        assertThat(state.getCheckpointDueRetryAt()).isNull();
    }

    @Test
    @DisplayName("clearing drops every request column")
    void shouldClearTheRequest() {
        SiteSyncState state = rebaselined(0L);
        state.requestCheckpoint(100L);
        state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0,
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1));

        state.clearCheckpointDue();

        assertThat(state.hasCheckpointDue()).isFalse();
        assertThat(state.getCheckpointDueSeq()).isNull();
        assertThat(state.getCheckpointDueEpoch()).isNull();
        assertThat(state.getCheckpointDueAt()).isNull();
        assertThat(state.getCheckpointDueAttempts()).isZero();
        assertThat(state.getCheckpointDueRetryAt()).isNull();
    }

    @Test
    @DisplayName("requesting does not look like sync activity")
    void shouldNotMoveUpdatedAt() {
        // The commit that writes the request has already advanced the watermark; stalled is a
        // statement about the client, and the request is the server's own bookkeeping.
        SiteSyncState state = rebaselined(0L);
        LocalDateTime before = state.getUpdatedAt();

        state.requestCheckpoint(10L);
        state.clearCheckpointDue();

        assertThat(state.getUpdatedAt()).isEqualTo(before);
    }

    @Nested
    @DisplayName("resets discard the request with the baseline it names")
    class Resets {

        @Test
        @DisplayName("an ordinary re-baseline clears it")
        void rebaselineClearsTheRequest() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);

            state.resetForRebaseline(100L);

            assertThat(state.hasCheckpointDue()).isFalse();
            assertThat(state.getCheckpointDueAttempts()).isZero();
            assertThat(state.getCheckpointDueRetryAt()).isNull();
        }

        @Test
        @DisplayName("a wipe clears it")
        void wipeClearsTheRequest() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0,
                    LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1));

            state.resetForWipe();

            assertThat(state.hasCheckpointDue()).isFalse();
            assertThat(state.getCheckpointDueAttempts()).isZero();
            assertThat(state.getCheckpointDueRetryAt()).isNull();
        }
    }

    @Nested
    @DisplayName("settling against the checkpoint pointer")
    class Settle {

        @Test
        @DisplayName("no request settles to NONE and changes nothing")
        void noRequest() {
            SiteSyncState state = rebaselined(0L);

            assertThat(state.settleCheckpointDueIfCovered()).isEqualTo(CheckpointDueSettlement.NONE);
            assertThat(state.hasCheckpointDue()).isFalse();
        }

        @Test
        @DisplayName("a pointer below forSeq leaves the request PENDING")
        void pointerBelow() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            state.recordCheckpoint(99L);

            assertThat(state.settleCheckpointDueIfCovered()).isEqualTo(CheckpointDueSettlement.PENDING);
            assertThat(state.getCheckpointDueSeq()).isEqualTo(100L);
        }

        @Test
        @DisplayName("a pointer at forSeq in the same epoch clears it as COVERED")
        void pointerAt() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            state.recordCheckpoint(100L);

            assertThat(state.settleCheckpointDueIfCovered()).isEqualTo(CheckpointDueSettlement.COVERED);
            assertThat(state.hasCheckpointDue()).isFalse();
        }

        @Test
        @DisplayName("a pointer past forSeq (a nightly fold took the DELTA tail too) clears it as COVERED")
        void pointerPast() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            state.recordCheckpoint(180L);

            assertThat(state.settleCheckpointDueIfCovered()).isEqualTo(CheckpointDueSettlement.COVERED);
            assertThat(state.hasCheckpointDue()).isFalse();
        }

        @Test
        @DisplayName("a request of another epoch is dropped as STALE, whatever the pointer says")
        void staleEpoch() {
            // A pod that predates #408 can re-baseline or wipe without clearing the request; the
            // epoch it named is gone, and its seq means nothing in the new one.
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(500L);
            simulatePreChangeReset(state);
            state.recordCheckpoint(10L);

            assertThat(state.settleCheckpointDueIfCovered()).isEqualTo(CheckpointDueSettlement.STALE);
            assertThat(state.hasCheckpointDue()).isFalse();
        }
    }

    @Nested
    @DisplayName("a failed build is scoped to the request it read")
    class Failure {

        @Test
        @DisplayName("spends one attempt and sets the retry time")
        void spendsAnAttempt() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            LocalDateTime retryAt = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(2);

            boolean recorded = state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0, retryAt);

            assertThat(recorded).isTrue();
            assertThat(state.getCheckpointDueAttempts()).isEqualTo(1);
            assertThat(state.getCheckpointDueRetryAt()).isEqualTo(retryAt);
            assertThat(state.getCheckpointDueSeq()).isEqualTo(100L);
        }

        @Test
        @DisplayName("is refused when a new full session replaced the request meanwhile")
        void refusedForAReplacedRequest() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            long readEpoch = state.getBaselineEpoch();
            state.resetForRebaseline(100L);
            state.requestCheckpoint(250L);

            boolean recorded = state.recordCheckpointDueFailure(100L, readEpoch, 0,
                    LocalDateTime.now(ZoneOffset.UTC).plusMinutes(2));

            assertThat(recorded).isFalse();
            assertThat(state.getCheckpointDueAttempts()).isZero();
            assertThat(state.getCheckpointDueRetryAt()).isNull();
        }

        @Test
        @DisplayName("is refused when another worker already spent this attempt")
        void refusedForASpentAttempt() {
            SiteSyncState state = rebaselined(0L);
            state.requestCheckpoint(100L);
            LocalDateTime first = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1);
            state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0, first);

            boolean recorded = state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0,
                    first.plusHours(1));

            assertThat(recorded).isFalse();
            assertThat(state.getCheckpointDueAttempts()).isEqualTo(1);
            assertThat(state.getCheckpointDueRetryAt()).isEqualTo(first);
        }

        @Test
        @DisplayName("is refused when there is no request")
        void refusedWithoutARequest() {
            SiteSyncState state = rebaselined(0L);

            assertThat(state.recordCheckpointDueFailure(100L, state.getBaselineEpoch(), 0,
                    LocalDateTime.now(ZoneOffset.UTC))).isFalse();
            assertThat(state.hasCheckpointDue()).isFalse();
        }
    }

    /**
     * What a pod that predates #408 does on a re-baseline: the epoch moves and the request columns,
     * which that pod does not know, are left as they were.
     */
    private static void simulatePreChangeReset(SiteSyncState state) {
        Long seq = state.getCheckpointDueSeq();
        Long epoch = state.getCheckpointDueEpoch();
        LocalDateTime at = state.getCheckpointDueAt();
        state.resetForRebaseline(state.getLastAppliedSeq());
        org.springframework.test.util.ReflectionTestUtils.setField(state, "checkpointDueSeq", seq);
        org.springframework.test.util.ReflectionTestUtils.setField(state, "checkpointDueEpoch", epoch);
        org.springframework.test.util.ReflectionTestUtils.setField(state, "checkpointDueAt", at);
    }
}
