package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.domain.SiteSyncState;
import com.bitbi.dfm.delta.domain.SiteSyncStateRepository;
import com.bitbi.dfm.delta.domain.events.CheckpointDueRecordedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Writing and serving a full session's checkpoint request (issue #408).
 */
@DisplayName("CheckpointDueService")
class CheckpointDueServiceTest {

    private static final UUID SITE = UUID.randomUUID();

    private final SiteSyncStateRepository repository = mock(SiteSyncStateRepository.class);
    private final com.bitbi.dfm.delta.domain.ChangelogSegmentRepository segmentRepository =
            mock(com.bitbi.dfm.delta.domain.ChangelogSegmentRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final CheckpointDueService service =
            new CheckpointDueService(repository, segmentRepository, new DeltaMetrics(registry), events);

    private SiteSyncState rebaselinedRow() {
        SiteSyncState state = SiteSyncState.initial(SITE);
        state.resetForRebaseline(0L);
        when(repository.findBySiteId(SITE)).thenReturn(Optional.of(state));
        return state;
    }

    @Test
    @DisplayName("a full session that recorded anything writes the request and announces it")
    void writesTheRequest() {
        SiteSyncState state = rebaselinedRow();

        service.afterFullSession(SITE, 250L, true);

        assertThat(state.getCheckpointDueSeq()).isEqualTo(250L);
        assertThat(state.getCheckpointDueEpoch()).isEqualTo(state.getBaselineEpoch());
        verify(repository).save(state);
        verify(events).publishEvent(new CheckpointDueRecordedEvent(SITE, 250L, state.getBaselineEpoch()));
    }

    @Test
    @DisplayName("an empty full session clears a request left from before and announces nothing")
    void emptySessionClears() {
        SiteSyncState state = rebaselinedRow();
        state.requestCheckpoint(100L);

        service.afterFullSession(SITE, 100L, false);

        assertThat(state.hasCheckpointDue()).isFalse();
        verify(repository).save(state);
        verify(events, never()).publishEvent(any());
    }

    @Test
    @DisplayName("an empty full session with no request writes nothing")
    void emptySessionWithoutRequestWritesNothing() {
        rebaselinedRow();

        service.afterFullSession(SITE, 0L, false);

        verify(repository, never()).save(any());
        verify(events, never()).publishEvent(any());
    }

    @Test
    @DisplayName("a covered request times its wait (outside a transaction: at once)")
    void coveredRequestIsTimed() {
        service.onCovered(SITE, 250L, 260L, LocalDateTime.now(ZoneOffset.UTC).minusSeconds(30));

        assertThat(registry.get("delta.checkpoint.due.wait").timer().count()).isEqualTo(1L);
        assertThat(registry.get("delta.checkpoint.due.wait").timer().totalTime(java.util.concurrent.TimeUnit.SECONDS))
                .isGreaterThanOrEqualTo(29.0);
    }

    @Test
    @DisplayName("a request of the current epoch is pending, with whether a build holds the site now")
    void pendingRequest() {
        SiteSyncState state = rebaselinedRow();
        state.requestCheckpoint(250L);
        when(repository.isCheckpointClaimHeld(SITE)).thenReturn(true);

        assertThat(service.pending(SITE)).hasValueSatisfying(pending -> {
            assertThat(pending.forSeq()).isEqualTo(250L);
            assertThat(pending.since()).isEqualTo(state.getCheckpointDueAt());
            assertThat(pending.building()).isTrue();
        });
    }

    @Test
    @DisplayName("a request of a discarded epoch is not shown as pending")
    void staleRequestIsNotPending() {
        SiteSyncState state = rebaselinedRow();
        state.requestCheckpoint(250L);
        org.springframework.test.util.ReflectionTestUtils.setField(state, "checkpointDueEpoch",
                state.getBaselineEpoch() - 1);

        assertThat(service.pending(SITE)).isEmpty();
    }

    @Test
    @DisplayName("no request, no row: nothing pending")
    void nothingPending() {
        rebaselinedRow();
        assertThat(service.pending(SITE)).isEmpty();
        when(repository.findBySiteId(SITE)).thenReturn(Optional.empty());
        assertThat(service.pending(SITE)).isEmpty();
    }

    @Test
    @DisplayName("the wait timer and the given-up counter exist from startup")
    void metersRegisteredAtZero() {
        assertThat(registry.get("delta.checkpoint.due.wait").timer().count()).isZero();
        assertThat(registry.get("delta.checkpoint.due.given-up").counter().count()).isZero();
    }
}
