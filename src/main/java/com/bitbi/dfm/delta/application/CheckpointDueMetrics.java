package com.bitbi.dfm.delta.application;

import com.bitbi.dfm.delta.domain.SiteSyncStateRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * {@code delta.checkpoint.due}: how many sites have a full session's checkpoint request standing
 * (issue #408). Every replica reports the same server-wide count, so read it with {@code max}, not
 * {@code sum}. A value that stays above zero across nights is a request no build serves.
 *
 * <p>Read from the database at most every 30 seconds, the {@link CheckpointGivenUpMetrics} shape:
 * a scrape must not cost a query per replica per scrape interval.</p>
 *
 * @author Data Forge Team
 * @version 1.0.0
 */
@Component
public class CheckpointDueMetrics implements MeterBinder {

    private static final String METER_NAME = "delta.checkpoint.due";
    private static final String APP_TAG_KEY = "application";
    private static final String APP_TAG_VALUE = "data-forge-middleware";
    private static final Duration SNAPSHOT_TTL = Duration.ofSeconds(30);

    private final SiteSyncStateRepository repository;
    private final LongSupplier nanoTime;
    private final long snapshotTtlNanos;
    private volatile Snapshot snapshot = Snapshot.uninitialized();

    @Autowired
    public CheckpointDueMetrics(SiteSyncStateRepository repository) {
        this(repository, System::nanoTime, SNAPSHOT_TTL);
    }

    CheckpointDueMetrics(SiteSyncStateRepository repository, LongSupplier nanoTime, Duration snapshotTtl) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.snapshotTtlNanos = Objects.requireNonNull(snapshotTtl, "snapshotTtl").toNanos();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder(METER_NAME, this, CheckpointDueMetrics::due)
                .description("Sites with a full session's checkpoint request standing (issue #408)")
                .tag(APP_TAG_KEY, APP_TAG_VALUE)
                .register(Objects.requireNonNull(registry, "registry"));
    }

    private long due() {
        long now = nanoTime.getAsLong();
        Snapshot current = snapshot;
        if (!isFresh(current, now)) {
            current = refreshSnapshot(now);
        }
        return current.due();
    }

    private synchronized Snapshot refreshSnapshot(long now) {
        Snapshot current = snapshot;
        if (isFresh(current, now)) {
            return current;
        }
        Snapshot refreshed = new Snapshot(repository.countCheckpointDue(), nanoTime.getAsLong(), true);
        snapshot = refreshed;
        return refreshed;
    }

    private boolean isFresh(Snapshot candidate, long now) {
        return candidate.initialized() && now - candidate.refreshedAtNanos() < snapshotTtlNanos;
    }

    private record Snapshot(long due, long refreshedAtNanos, boolean initialized) {

        private static Snapshot uninitialized() {
            return new Snapshot(0, 0, false);
        }
    }
}
