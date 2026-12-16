package com.bitbi.dfm.delta.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Micrometer meters for Delta Client v2 ingestion (022, T5.3). Exposed via {@code /actuator/metrics}.
 *
 * <ul>
 *   <li>{@code delta.sessions.started} / {@code delta.sessions.committed} — session lifecycle counters</li>
 *   <li>{@code delta.reconciliation.failures} — sessions rejected at SessionEnd (CR §10)</li>
 *   <li>{@code delta.sessions.overflow} — sessions rejected for exceeding the per-session buffer
 *       cap (the OOM guard), tagged {@code reason=records|bytes} by which cap tripped</li>
 *   <li>{@code delta.checkpoint.duration} — time to materialize a checkpoint;
 *       {@code phase=total} is the cycle, {@code download_frame|fold|parquet|upload} are
 *       the inner steps (042)</li>
 *   <li>{@code delta.checkpoint.builds.aborted} — checkpoint builds abandoned whole, tagged
 *       {@code reason=frame_too_large|lossy_refold|history_gone}; the pointer does not move, so
 *       retention freezes with it, and no cause repairs itself unaided. <b>Alert on the meter, not
 *       on one tag</b> — that promise is the reason every permanent abort is registered here</li>
 *   <li>{@code delta.checkpoint.builds.deferred} — builds that did not run because another build
 *       held the process's fold budget (issue #178). Untagged, and deliberately <b>not</b> a value
 *       on {@code builds.aborted}: this one repairs itself as soon as the neighbour finishes</li>
 *   <li>{@code delta.checkpoint.builds.partitioned} — builds whose delta did not fit
 *       {@code delta.checkpoint.max-fold-bytes} and were re-run in hash partitions (issue #293).
 *       Untagged, and not a value on {@code builds.aborted}: the build <b>succeeds</b>, at the cost
 *       of one extra read of the frame and of every segment per partition. A non-zero rate says the
 *       nightly delta has outgrown the budget — raise the key, or find out why a site's period is
 *       that large — and a build that reaches {@code delta.checkpoint.max-merge-partitions} without
 *       fitting still ends on {@code builds.aborted{reason=fold_too_large}}</li>
 *   <li>{@code delta.checkpoint.fold.wait} — how long a build waited for the process's fold budget
 *       (issue #178). The band below {@code delta.checkpoint.fold-wait-seconds}, and the only
 *       series that shows contention short of a deferral</li>
 *   <li>{@code delta.checkpoint.fold.bytes} — peak estimated heap of one build's folded rows,
 *       the band below {@code delta.checkpoint.max-fold-bytes} (issue #152). <b>What is folded
 *       changed with issue #293 and the meter's name deliberately did not</b>: an incremental build
 *       seeded from a frame now folds the period's delta and streams the site past it, so the
 *       sample is the delta rather than the site. It is still "the heap this build held as folded
 *       rows against the key that bounds it", which is what the series is read for and what an
 *       alert on it means; renaming it would have moved every dashboard reading it to say the same
 *       thing in a different unit. A build with no seed frame — a bootstrap that is not one whole
 *       {@code FULL_SNAPSHOT} session — still folds the site, and still reports it here</li>
 *   <li>{@code delta.checkpoint.tables.given-up} — gauge: checkpoint rows the nightly
 *       rematerialize has stopped retrying (issue #149, see {@code CheckpointGivenUpMetrics})</li>
 *   <li>{@code delta.parquet.scratch.bytes} — gauge: bytes of file-backed Parquet scratch reserved
 *       by live writers, the band below {@code delta.parquet.max-scratch-bytes} (issue #150,
 *       registered in {@code ParquetScratchBudget}). It follows the writers even when no budget is
 *       configured, which is how that key is sized before it is turned on</li>
 *   <li>{@code delta.parquet.scratch.refused} — writers stopped because the shared scratch
 *       directory was full, tagged {@code writer=checkpoint_frame|checkpoint_table|batch_artifact}.
 *       Transient by nature — it says the directory was busy, not that the artifact was too big —
 *       so it is its own counter rather than a value on any of the meters below, neither the
 *       permanent {@code builds.aborted} nor the per-table {@code tables.unmaterialized}. Since
 *       issue #193 a {@code batch_artifact} refusal can also mean the writer hit the checkpoint
 *       reserved share rather than the whole directory</li>
 *   <li>{@code delta.s3.read-denied} — objects whose presence S3 refused to answer, the HEAD and
 *       the one-key listing alike (issue #157, registered in {@code S3CheckpointStorage}). A rising
 *       count is an IAM or bucket-policy read outage; the work depending on those objects is skipped
 *       rather than concluded, so there is nothing to undo once the permission is back</li>
 *   <li>{@code delta.s3-orphan.candidates} / {@code delta.s3-orphan.reclaimed} /
 *       {@code delta.s3-orphan.delete-failed} — objects the orphan sweep found unreferenced, then
 *       deleted or could not delete, tagged {@code prefix=segments|checkpoints} (issue #158).
 *       Alert on {@code candidates}: it is the only one of the three that moves while
 *       {@code delta.s3-orphan.dry-run} is on, which is the shipped default</li>
 *   <li>{@code delta.retention.segments.held-back} — below-checkpoint segments retention would
 *       have pruned but held back because their queue work is still pending, tagged
 *       {@code reason=pending_plugin_sql|pending_egress} (issue #212). Registered at zero so an
 *       alert can predate the first occurrence. A census, not an arrival rate: the same held-back
 *       segment is counted again on every pass until one of its endings takes it</li>
 *   <li>{@code delta.retention.segments.deleted-pending} — segments batch retention (the
 *       deliberate outer horizon, per-site {@code retentionDays}) deleted while their queue work
 *       was still pending, same {@code reason} tag, registered at zero (issue #212)</li>
 *   <li>{@code delta.seq.lag} — committed seq beyond the last checkpoint at commit (changelog backlog)</li>
 *   <li>{@code delta.egress.segments} — segments materialized as delta Parquet (Task 8)</li>
 *   <li>{@code delta.egress.errors} — segment egress attempts that failed and were deferred with a
 *       backoff, the {@code sql.generation.errors} twin (issue #243), registered at zero</li>
 *   <li>{@code delta.egress.segments.poisoned} — the subset of those failures on a segment that has
 *       failed at least {@code delta.egress.poison-after-attempts} times: the standing signal that
 *       one segment needs an operator, since nothing discards it (issue #243)</li>
 *   <li>{@code delta.egress.duration} — per-segment egress; {@code phase=total} plus
 *       {@code download|write|upload}</li>
 *   <li>{@code delta.batch-parquet.artifacts} — completed-batch artifacts settled, tagged
 *       {@code outcome=ready|failed|abandoned}; {@code abandoned} is a permanently 404-ing
 *       user-facing download and is the one worth alerting on (036)</li>
 *   <li>{@code delta.batch-parquet.duration} — time to replay and upload one claimed batch group;
 *       {@code phase=total} is the cycle, {@code download|decode|decimal_scan|write|upload}
 *       are the inner steps (042)</li>
 *   <li>{@code delta.batch-parquet.reclaims} — claims taken over after their build lease expired;
 *       a rising count means builds are outrunning {@code lease-seconds}</li>
 *   <li>{@code delta.batch-parquet.enqueue.recovered} — completed batches the sweep gave work
 *       rows to because their {@code AFTER_COMMIT} enqueue was lost (issue #380); registered at
 *       zero, and any increase means a pod died between a session's commit and its enqueue, or the
 *       enqueue failed — the ERROR of {@code BatchParquetFinalizationListener} says which</li>
 * </ul>
 *
 * @author Data Forge Team
 * @version 1.0.0
 */
@Component
public class DeltaMetrics {

    private static final String APP_TAG_KEY = "application";
    private static final String APP_TAG_VALUE = "data-forge-middleware";
    private static final String PHASE_TAG = "phase";
    private static final String ORPHAN_PREFIX_TAG = "prefix";
    /** Tag value for {@code delta/{siteId}/segments/}. */
    public static final String ORPHAN_PREFIX_SEGMENTS = "segments";
    /** Tag value for {@code checkpoints/{siteId}/}. */
    public static final String ORPHAN_PREFIX_CHECKPOINTS = "checkpoints";
    /** Held back because {@code plugin_sql_at IS NULL} — the delta-SQL queue still owes the segment. */
    public static final String RETENTION_PENDING_PLUGIN_SQL = "pending_plugin_sql";
    /** Held back because {@code egress_at IS NULL} — the delta-Parquet egress queue still owes it. */
    public static final String RETENTION_PENDING_EGRESS = "pending_egress";
    /**
     * Held back because the batch still owes a completed-batch Parquet build (issue #244) — an
     * artifact row in {@link com.bitbi.dfm.delta.domain.BatchParquetArtifactStatus#UNFINISHED},
     * whose replay reads these raw segments. Bounded by construction, unlike the two queue markers:
     * the row leaves that set after {@code delta.batch-parquet.max-attempts} attempts.
     */
    public static final String RETENTION_PENDING_BATCH_PARQUET = "pending_batch_parquet";
    static final String PHASE_TOTAL = "total";
    static final Set<String> BATCH_PARQUET_PHASES =
            Set.of("download", "decode", "decimal_scan", "write", "upload", PHASE_TOTAL);
    static final Set<String> EGRESS_PHASES = Set.of("download", "write", "upload", PHASE_TOTAL);
    static final Set<String> CHECKPOINT_PHASES =
            Set.of("download_frame", "fold", "parquet", "upload", PHASE_TOTAL);

    private final Counter sessionsStarted;
    private final Counter sessionsCommitted;
    private final Counter reconciliationFailures;
    private final Counter sessionOverflowsRecords;
    private final Counter sessionOverflowsBytes;
    private final DistributionSummary seqLag;
    private final Counter egressSegments;
    private final Counter egressErrors;
    private final Counter egressPoisoned;
    private final Counter nonFiniteDecimals;
    private final Counter malformedDecimals;
    private final Counter overflowDecimals;
    private final Counter checkpointNoSchema;
    private final Counter checkpointParquetFailed;
    private final Counter checkpointFrameTooLarge;
    private final Counter checkpointLossyRefold;
    private final Counter checkpointHistoryGone;
    private final Counter checkpointFoldTooLarge;
    private final Counter checkpointBuildsDeferred;
    private final Counter checkpointBuildsPartitioned;
    private final Timer checkpointFoldWait;
    private final Timer checkpointDueWait;
    private final Counter checkpointDueGivenUp;
    private final DistributionSummary checkpointFoldBytes;
    private final Counter batchParquetReady;
    private final Counter batchParquetFailed;
    private final Counter batchParquetAbandoned;
    private final Counter batchParquetReclaims;
    private final Counter batchParquetEnqueueRecovered;
    private final Counter segmentOrphanCandidates;
    private final Counter checkpointOrphanCandidates;
    private final Counter segmentOrphansReclaimed;
    private final Counter checkpointOrphansReclaimed;
    private final Counter segmentOrphanDeletesFailed;
    private final Counter checkpointOrphanDeletesFailed;
    private final Counter retentionHeldBackPluginSql;
    private final Counter retentionHeldBackEgress;
    private final Counter retentionHeldBackBatchParquet;
    private final Counter retentionDeletedPendingPluginSql;
    private final Counter retentionDeletedPendingEgress;
    private final Map<String, Timer> batchParquetPhases;
    private final Map<String, Timer> egressPhases;
    private final Map<String, Timer> checkpointPhases;

    public DeltaMetrics(MeterRegistry registry) {
        this.sessionsStarted = Counter.builder("delta.sessions.started")
                .description("Delta ingestion sessions opened")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.sessionsCommitted = Counter.builder("delta.sessions.committed")
                .description("Delta ingestion sessions committed")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.reconciliationFailures = Counter.builder("delta.reconciliation.failures")
                .description("Delta sessions rejected for failing reconciliation at SessionEnd")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.sessionOverflowsRecords = Counter.builder("delta.sessions.overflow")
                .description("Delta sessions rejected for exceeding the per-session buffer cap")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("reason", "records").register(registry);
        this.sessionOverflowsBytes = Counter.builder("delta.sessions.overflow")
                .description("Delta sessions rejected for exceeding the per-session buffer cap")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("reason", "bytes").register(registry);
        this.seqLag = DistributionSummary.builder("delta.seq.lag")
                .description("Committed seq beyond the last checkpoint at session commit")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.egressSegments = Counter.builder("delta.egress.segments")
                .description("Changelog segments materialized as delta Parquet egress")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.egressErrors = Counter.builder("delta.egress.errors")
                .description("Segment egress attempts that failed — the twin of "
                        + "sql.generation.errors, one count per deferred attempt")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.egressPoisoned = Counter.builder("delta.egress.segments.poisoned")
                .description("Failed egress attempts on a segment that has now failed at least "
                        + "delta.egress.poison-after-attempts times")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.nonFiniteDecimals = unrepresentableDecimals(registry, "non_finite");
        this.malformedDecimals = unrepresentableDecimals(registry, "malformed");
        this.overflowDecimals = unrepresentableDecimals(registry, "overflow");
        this.checkpointNoSchema = checkpointUnmaterialized(registry, "no_schema");
        this.checkpointParquetFailed = checkpointUnmaterialized(registry, "parquet_failed");
        this.checkpointFrameTooLarge = checkpointBuildAborted(registry, "frame_too_large");
        this.checkpointLossyRefold = checkpointBuildAborted(registry, "lossy_refold");
        this.checkpointHistoryGone = checkpointBuildAborted(registry, "history_gone");
        this.checkpointFoldTooLarge = checkpointBuildAborted(registry, "fold_too_large");
        this.checkpointBuildsPartitioned = Counter.builder("delta.checkpoint.builds.partitioned")
                .description("Checkpoint builds whose delta did not fit the fold budget and were "
                        + "re-run in hash partitions")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.checkpointBuildsDeferred = Counter.builder("delta.checkpoint.builds.deferred")
                .description("Checkpoint builds that did not run because another build held the "
                        + "process's fold budget")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.checkpointFoldWait = Timer.builder("delta.checkpoint.fold.wait")
                .description("Time a checkpoint build spent waiting for the process's fold budget")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.checkpointDueWait = Timer.builder("delta.checkpoint.due.wait")
                .description("Time from a full session's checkpoint request to the checkpoint that "
                        + "served it (issue #408)")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.checkpointDueGivenUp = Counter.builder("delta.checkpoint.due.given-up")
                .description("Checkpoint requests the dispatcher stopped offering after "
                        + "delta.checkpoint.due.max-attempts failed builds; the nightly build still "
                        + "serves them (issue #408)")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.checkpointFoldBytes = DistributionSummary.builder("delta.checkpoint.fold.bytes")
                .description("Peak estimated heap held by one checkpoint build's folded state")
                .baseUnit("bytes")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.batchParquetReady = batchParquetOutcome(registry, "ready");
        this.batchParquetFailed = batchParquetOutcome(registry, "failed");
        this.batchParquetAbandoned = batchParquetOutcome(registry, "abandoned");
        this.batchParquetReclaims = Counter.builder("delta.batch-parquet.reclaims")
                .description("Completed-batch Parquet claims taken over after their lease expired")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.batchParquetEnqueueRecovered = Counter.builder("delta.batch-parquet.enqueue.recovered")
                .description("Completed batches whose lost AFTER_COMMIT Parquet enqueue the sweep "
                        + "recovered (issue #380)")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        this.segmentOrphanCandidates = orphanCandidates(registry, ORPHAN_PREFIX_SEGMENTS);
        this.checkpointOrphanCandidates = orphanCandidates(registry, ORPHAN_PREFIX_CHECKPOINTS);
        this.segmentOrphansReclaimed = orphansReclaimed(registry, ORPHAN_PREFIX_SEGMENTS);
        this.checkpointOrphansReclaimed = orphansReclaimed(registry, ORPHAN_PREFIX_CHECKPOINTS);
        this.segmentOrphanDeletesFailed = orphanDeletesFailed(registry, ORPHAN_PREFIX_SEGMENTS);
        this.checkpointOrphanDeletesFailed = orphanDeletesFailed(registry, ORPHAN_PREFIX_CHECKPOINTS);
        this.retentionHeldBackPluginSql = retentionHeldBack(registry, RETENTION_PENDING_PLUGIN_SQL);
        this.retentionHeldBackEgress = retentionHeldBack(registry, RETENTION_PENDING_EGRESS);
        this.retentionHeldBackBatchParquet = retentionHeldBack(registry, RETENTION_PENDING_BATCH_PARQUET);
        this.retentionDeletedPendingPluginSql = retentionDeletedPending(registry, RETENTION_PENDING_PLUGIN_SQL);
        this.retentionDeletedPendingEgress = retentionDeletedPending(registry, RETENTION_PENDING_EGRESS);
        this.batchParquetPhases = phaseTimers(registry, "delta.batch-parquet.duration",
                "Time spent in one completed-batch Parquet phase", BATCH_PARQUET_PHASES);
        this.egressPhases = phaseTimers(registry, "delta.egress.duration",
                "Time spent in one per-segment egress phase", EGRESS_PHASES);
        this.checkpointPhases = phaseTimers(registry, "delta.checkpoint.duration",
                "Time spent in one checkpoint materialization phase", CHECKPOINT_PHASES);
    }

    private static Map<String, Timer> phaseTimers(MeterRegistry registry, String name,
                                                  String description, Set<String> phases) {
        Map<String, Timer> timers = new LinkedHashMap<>();
        for (String phase : phases) {
            timers.put(phase, Timer.builder(name)
                    .description(description)
                    .tag(APP_TAG_KEY, APP_TAG_VALUE)
                    .tag(PHASE_TAG, phase)
                    .register(registry));
        }
        return Map.copyOf(timers);
    }

    private static Counter checkpointUnmaterialized(MeterRegistry registry, String reason) {
        return Counter.builder("delta.checkpoint.tables.unmaterialized")
                .description("Checkpoint tables that produced no downloadable artifact, by reason")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("reason", reason).register(registry);
    }

    private static Counter checkpointBuildAborted(MeterRegistry registry, String reason) {
        return Counter.builder("delta.checkpoint.builds.aborted")
                .description("Checkpoint builds abandoned whole, leaving the pointer where it was, by reason")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("reason", reason).register(registry);
    }

    private static Counter orphanCandidates(MeterRegistry registry, String prefix) {
        return Counter.builder("delta.s3-orphan.candidates")
                .description("S3 objects found unreferenced by the orphan sweep, by prefix, "
                        + "whether or not it was allowed to delete them")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag(ORPHAN_PREFIX_TAG, prefix).register(registry);
    }

    private static Counter orphansReclaimed(MeterRegistry registry, String prefix) {
        return Counter.builder("delta.s3-orphan.reclaimed")
                .description("S3 objects deleted because no row referenced them, by prefix")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag(ORPHAN_PREFIX_TAG, prefix).register(registry);
    }

    private static Counter orphanDeletesFailed(MeterRegistry registry, String prefix) {
        return Counter.builder("delta.s3-orphan.delete-failed")
                .description("Unreferenced S3 objects the bucket would not delete, by prefix")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag(ORPHAN_PREFIX_TAG, prefix).register(registry);
    }

    private static Counter retentionHeldBack(MeterRegistry registry, String reason) {
        return Counter.builder("delta.retention.segments.held-back")
                .description("Below-checkpoint segments retention would have pruned but held back "
                        + "because their queue work or completed-batch Parquet build is still "
                        + "pending, by reason")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("reason", reason).register(registry);
    }

    private static Counter retentionDeletedPending(MeterRegistry registry, String reason) {
        return Counter.builder("delta.retention.segments.deleted-pending")
                .description("Segments batch retention deleted while their queue work was still "
                        + "pending — the deliberate outer horizon of the queues' retry, by reason")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("reason", reason).register(registry);
    }

    private static Counter batchParquetOutcome(MeterRegistry registry, String outcome) {
        return Counter.builder("delta.batch-parquet.artifacts")
                .description("Completed-batch Parquet artifacts settled, by outcome")
                .tag(APP_TAG_KEY, APP_TAG_VALUE).tag("outcome", outcome).register(registry);
    }

    /**
     * One table came out of a checkpoint build with no downloadable artifact.
     *
     * <p>Since issue #113 Parquet is the only format the build writes, so a table without a
     * declared schema ({@code no_schema}) or one whose Parquet write threw ({@code parquet_failed})
     * has nothing to download until the next build. Both used to be masked by the CSV snapshot.</p>
     *
     * <p>A table stopped by the shared scratch <em>directory</em> (issue #150) is deliberately
     * <b>not</b> here. That refusal is systemic — the directory is full of other writers' files, so
     * every remaining table would meet it too — and it ends the build rather than recording a
     * verdict on one table, the same answer an unusable scratch directory has had since #112.
     * {@code delta.parquet.scratch.refused} is its meter.</p>
     *
     * @param reason {@code no_schema} or {@code parquet_failed}
     */
    public void checkpointTableUnmaterialized(String reason) {
        switch (reason) {
            case "no_schema" -> checkpointNoSchema.increment();
            case "parquet_failed" -> checkpointParquetFailed.increment();
            default -> throw new IllegalArgumentException("Unknown reason: " + reason);
        }
    }

    /**
     * A whole checkpoint build was abandoned (issue #153).
     *
     * <p>Unlike {@link #checkpointTableUnmaterialized(String)} this is not a hole in one table:
     * {@code last_checkpoint_seq} does not move, so {@code ChangelogRetentionService} prunes
     * nothing and the site's segment table grows until the cause is fixed. {@code delta.seq.lag}
     * is the companion series showing how far behind the site has fallen while it lasted.</p>
     *
     * <p>The tag values are the aborts that <b>do not repair themselves</b>, which is what makes a
     * non-zero rate a page rather than a blip: {@code frame_too_large} is deterministic for a given
     * fold, and {@code lossy_refold} is a seed frame that reads as absent over a pruned history.
     * Three other ways a build can end are deliberately absent — an unreadable scratch directory
     * and an S3 refusal on the frame are transient and cost only that tick (the first would also
     * hit every site at once, so it is an infrastructure alarm rather than a site's), and a build
     * discarded because the site's history was replaced under it (issues #136, #142) is a normal
     * outcome of an operator action, not a frozen pointer. A build deferred behind the process's
     * fold budget (issue #178) is absent for the first of those reasons and has
     * {@link #checkpointBuildDeferred()} of its own.</p>
     *
     * <p><b>The caveat that used to sit here is gone (issue #157), and with it the reason to read
     * this meter per site before believing it.</b> {@code S3CheckpointStorage} used to answer a
     * {@code 403} as absence — correct for a missing key under least-privilege IAM, and
     * indistinguishable from a blanket read denial on keys that exist, so one bucket-policy change
     * made every pruned-history site trip {@code lossy_refold} in the same tick. A denied HEAD is
     * now resolved by a one-key listing, and a denial that survives it answers {@code UNKNOWN}:
     * the build skips that site without touching anything and increments {@code delta.s3.read-denied}
     * instead of this meter. A non-zero rate here is therefore a fact about the site's own data
     * again — and a rising {@code delta.s3.read-denied} is the permissions incident, plainly
     * labelled.</p>
     *
     * <p>{@code history_gone} is the third and the narrowest: the seed frame is gone and the
     * site has <b>no</b> segments at all, so there is no history to refold, lossily or otherwise —
     * the frame was the whole of that site's checkpoint history. It is split from
     * {@code lossy_refold} because the operator's next move differs: a lossy refold is about data
     * that still exists and may be an IAM incident, while this one is only recoverable by a
     * re-baseline or a history wipe (issue #149). Such a site is visited by the tick only for its
     * unmaterialized rows, so unlike the other two this abort does stop by itself, once those rows
     * have spent {@code delta.checkpoint.max-materialize-attempts} —
     * {@code delta.checkpoint.tables.given-up} is where it is visible afterwards.</p>
     *
     * <p>{@code lossy_refold} has one bounded sub-case since issue #212, scoped exactly to the
     * state #212 created: a frame-gone site whose remaining segments all sit <b>at or below</b>
     * the pointer <b>and at least one of them is held back pending queue work</b> — the row
     * retention can never remove, so the state can stay open for ever. It drains exactly as
     * {@code history_gone} does: one increment per night while the retryable rows last, then
     * quiet, with the given-up gauge as the standing signal. Everything else keeps the original
     * never-quiets contract — segments above the pointer (live data), and a below-pointer set
     * that is all <em>processed</em>: that is the ordinary audit window of a quiet site, which
     * retention never emptied even before #212, and its alarm is a real, rebuild-recoverable
     * data-loss condition that must not self-silence (review round 2 of #212's PR).</p>
     *
     * <p>{@code fold_too_large} is the fourth, and it is about heap rather than disk or S3 (issue
     * #152): the site's folded state grew past {@code delta.checkpoint.max-fold-bytes}, the ceiling
     * that exists so a site too large to fold is refused instead of taking the whole pod down with
     * an {@code OOMKill}. It repairs itself no more than {@code frame_too_large} does — a site's
     * history does not shrink on its own — and the fix is the same shape: raise the key together
     * with the pod's heap, or re-baseline the site so its fold starts from what the source still
     * holds.</p>
     *
     * @param reason {@code frame_too_large}, {@code lossy_refold}, {@code history_gone} or
     *               {@code fold_too_large}
     */
    public void checkpointBuildAborted(String reason) {
        switch (reason) {
            case "frame_too_large" -> checkpointFrameTooLarge.increment();
            case "lossy_refold" -> checkpointLossyRefold.increment();
            case "history_gone" -> checkpointHistoryGone.increment();
            case "fold_too_large" -> checkpointFoldTooLarge.increment();
            default -> throw new IllegalArgumentException("Unknown reason: " + reason);
        }
    }

    /**
     * A checkpoint build did not run because another build held the process's fold budget
     * (issue #178).
     *
     * <p>Its own meter rather than a fifth {@code reason} on
     * {@link #checkpointBuildAborted(String)}, and the distinction is the one that meter's contract
     * rests on: every value there is a refusal that <b>never repairs itself</b>, which is what makes
     * a non-zero rate a page. This one repairs itself the moment the neighbouring build finishes —
     * it says nothing about the deferred site's own data, spends no materialize attempt and writes
     * nothing — so putting it there would make the page fire for a condition that clears on its
     * own, and an operator who learned to ignore it would ignore the four that matter with it.</p>
     *
     * <p>Untagged: there is one way to be deferred, and Prometheus cannot mix a tagged and an
     * untagged series under one name, so a later cause would take the tag then. What a sustained
     * rate means is that the nightly sweep and forced rebuilds are colliding for longer than
     * {@code delta.checkpoint.fold-wait-seconds} — raise that key, or find the build that is not
     * finishing.</p>
     */
    public void checkpointBuildDeferred() {
        checkpointBuildsDeferred.increment();
    }

    /**
     * A build whose delta outgrew {@code delta.checkpoint.max-fold-bytes} and was re-run in hash
     * partitions (issue #293).
     *
     * <p>Deliberately not a value on {@code delta.checkpoint.builds.aborted}: the build finishes,
     * the pointer moves and retention runs. What it costs is one extra read of the seed frame and
     * of every segment of the period <em>per partition</em>, so the series is a warning and not an
     * alarm — the nightly delta has outgrown the budget, which the same key raises. It counts once
     * per build, not once per partition, and only when the fallback was actually taken.</p>
     *
     * <p>A build that partitions to {@code delta.checkpoint.max-merge-partitions} and still does
     * not fit ends on {@code builds.aborted{reason=fold_too_large}} as it did before, so the
     * permanent-abort meter keeps its promise.</p>
     */
    public void checkpointBuildPartitioned() {
        checkpointBuildsPartitioned.increment();
    }

    /**
     * Record how long a build waited for the process's fold budget (issue #178).
     *
     * <p>The counter above only fires once the wait is <em>spent</em>. This is the band below it,
     * and without it that band is invisible: the budget is taken outside {@code phase=total}, so a
     * build that waited nine minutes and then ran looks, on {@code delta.checkpoint.duration},
     * exactly like one that waited none — and {@code builds.deferred} stays at zero, because it did
     * run. {@code max(delta_checkpoint_fold_wait_seconds_max)} against
     * {@code delta.checkpoint.fold-wait-seconds} is how that key is sized before the first
     * deferral, the same reason {@code delta.checkpoint.fold.bytes} exists beside
     * {@code max-fold-bytes}.</p>
     *
     * <p>Recorded once per attempt at the budget, deferrals included, so the count is builds that
     * reached the fold rather than builds that finished it. An uncontended build records a sample
     * near zero on purpose: a series that only appeared under contention could not be told from a
     * scrape that lost it.</p>
     *
     * @param nanos time spent waiting; negative is ignored
     */
    public void recordCheckpointFoldWait(long nanos) {
        if (nanos >= 0) {
            checkpointFoldWait.record(nanos, TimeUnit.NANOSECONDS);
        }
    }

    /**
     * Record how long a full session's checkpoint request waited for the checkpoint that served it
     * (issue #408) — from the commit that wrote it to the pointer write that cleared it, whichever
     * build that was (the dispatcher's, the nightly one, a forced rebuild).
     *
     * @param nanos time waited; negative is ignored
     */
    public void recordCheckpointDueWait(long nanos) {
        if (nanos >= 0) {
            checkpointDueWait.record(nanos, TimeUnit.NANOSECONDS);
        }
    }

    /**
     * Count a checkpoint request the dispatcher stopped offering after its last allowed failed
     * build (issue #408). The request stays on the row and the nightly build still serves it.
     */
    public void checkpointDueGivenUp() {
        checkpointDueGivenUp.increment();
    }

    /** One table's completed-batch artifact is published and downloadable. */
    public void batchParquetReady() {
        batchParquetReady.increment();
    }

    /** An attempt failed but the artifact stays retryable. */
    public void batchParquetFailed() {
        batchParquetFailed.increment();
    }

    /** An artifact used up its attempts: its download answers 404 until someone intervenes. */
    public void batchParquetAbandoned() {
        batchParquetAbandoned.increment();
    }

    /**
     * Objects the orphan sweep found unreferenced, whatever it was then allowed to do with them
     * (issue #158).
     *
     * <p>The series that works in both modes, and the reason it exists: with
     * {@code delta.s3-orphan.dry-run} on — the shipped default — {@link #s3OrphansReclaimed} stays
     * flat at zero for ever, so an alert written on a flat {@code reclaimed} would fire on a
     * healthy deployment that simply has not been switched to deleting yet. This one is how the
     * population is sized before that switch, and afterwards
     * {@code candidates - reclaimed - delete-failed} is zero by construction.</p>
     *
     * <p><b>A census, not an arrival rate</b>, whenever the sweep is not deleting: nothing removes
     * the backlog between passes, so the same objects are counted again every day and a rate alert
     * would read a static backlog as that many new orphans a day.</p>
     *
     * @param prefix {@link #ORPHAN_PREFIX_SEGMENTS} or {@link #ORPHAN_PREFIX_CHECKPOINTS}
     * @param count  how many unreferenced objects were found
     */
    public void s3OrphanCandidates(String prefix, long count) {
        orphanCounter(prefix, segmentOrphanCandidates, checkpointOrphanCandidates).increment(count);
    }

    /**
     * Objects reclaimed from one delta prefix because no row referenced them (issue #158).
     *
     * <p>Tagged by prefix rather than counted once, because the two populations mean different
     * things. Under {@code segments} a steady rate is ingestion commits failing after their upload;
     * under {@code checkpoints} it is the ordinary superseded generation of every advancing build,
     * so a <em>zero</em> rate there on a busy fleet is the surprising reading, not a high one.</p>
     *
     * <p><b>Per replica</b>, like every counter here: the sweep is not serialized across the
     * cluster, so two replicas whose passes overlap both count the same objects (the loser's
     * {@code DeleteObjects} succeeds on an already-deleted key). Read a rate against the number of
     * replicas rather than as an object count.</p>
     *
     * @param prefix {@link #ORPHAN_PREFIX_SEGMENTS} or {@link #ORPHAN_PREFIX_CHECKPOINTS}
     * @param count  how many objects were deleted
     */
    public void s3OrphansReclaimed(String prefix, long count) {
        orphanCounter(prefix, segmentOrphansReclaimed, checkpointOrphansReclaimed).increment(count);
    }

    /**
     * Unreferenced objects this pass could not delete (issue #158).
     *
     * <p>Nothing is lost — the next sweep sees the same keys and tries again — so this is a
     * bucket-health signal rather than a data one. It rises together with the WARN naming the
     * prefix; a sustained non-zero rate is a permissions or availability problem, since the keys
     * themselves are already proven unreferenced.</p>
     *
     * <p>Counted as {@code candidates - deleted} rather than as the number of error entries
     * {@code deleteObjects} returned (raised in review): that call records one entry per failed
     * 1000-key chunk, so entries would report a bucket-wide denial as a trickle. The subtraction
     * makes this and {@link #s3OrphansReclaimed} sum to the candidate set.</p>
     *
     * @param prefix {@link #ORPHAN_PREFIX_SEGMENTS} or {@link #ORPHAN_PREFIX_CHECKPOINTS}
     * @param count  how many objects were left behind
     */
    public void s3OrphanDeletesFailed(String prefix, long count) {
        orphanCounter(prefix, segmentOrphanDeletesFailed, checkpointOrphanDeletesFailed)
                .increment(count);
    }

    private static Counter orphanCounter(String prefix, Counter segments, Counter checkpoints) {
        return switch (prefix) {
            case ORPHAN_PREFIX_SEGMENTS -> segments;
            case ORPHAN_PREFIX_CHECKPOINTS -> checkpoints;
            default -> throw new IllegalArgumentException("Unknown prefix: " + prefix);
        };
    }

    /**
     * Below-checkpoint segments the retention pass would have pruned but held back because their
     * queue work is still pending (issue #212).
     *
     * <p>A segment whose {@code plugin_sql_at} or {@code egress_at} is {@code NULL} is the durable
     * entry of a work queue, so deleting it loses that batch's SQL or delta Parquet permanently —
     * retention skips it and this series is how the resulting backlog is seen before it is large.
     * Only segments the audit window would actually have pruned are counted: a pending segment
     * still inside the window is retained by the window, not by the predicate.</p>
     *
     * <p>Read each {@code reason} series independently — "is this consumer stalling retention": a
     * segment owing <em>both</em> counts on both, so the sum over reasons can exceed the number of
     * held-back segments (the per-consumer honesty of
     * {@code delta.parquet.unrepresentable-decimals}). And read it as a <b>census, not an arrival
     * rate</b>: the same held-back segment is counted again on every pass until one of its endings
     * takes it — its queue draining it, an operator deleting the segment or its batch, a
     * re-baseline or wipe replacing the site's history, or the batch-retention horizon
     * ({@link #retentionPendingSegmentsDeleted}) — so a rate alert would read a static backlog as
     * that many new stalls a day (the {@code delta.s3-orphan.candidates} caveat). Both series are
     * registered at zero, so an alert can predate the first occurrence.</p>
     *
     * <p><b>One blind spot</b>: retention runs only after a <em>successful</em> checkpoint build
     * ({@code CheckpointScheduler}), so a site whose build aborts nightly shows zero here while its
     * backlog accumulates — {@code delta.checkpoint.builds.aborted} covers that state. And a plugin
     * reinit re-pends a site's audit window by design ({@code clearPluginSqlBySiteId}), so a
     * one-pass spike after a reinit is benign.</p>
     *
     * @param reason {@link #RETENTION_PENDING_PLUGIN_SQL}, {@link #RETENTION_PENDING_EGRESS} or
     *               {@link #RETENTION_PENDING_BATCH_PARQUET}
     * @param count  how many segments were held back for that reason
     */
    public void retentionSegmentsHeldBack(String reason, long count) {
        if (RETENTION_PENDING_BATCH_PARQUET.equals(reason)) {
            retentionHeldBackBatchParquet.increment(count);
            return;
        }
        retentionReasonCounter(reason, retentionHeldBackPluginSql, retentionHeldBackEgress)
                .increment(count);
    }

    /**
     * Pending queue work destroyed by batch retention — the deliberate outer horizon of the
     * queues' retry (issue #212, owner decision).
     *
     * <p>{@code BatchRetentionService} deletes a retired batch's segments (rows and objects) after
     * the site's {@code retentionDays} (default 45) with no marker check — that is the one
     * scheduled deleter allowed to take pending work, and this series is what keeps it from being
     * silent: each count here is a segment whose SQL or delta Parquet is now permanently
     * unproducible. Registered at zero; a non-zero rate means work sat in a queue for the whole
     * retention window, which is an incident to explain, not routine. The explicit admin batch
     * delete is deliberately <b>not</b> counted here — it is an operator action, and
     * {@code BatchDeletionService} WARNs with the pending count instead. That "informed override"
     * is informed only as far as the server log today: the delete's HTTP response carries no
     * pending count, because a REST-contract change was deliberately avoided in #212 — a UI
     * confirmation surface is its own decision if ever wanted.</p>
     *
     * @param reason {@link #RETENTION_PENDING_PLUGIN_SQL} or {@link #RETENTION_PENDING_EGRESS}
     * @param count  how many pending segments the batch deletion destroyed for that reason
     */
    public void retentionPendingSegmentsDeleted(String reason, long count) {
        retentionReasonCounter(reason, retentionDeletedPendingPluginSql, retentionDeletedPendingEgress)
                .increment(count);
    }

    private static Counter retentionReasonCounter(String reason, Counter pluginSql, Counter egress) {
        return switch (reason) {
            case RETENTION_PENDING_PLUGIN_SQL -> pluginSql;
            case RETENTION_PENDING_EGRESS -> egress;
            default -> throw new IllegalArgumentException("Unknown reason: " + reason);
        };
    }

    /** A claim was taken over because its build lease had expired. */
    public void batchParquetReclaimed() {
        batchParquetReclaims.increment();
    }

    /** The sweep gave work rows to a completed batch whose own enqueue was lost (issue #380). */
    public void batchParquetEnqueueRecovered() {
        batchParquetEnqueueRecovered.increment();
    }

    /** Time one batch-level claim group (shared replay + uploads), whatever its outcomes. */
    public <T> T timeBatchParquetBuild(Supplier<T> build) {
        return timeBatchParquetPhase(PHASE_TOTAL, build);
    }

    /** Record one completed-batch Parquet inner phase. Negative nanos are ignored. */
    public void recordBatchParquetPhase(String phase, long nanos) {
        recordPhase(batchParquetPhases, BATCH_PARQUET_PHASES, phase, nanos);
    }

    /** Time one completed-batch Parquet inner phase and return the supplier's value. */
    public <T> T timeBatchParquetPhase(String phase, Supplier<T> work) {
        requirePhase(BATCH_PARQUET_PHASES, phase);
        return batchParquetPhases.get(phase).record(work);
    }

    /** Time one completed-batch Parquet inner phase with no return value. */
    public void timeBatchParquetPhase(String phase, Runnable work) {
        requirePhase(BATCH_PARQUET_PHASES, phase);
        batchParquetPhases.get(phase).record(work);
    }

    /** Time one per-segment egress cycle (download + write + upload). */
    public <T> T timeEgress(Supplier<T> work) {
        return timeEgressPhase(PHASE_TOTAL, work);
    }

    /** Time one per-segment egress cycle with no return value. */
    public void timeEgress(Runnable work) {
        timeEgressPhase(PHASE_TOTAL, work);
    }

    /** Record one per-segment egress inner phase. Negative nanos are ignored. */
    public void recordEgressPhase(String phase, long nanos) {
        recordPhase(egressPhases, EGRESS_PHASES, phase, nanos);
    }

    /** Time one per-segment egress inner phase and return the supplier's value. */
    public <T> T timeEgressPhase(String phase, Supplier<T> work) {
        requirePhase(EGRESS_PHASES, phase);
        return egressPhases.get(phase).record(work);
    }

    /** Time one per-segment egress inner phase with no return value. */
    public void timeEgressPhase(String phase, Runnable work) {
        requirePhase(EGRESS_PHASES, phase);
        egressPhases.get(phase).record(work);
    }

    /** Record one checkpoint inner phase. Negative nanos are ignored. */
    public void recordCheckpointPhase(String phase, long nanos) {
        recordPhase(checkpointPhases, CHECKPOINT_PHASES, phase, nanos);
    }

    /** Time one checkpoint inner phase and return the supplier's value. */
    public <T> T timeCheckpointPhase(String phase, Supplier<T> work) {
        requirePhase(CHECKPOINT_PHASES, phase);
        return checkpointPhases.get(phase).record(work);
    }

    /** Time one checkpoint inner phase with no return value. */
    public void timeCheckpointPhase(String phase, Runnable work) {
        requirePhase(CHECKPOINT_PHASES, phase);
        checkpointPhases.get(phase).record(work);
    }

    private static void recordPhase(Map<String, Timer> timers, Set<String> allowed,
                                    String phase, long nanos) {
        requirePhase(allowed, phase);
        if (nanos < 0) {
            return;
        }
        timers.get(phase).record(nanos, TimeUnit.NANOSECONDS);
    }

    private static void requirePhase(Set<String> allowed, String phase) {
        if (!allowed.contains(phase)) {
            throw new IllegalArgumentException("Unknown duration phase: " + phase);
        }
    }

    /** A new ingestion session opened a batch. */
    public void sessionStarted() {
        sessionsStarted.increment();
    }

    /** A session (or a resumed session) committed its segment. */
    public void sessionCommitted() {
        sessionsCommitted.increment();
    }

    /** A session was rejected at SessionEnd for failing reconciliation. */
    public void reconciliationFailed() {
        reconciliationFailures.increment();
    }

    /** A session was rejected for exceeding the per-session record cap. */
    public void sessionOverflowedRecords() {
        sessionOverflowsRecords.increment();
    }

    /** A session was rejected for exceeding the per-session byte budget. */
    public void sessionOverflowedBytes() {
        sessionOverflowsBytes.increment();
    }

    /** Record how far the committed watermark is ahead of the last checkpoint. Negative is ignored. */
    public void recordSeqLag(long lag) {
        if (lag >= 0) {
            seqLag.record(lag);
        }
    }

    /** Time a checkpoint build, returning the supplier's value. */
    public <T> T timeCheckpoint(Supplier<T> build) {
        return timeCheckpointPhase(PHASE_TOTAL, build);
    }

    /**
     * Record the peak estimated heap one checkpoint build's fold reached (issue #152).
     *
     * <p>The band <em>below</em> {@code delta.checkpoint.max-fold-bytes} is the only warning that
     * precedes a permanent abort, and a log line cannot be alerted on — the same reason
     * {@code delta.checkpoint.builds.aborted} exists at all (#153). Compare the maximum of this
     * series against the configured budget to see how much room the largest site still has; the
     * build also logs the number, and warns at 75%.</p>
     *
     * <p>It is the <b>peak</b>, not the size the fold ended at: the ceiling is enforced on the
     * running total, and a fold that rises and falls back is exactly the one whose end size says
     * nothing. Recorded once per build that folded anything — an idle visit that returns before the
     * fold records nothing, so the series counts folds rather than ticks. Estimated in the same
     * coarse per-row terms as the budget it is compared against
     * ({@code ChangelogFold.estimatedRetainedBytes}), so the two are wrong together or not at all;
     * it is not a JVM measurement and must not be read beside {@code jvm_memory_used_bytes} as if
     * it were one.</p>
     *
     * @param bytes estimated retained bytes at the fold's peak; negative is ignored
     */
    public void recordCheckpointFoldBytes(long bytes) {
        if (bytes >= 0) {
            checkpointFoldBytes.record(bytes);
        }
    }

    /** A changelog segment's delta Parquet egress was materialized. */
    public void segmentEgressed() {
        egressSegments.increment();
    }

    /**
     * One segment's egress attempt failed and the segment was deferred (issue #243).
     *
     * <p>The {@code sql.generation.errors} twin the delta-SQL queue has had since 026, and the
     * queue-level series the egress side had none of: a failure here leaves the segment as the
     * durable queue entry, so the work is not lost — but nothing said it had happened. Every
     * failure is one count, so this is an arrival rate; a segment failing for ever contributes one
     * count per cooldown, which past the doubling cap is one an hour.</p>
     *
     * <p>Registered at zero, so an alert can predate the first failure.</p>
     */
    public void egressFailed() {
        egressErrors.increment();
    }

    /**
     * A failed egress attempt on a segment that has now failed at least
     * {@code delta.egress.poison-after-attempts} times (issue #243).
     *
     * <p>The standing "an operator has to act" signal, and deliberately a <b>subset</b> of
     * {@link #egressFailed()} rather than a tag value on it: a passing S3 outage moves the errors
     * series and clears, while a segment reaching the threshold is a declared schema that does not
     * fit its data, an unreadable object or a ceiling set too low — and it is <em>not</em>
     * discarded, so nothing else will ever raise its hand. Read it as a census rather than an
     * arrival rate: the same segment counts again on each retry until the cause is fixed, the
     * batch is deleted, or batch retention takes it ({@link #retentionPendingSegmentsDeleted}).</p>
     */
    public void egressSegmentPoisoned() {
        egressPoisoned.increment();
    }

    private static Counter unrepresentableDecimals(MeterRegistry registry, String reason) {
        Counter counter = Counter.builder("delta.parquet.unrepresentable-decimals")
                .description("Decimal cells written as NULL because the value has no Parquet DECIMAL "
                        + "representation: non_finite = NaN or +/-Infinity, legal in PostgreSQL and "
                        + "nothing to repair here; the signed NaN spelling PostgreSQL rejects also "
                        + "lands here and is deliberately not separated (issue #238); malformed = a "
                        + "token BigDecimal cannot parse at all, a client defect (issue #215); "
                        + "overflow = a value needing more than 38 digits at the column's scale, "
                        + "past the widest decimal column a file carries (issue #382)")
                .tag("reason", reason)
                .tag(APP_TAG_KEY, APP_TAG_VALUE).register(registry);
        counter.increment(0.0);
        return counter;
    }

    /**
     * Decimal cells written as NULL because the value has no Parquet DECIMAL representation
     * (issue #215).
     *
     * <p>Every series is registered at zero, so an alert can predate the first occurrence, and the
     * {@code reason} tag separates conditions with different remedies: {@code non_finite} is
     * PostgreSQL {@code numeric} holding {@code NaN} or {@code +/-Infinity}, which is legal at the
     * source and simply has no DECIMAL encoding — nothing to repair here — while {@code malformed}
     * is a client sending a token {@code BigDecimal} cannot parse, which somebody has to fix, and
     * {@code overflow} (issue #382) is a finite value needing more than
     * {@link ParquetSchemaMapper#MAX_DECIMAL_PRECISION} digits at the column's scale — on a DBF site
     * typically a number its writer stored in exponent form because the field could not hold it,
     * so the remedy is the source data or the declared schema.</p>
     *
     * <p>One spelling is on this series without being separable on it, deliberately: PostgreSQL
     * rejects {@code '-NaN'::numeric}, so a signed NaN can only come from a client that formats
     * non-faithfully — but the loss it causes is the ordinary one, a cell this pipeline cannot
     * store, so it is counted as {@code non_finite} and nothing distinguishes it (issue #238).
     * Neither series moves differently for it and no log line prints the token: a signal of its own
     * would page an operator about a formatting quirk that costs nothing beyond the degradation
     * already reported here.</p>
     *
     * <p>Read it as <b>cells</b>, not rows or files: one row with two such columns counts twice,
     * and the same source cell is counted again by each <em>Parquet</em> consumer that renders it
     * (per-segment egress, the completed-batch artifact, the nightly checkpoint), because each
     * writes a separate artifact in which that cell is separately NULL. The Bit BI SQL path is
     * <b>not</b> a feeder — it logs per cell at DEBUG instead — so this series undercounts the total
     * number of places one source cell was degraded. The WARN beside it names the table and the
     * count, not the column; the column is visible in the artifact as a NULL.</p>
     *
     * @param tally the cells one render degraded, by reason; zero counts are ignored
     */
    void unrepresentableDecimalsDegraded(DecimalDegradeTally tally) {
        increment(nonFiniteDecimals, tally.nonFiniteCount());
        increment(malformedDecimals, tally.malformedCount());
        increment(overflowDecimals, tally.overflowCount());
    }

    private static void increment(Counter counter, long cells) {
        if (cells > 0) {
            counter.increment(cells);
        }
    }
}
