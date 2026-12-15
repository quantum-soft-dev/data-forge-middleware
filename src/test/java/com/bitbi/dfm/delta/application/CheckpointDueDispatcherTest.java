package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.domain.CheckpointBuildAbort;
import com.bitbi.dfm.delta.domain.CheckpointDueSettlement;
import com.bitbi.dfm.delta.domain.CheckpointDueTicket;
import com.bitbi.dfm.shared.lifecycle.ApplicationShutdownSignal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The dispatcher that serves full sessions' checkpoint requests (issue #408), one drain at a time,
 * driven synchronously. Every ending of the plan's table is pinned: what spends an attempt and what
 * does not.
 */
@DisplayName("CheckpointDueDispatcher")
class CheckpointDueDispatcherTest {

    private static final int RETRY_DELAY_SECONDS = 60;
    private static final int MAX_ATTEMPTS = 7;

    private final CheckpointDueService dueService = mock(CheckpointDueService.class);
    private final CheckpointService checkpointService = mock(CheckpointService.class);
    private final CheckpointSiteClaim claim = mock(CheckpointSiteClaim.class);
    private final DeltaSyncStateService syncStateService = mock(DeltaSyncStateService.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final DeltaMetrics metrics = new DeltaMetrics(registry);
    private boolean shuttingDown;
    private final ApplicationShutdownSignal shutdownSignal = new ApplicationShutdownSignal() {
        @Override
        public boolean isShuttingDown() {
            return shuttingDown;
        }
    };

    private CheckpointDueDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        dispatcher = new CheckpointDueDispatcher(dueService, checkpointService, claim, syncStateService,
                metrics, shutdownSignal, RETRY_DELAY_SECONDS, MAX_ATTEMPTS, true);
        claimIsFree();
    }

    @SuppressWarnings("unchecked")
    private void claimIsFree() {
        when(claim.runIfFree(any(), any())).thenAnswer(invocation ->
                Optional.of(((Supplier<Object>) invocation.getArgument(1)).get()));
    }

    private static CheckpointDueTicket ticket(int attempts) {
        return new CheckpointDueTicket(UUID.randomUUID(), 500L, 3L, attempts,
                LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
    }

    private void serves(CheckpointDueTicket... tickets) {
        when(dueService.findServable(MAX_ATTEMPTS)).thenReturn(List.of(tickets));
    }

    @Test
    @DisplayName("a covered build clears the request and spends nothing")
    void servedAndCovered() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.COVERED);

        dispatcher.drainOnce();

