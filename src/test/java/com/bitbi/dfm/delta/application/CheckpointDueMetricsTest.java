package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.domain.SiteSyncStateRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("CheckpointDueMetrics — delta.checkpoint.due (issue #408)")
class CheckpointDueMetricsTest {

    /**
     * Held for the whole test: the gauge keeps its target behind a weak reference, so a binder
     * nothing references can be collected before the last read and the gauge reads NaN (#316).
     */
    private CheckpointDueMetrics metrics;

    @Test
    @DisplayName("gauges the standing requests and reads the database at most once per TTL")
    void gaugesTheStandingRequests() {
        SiteSyncStateRepository repository = mock(SiteSyncStateRepository.class);
        when(repository.countCheckpointDue()).thenReturn(3L, 5L);
        AtomicLong clock = new AtomicLong();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        metrics = new CheckpointDueMetrics(repository, clock::get, Duration.ofSeconds(30));
        metrics.bindTo(registry);

        assertThat(registry.get("delta.checkpoint.due").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("delta.checkpoint.due").gauge().value()).isEqualTo(3.0);
        verify(repository, times(1)).countCheckpointDue();

        clock.addAndGet(Duration.ofSeconds(31).toNanos());
        assertThat(registry.get("delta.checkpoint.due").gauge().value()).isEqualTo(5.0);
    }
}
