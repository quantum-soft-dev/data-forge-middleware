package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.application.DeltaSyncStateService.RebaselineCancellation;
import com.bitbi.dfm.delta.domain.CheckpointBuildAbort;
import com.bitbi.dfm.delta.domain.CheckpointRebuildOutcome;
import com.bitbi.dfm.delta.domain.SiteSyncState;
import com.bitbi.dfm.delta.domain.SiteSyncStateRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * #8 — the sync-state service mirrors the submitted schema version so GetSyncState and SessionStart
 * validation see the version the server holds (previously site_sync_state.schema_version stayed 0).
 */
class DeltaSyncStateServiceTest {

    private static final UUID SITE = UUID.randomUUID();

    private final SiteSyncStateRepository repository = mock(SiteSyncStateRepository.class);
    private final CheckpointDueService checkpointDueService = mock(CheckpointDueService.class);
    private final DeltaSyncStateService service = new DeltaSyncStateService(repository, checkpointDueService);

    @Test
    void recordSchemaVersionPersistsAndIsReadBackByGetSyncState() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());

        service.recordSchemaVersion(SITE, 3);

        ArgumentCaptor<SiteSyncState> saved = ArgumentCaptor.forClass(SiteSyncState.class);
        verify(repository).save(saved.capture());
        assertEquals(3, saved.getValue().getSchemaVersion());
    }

    @Test
    void getSyncStateReturnsStoredSchemaVersion() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.recordSchemaVersion(5);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        assertEquals(5, service.getSyncState(SITE).schemaVersion());
    }

    @Test
    void getSyncStateDefaultsToZeroWhenNeverSynced() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());
        assertEquals(0, service.getSyncState(SITE).schemaVersion());
        verify(repository, never()).save(any());
    }

    @Test
    void recordCheckpointAdvancesWhenHigher() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.recordCheckpoint(50L);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordCheckpoint(SITE, 80L);

        assertEquals(80L, state.getLastCheckpointSeq());
        verify(repository).save(state);
    }

    @Test
    void recordCheckpointIsMonotonicAndIgnoresRegression() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.recordCheckpoint(80L);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordCheckpoint(SITE, 50L); // stale/concurrent rebuild

        assertEquals(80L, state.getLastCheckpointSeq(), "checkpoint pointer must not regress");
        verify(repository, never()).save(any());
    }

    // --- #408: the pointer write clears a covered checkpoint request ---

    @Test
    void recordCheckpointClearsARequestItCoversInTheSameWrite() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.resetForRebaseline(0L);
        state.requestCheckpoint(250L);
        LocalDateTime requestedAt = state.getCheckpointDueAt();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordCheckpoint(SITE, 250L);

        assertEquals(250L, state.getLastCheckpointSeq());
        assertFalse(state.hasCheckpointDue(), "the request is served by this checkpoint");
        verify(repository).save(state);
        verify(checkpointDueService).onCovered(SITE, 250L, 250L, requestedAt);
    }

    @Test
    void recordCheckpointBelowTheRequestLeavesItStanding() {
        // #374: a snapshot with a tail behind it is built in two ticks; an earlier pointer must not
        // clear a request for a later seq.
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.resetForRebaseline(0L);
        state.requestCheckpoint(250L);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordCheckpoint(SITE, 200L);

        assertTrue(state.hasCheckpointDue());
        verify(checkpointDueService, never()).onCovered(any(), anyLong(), anyLong(), any());
    }

    // --- B2: persistent rebaseline/rebuild request flags ---

    @Test
    void getSyncStateReportsNeedRebaselineWhenFlagSet() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebaseline();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        assertTrue(service.getSyncState(SITE).needRebaseline());
    }

    @Test
    void getSyncStateReportsProceedWhenFlagNotSet() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(SiteSyncState.initial(SITE)));
        assertFalse(service.getSyncState(SITE).needRebaseline());
    }

    @Test
    void requestRebaselineSetsFlagAndPersistsCreatingRowIfAbsent() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());

        service.requestRebaseline(SITE);

        ArgumentCaptor<SiteSyncState> saved = ArgumentCaptor.forClass(SiteSyncState.class);
        verify(repository).save(saved.capture());
        assertTrue(saved.getValue().isRebaselineRequested());
    }

    @Test
    void requestRebuildSetsFlagAndPersists() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        assertTrue(service.requestRebuild(SITE), "newly flagged request must report true");

        assertTrue(state.isRebuildRequested());
        verify(repository).save(state);
    }

    @Test
    void requestRebuildIsIdempotentWhenAlreadyFlagged() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebuild();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        assertFalse(service.requestRebuild(SITE), "already-flagged request must report false");
        verify(repository, never()).save(any());
    }

    @Test
    void cancelRebaselineClearsFlagAndPersists() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebaseline();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        assertEquals(RebaselineCancellation.CLEARED_BEFORE_NOTICE, service.cancelRebaseline(SITE),
                "a request the client was never told about is provably called off");

        assertFalse(state.isRebaselineRequested());
        verify(repository).save(state);
    }

    @Test
    void cancelRebaselineLeavesTheRestOfTheRowUntouched() {
        // Issue #84 acceptance: cancelling must leave site_sync_state exactly as it was before the
        // request — only the flag moves, so the client resumes ordinary delta from lastAppliedSeq.
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.advanceWatermark(100L);
        state.recordCheckpoint(50L);
        state.recordSchemaVersion(3);
        state.requestRebaseline();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.cancelRebaseline(SITE);

        assertEquals(100L, state.getLastAppliedSeq());
        assertEquals(50L, state.getLastCheckpointSeq());
        assertNotNull(state.getLastCheckpointAt());
        assertEquals(3, state.getSchemaVersion());
        assertFalse(service.getSyncState(SITE).needRebaseline(), "GetSyncState must answer PROCEED again");
    }

    @Test
    void cancelRebaselineIsNoOpWhenNothingPending() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(SiteSyncState.initial(SITE)));

        assertEquals(RebaselineCancellation.NOT_PENDING, service.cancelRebaseline(SITE),
                "cancelling with no pending request must report NOT_PENDING");
        verify(repository, never()).save(any());
    }

    @Test
    void cancelRebaselineIsNoOpWhenRowAbsent() {
        // Never-synced site: no row means PROCEED already — do not materialize one just to clear a flag.
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());

        assertEquals(RebaselineCancellation.NOT_PENDING, service.cancelRebaseline(SITE));
        verify(repository, never()).save(any());
    }

    @Test
    void markRebaselineNotifiedIsOneConditionalStatement() {
        // #84 review: a load-modify-save stamp can land after a concurrent cancellation cleared the
        // request, leaving the row claiming the client was told about a request that is gone. The
        // predicate lives in the UPDATE instead, so the write cancels itself.
        service.markRebaselineNotified(SITE);

        verify(repository).markRebaselineNotified(eq(SITE), any(LocalDateTime.class));
        verify(repository, never()).findBySiteId(SITE);
        verify(repository, never()).save(any());
    }

    @Test
    void syncStateViewCarriesTheNotificationSoPollsDoNotRestamp() {
        // The flag stays raised for the whole snapshot upload, so GetSyncState must be able to tell
        // "already stamped" without a second round-trip on every poll.
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebaseline();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));
        assertFalse(service.getSyncState(SITE).rebaselineNotified());

        state.markRebaselineNotified();
        assertTrue(service.getSyncState(SITE).rebaselineNotified());
    }

    @Test
    void cancelReportsWhetherTheClientHadAlreadyBeenTold() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebaseline();
        state.markRebaselineNotified();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        assertEquals(RebaselineCancellation.CLEARED_AFTER_NOTICE, service.cancelRebaseline(SITE),
                "the client already had the order, so the cancellation may lose the race");
        assertNull(state.getRebaselineNotifiedAt(), "cancelling must forget the notification too");
    }

    @Test
    void resetForRebaselineForgetsTheNotification() {
        // The snapshot committed: the next request starts from a clean slate.
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebaseline();
        state.markRebaselineNotified();

        state.resetForRebaseline(41L);

        assertFalse(state.isRebaselineRequested());
        assertNull(state.getRebaselineNotifiedAt());
    }

    @Test
    void findSitesWithPendingRebuildDelegatesToRepository() {
        when(repository.findSiteIdsWithRebuildRequested()).thenReturn(java.util.List.of(SITE));
        assertEquals(java.util.List.of(SITE), service.findSitesWithPendingRebuild());
    }

    @Test
    void recordRebuildOutcomeResetsFlagAndStampsTheVerdict() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebuild();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordRebuildOutcome(SITE, CheckpointRebuildOutcome.DEFERRED, "budget held");

        assertFalse(state.isRebuildRequested());
        assertEquals(CheckpointRebuildOutcome.DEFERRED, state.getLastRebuildOutcome());
        assertEquals("budget held", state.getLastRebuildMessage());
        assertNotNull(state.getLastRebuildOutcomeAt());
        verify(repository).save(state);
    }

    @Test
    void recordRebuildOutcomeIsNoOpWhenRowAbsent() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());
        service.recordRebuildOutcome(SITE, CheckpointRebuildOutcome.COMPLETED, null);
        verify(repository, never()).save(any());
    }

    @Test
    void recordCheckpointBuildAbortStampsASiteThatStillHasNoCheckpoint() {
        // Issue #224: the first nightly visit that produces nothing is what distinguishes
        // "not due yet" from "already tried and failed". last_checkpoint_seq is still 0.
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.advanceWatermark(1_155L);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordCheckpointBuildAbort(SITE, CheckpointBuildAbort.FOLD_TOO_LARGE, "fold outgrew the budget");

        assertEquals(CheckpointBuildAbort.FOLD_TOO_LARGE, state.getLastCheckpointBuildAbort());
        assertEquals("fold outgrew the budget", state.getLastCheckpointBuildMessage());
        assertNotNull(state.getLastCheckpointBuildAbortAt());
        verify(repository).save(state);
    }

    @Test
    void recordCheckpointBuildAbortDoesNotWriteOnceACheckpointExists() {
        // DoD: no write on a healthy (or already-checkpointed) site. The lag surface already
        // distinguishes a later abort; touching these columns would be a write the first-checkpoint
        // UI does not read.
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.recordCheckpoint(80L);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));

        service.recordCheckpointBuildAbort(SITE, CheckpointBuildAbort.FAILED, "boom");

        assertNull(state.getLastCheckpointBuildAbort());
        verify(repository, never()).save(any());
    }

    @Test
    void recordCheckpointBuildAbortIsNoOpWhenRowAbsent() {
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());
        service.recordCheckpointBuildAbort(SITE, CheckpointBuildAbort.DEFERRED, "budget held");
        verify(repository, never()).save(any());
    }

    @Test
    void siteSyncStateUpdatesOnlyDirtyColumns() {
        // All mutators are load-modify-save on one row with no @Version: without @DynamicUpdate,
        // Hibernate flushes the FULL row, so an ingestion tx that loaded the row before a
        // concurrent requestRebaseline commit would write back the stale flag=false and silently
        // drop the acknowledged rebaseline (review r3). Dynamic updates confine each tx to the
        // columns it actually changed.
        assertTrue(SiteSyncState.class.isAnnotationPresent(org.hibernate.annotations.DynamicUpdate.class),
                "SiteSyncState must use @DynamicUpdate so concurrent single-field writers cannot "
                        + "clobber each other's columns (lost rebaseline/rebuild flags)");
    }

    @Test
    void resetForRebaselineClearsRebaselineFlag() {
        // The flag is consumed when the FULL_SNAPSHOT session actually starts
        // (DeltaRebaselineService.reset -> resetForRebaseline).
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.requestRebaseline();

        state.resetForRebaseline(41L);

        assertFalse(state.isRebaselineRequested());
        assertEquals(41L, state.getLastAppliedSeq());
    }
}