        verify(checkpointService).buildCheckpoint(ticket.siteId(), false);
        verify(dueService).settle(ticket.siteId());
        verify(dueService, never()).recordFailure(any(), any());
    }

    @Test
    @DisplayName("the build never waits for the fold budget")
    void neverWaitsForTheFoldBudget() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.NONE);

        dispatcher.drainOnce();

        verify(checkpointService, never()).buildCheckpoint(any(), eq(true));
    }

    @Test
    @DisplayName("a claim held by another replica leaves the request and spends nothing")
    void claimHeldElsewhere() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        doReturn(Optional.empty()).when(claim).runIfFree(any(), any());

        dispatcher.drainOnce();

        verifyNoInteractions(checkpointService);
        verify(dueService, never()).recordFailure(any(), any());
        verify(dueService, never()).settle(any());
    }

    @Test
    @DisplayName("a build deferred behind the fold budget leaves the request and spends nothing")
    void deferred() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(checkpointService.buildCheckpoint(ticket.siteId(), false))
                .thenThrow(new CheckpointFoldBudget.BuildDeferredException(ticket.siteId(), 0L, false, false));

        dispatcher.drainOnce();

        verify(dueService, never()).recordFailure(any(), any());
        verify(dueService, never()).settle(any());
        verify(syncStateService, never()).recordCheckpointBuildAbort(any(), any(), any());
    }

    @Test
    @DisplayName("a build discarded under a new baseline settles (a stale request drops) and spends nothing")
    void discarded() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(checkpointService.buildCheckpoint(ticket.siteId(), false))
                .thenThrow(new CheckpointService.BuildDiscardedException(ticket.siteId(), "re-baselined"));
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.STALE);

        dispatcher.drainOnce();

        verify(dueService).settle(ticket.siteId());
        verify(dueService, never()).recordFailure(any(), any());
    }

    @Test
    @DisplayName("a build that returns without reaching forSeq is a failure")
    void notCoveredIsAFailure() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.PENDING);
        when(dueService.recordFailure(any(), any())).thenReturn(true);

        dispatcher.drainOnce();

        verify(dueService).recordFailure(eq(ticket), any());
    }

    @Test
    @DisplayName("a throwing build is a failure and records the abort the nightly visit would")
    void throwingBuild() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(checkpointService.buildCheckpoint(ticket.siteId(), false))
                .thenThrow(new CheckpointService.FoldTooLargeException(ticket.siteId(), 2_000L, 1_000L));
        when(dueService.recordFailure(any(), any())).thenReturn(true);

        dispatcher.drainOnce();

        verify(dueService).recordFailure(eq(ticket), any());
        verify(syncStateService).recordCheckpointBuildAbort(eq(ticket.siteId()),
                eq(CheckpointBuildAbort.FOLD_TOO_LARGE), anyString());
    }

    @Test
    @DisplayName("an unreadable frame is a failure recorded as FRAME_UNAVAILABLE")
    void frameUnavailable() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(checkpointService.buildCheckpoint(ticket.siteId(), false))
                .thenThrow(new CheckpointService.FramePresenceUnknownException(ticket.siteId(), 0L));
        when(dueService.recordFailure(any(), any())).thenReturn(true);

        dispatcher.drainOnce();

        verify(dueService).recordFailure(eq(ticket), any());
        verify(syncStateService).recordCheckpointBuildAbort(eq(ticket.siteId()),
                eq(CheckpointBuildAbort.FRAME_UNAVAILABLE), anyString());
    }

    @ParameterizedTest(name = "attempts already spent = {0} -> waits {1} x the base delay")
    @CsvSource({"0, 1", "1, 2", "2, 4", "5, 32", "6, 64", "9, 64"})
    @DisplayName("the retry pause doubles per attempt up to 64 x")
    void backoffDoubles(int attemptsSpent, int multiplier) {
        CheckpointDueTicket ticket = ticket(attemptsSpent);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.PENDING);
        when(dueService.recordFailure(any(), any())).thenReturn(true);
        LocalDateTime before = LocalDateTime.now(ZoneOffset.UTC);

        dispatcher.drainOnce();

        ArgumentCaptor<LocalDateTime> retryAt = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(dueService).recordFailure(eq(ticket), retryAt.capture());
        long seconds = Duration.between(before, retryAt.getValue()).toSeconds();
        assertThat(seconds).isBetween((long) RETRY_DELAY_SECONDS * multiplier - 2,
                (long) RETRY_DELAY_SECONDS * multiplier + 2);
    }

    @Test
    @DisplayName("the last allowed failure gives the request up: counted once")
    void givesUpAtTheCap() {
        CheckpointDueTicket ticket = ticket(MAX_ATTEMPTS - 1);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.PENDING);
        when(dueService.recordFailure(any(), any())).thenReturn(true);

        dispatcher.drainOnce();

        assertThat(registry.get("delta.checkpoint.due.given-up").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a failure below the cap is not counted as given up")
    void belowTheCapIsNotGivenUp() {
        CheckpointDueTicket ticket = ticket(MAX_ATTEMPTS - 2);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.PENDING);
        when(dueService.recordFailure(any(), any())).thenReturn(true);

        dispatcher.drainOnce();

        assertThat(registry.get("delta.checkpoint.due.given-up").counter().count()).isZero();
    }

    @Test
    @DisplayName("a failure the row refused (the request changed) is not counted as given up")
    void refusedFailureIsNotGivenUp() {
        CheckpointDueTicket ticket = ticket(MAX_ATTEMPTS - 1);
        serves(ticket);
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.PENDING);
        when(dueService.recordFailure(any(), any())).thenReturn(false);

        dispatcher.drainOnce();

        assertThat(registry.get("delta.checkpoint.due.given-up").counter().count()).isZero();
    }

    @Test
    @DisplayName("a build failing while the pod shuts down spends nothing (#162)")
    void shutdownFailureSpendsNothing() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(checkpointService.buildCheckpoint(ticket.siteId(), false)).thenAnswer(invocation -> {
            shuttingDown = true;
            throw new IllegalStateException("data source closed");
        });

        dispatcher.drainOnce();

        verify(dueService, never()).recordFailure(any(), any());
        verify(syncStateService, never()).recordCheckpointBuildAbort(any(), any(), any());
    }

    @Test
    @DisplayName("a build ended by shutdown short of forSeq spends nothing")
    void shutdownEndedBuildSpendsNothing() {
        CheckpointDueTicket ticket = ticket(0);
        serves(ticket);
        when(checkpointService.buildCheckpoint(ticket.siteId(), false)).thenAnswer(invocation -> {
            shuttingDown = true;
            return java.util.Map.of();
        });
        when(dueService.settle(ticket.siteId())).thenReturn(CheckpointDueSettlement.PENDING);

        dispatcher.drainOnce();

        verify(dueService, never()).recordFailure(any(), any());
    }

    @Test
    @DisplayName("one failing request does not stop the next one")
    void oneFailureDoesNotStopTheDrain() {
        CheckpointDueTicket failing = ticket(0);
        CheckpointDueTicket healthy = ticket(0);
        serves(failing, healthy);
        when(checkpointService.buildCheckpoint(failing.siteId(), false))
                .thenThrow(new IllegalStateException("boom"));
        when(dueService.recordFailure(any(), any())).thenReturn(true);
        when(dueService.settle(healthy.siteId())).thenReturn(CheckpointDueSettlement.COVERED);

        dispatcher.drainOnce();

        verify(checkpointService).buildCheckpoint(healthy.siteId(), false);
    }

    @Test
    @DisplayName("a claim statement that throws costs that site, not the drain, and spends nothing")
    void claimStatementFailure() {
        CheckpointDueTicket first = ticket(0);
        CheckpointDueTicket second = ticket(0);
        serves(first, second);
        doAnswer(invocation -> {
            throw new IllegalStateException("connection refused");
        }).when(claim).runIfFree(eq(first.siteId()), any());
        when(dueService.settle(second.siteId())).thenReturn(CheckpointDueSettlement.COVERED);

        dispatcher.drainOnce();

        verify(dueService, never()).recordFailure(eq(first), any());
        verify(checkpointService).buildCheckpoint(second.siteId(), false);
    }

    @Test
    @DisplayName("no request is taken once shutdown began")
    void stopsOnShutdown() {
        shuttingDown = true;
        serves(ticket(0));

        dispatcher.drainOnce();

        verifyNoInteractions(checkpointService);
    }

    @ParameterizedTest(name = "{0} = 0 is refused by name")
    @ValueSource(strings = {"delta.checkpoint.due.retry-delay-seconds", "delta.checkpoint.due.max-attempts"})
    @DisplayName("configuration below 1 is refused naming the key and the value")
    void refusesConfigurationBelowOne(String key) {
        int delay = key.endsWith("retry-delay-seconds") ? 0 : RETRY_DELAY_SECONDS;
        int attempts = key.endsWith("max-attempts") ? 0 : MAX_ATTEMPTS;

        assertThatThrownBy(() -> new CheckpointDueDispatcher(dueService, checkpointService, claim,
                syncStateService, metrics, shutdownSignal, delay, attempts, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(key)
                .hasMessageContaining("but was 0");
    }

    @Test
    @DisplayName("disabled, a wake and a sweep read nothing")
    void disabledReadsNothing() throws Exception {
        CheckpointDueDispatcher off = new CheckpointDueDispatcher(dueService, checkpointService, claim,
                syncStateService, metrics, shutdownSignal, RETRY_DELAY_SECONDS, MAX_ATTEMPTS, false);
        try {
            off.sweep();
            off.onCheckpointDueRecorded(new com.bitbi.dfm.delta.domain.events.CheckpointDueRecordedEvent(
                    UUID.randomUUID(), 1L, 0L));
        } finally {
            off.shutdown();
        }

        verifyNoInteractions(dueService);
    }

    @Test
    @DisplayName("enabled, a sweep drains on the dispatcher thread")
    void enabledSweepDrains() {
        serves();
        try {
            dispatcher.sweep();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> verify(dueService).findServable(MAX_ATTEMPTS));
        } finally {
            dispatcher.shutdown();
        }
    }

    @Test
    @DisplayName("a listing that fails ends the drain quietly; the next sweep retries")
    void listingFailure() {
        when(dueService.findServable(MAX_ATTEMPTS)).thenThrow(new IllegalStateException("db down"));

        dispatcher.drainOnce();

        verifyNoInteractions(checkpointService);
        verify(checkpointService, never()).buildCheckpoint(any(), anyBoolean());
    }
}
