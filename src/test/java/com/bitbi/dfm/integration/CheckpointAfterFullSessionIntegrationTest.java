package com.bitbi.dfm.integration;

import com.bitbi.dfm.delta.application.ChangelogSegmentService;
import com.bitbi.dfm.delta.application.CheckpointDueDispatcher;
import com.bitbi.dfm.delta.application.CheckpointDueService;
import com.bitbi.dfm.delta.application.CheckpointService;
import com.bitbi.dfm.delta.application.DeltaSessionCommitService;
import com.bitbi.dfm.delta.grpc.v2.ChangeRecord;
import com.bitbi.dfm.delta.grpc.v2.Op;
import com.bitbi.dfm.delta.grpc.v2.Value;
import com.bitbi.dfm.site.application.SiteSchemaService;
import com.bitbi.dfm.upload.presentation.dto.SchemaUploadRequestDto;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A checkpoint right after every full session, on the wired application (issue #408): the request
 * the commit writes, the dispatcher that serves it, and every other way it ends — PostgreSQL,
 * LocalStack and the real build.
 *
 * <p>The dispatcher is off under the test profile, so a snapshot committed by any other class does
 * not start background builds; this class turns it on for its own context. Each test starts by
 * clearing every request in the shared database, because a drain serves all of them and other
 * classes leave theirs behind.</p>
 */
@TestPropertySource(properties = "delta.checkpoint.due.enabled=true")
@DisplayName("Checkpoint after a full session (#408)")
class CheckpointAfterFullSessionIntegrationTest extends BaseIntegrationTest {

    private static final UUID SITE = UUID.fromString("0199baac-f852-753f-6fc3-7c994fc38654"); // store-01
    /** store-01's seeded IN_PROGRESS batch — commit() completes it. */
    private static final UUID IN_PROGRESS_BATCH = UUID.fromString("b1c2d3e4-f5a6-7890-bcde-f12345678903");
    /** Already COMPLETED: completing it again fails the commit transaction deterministically. */
    private static final UUID COMPLETED_BATCH = UUID.fromString("a1b2c3d4-e5f6-7890-abcd-ef1234567890");
    private static final UUID TAIL_BATCH = UUID.fromString("0199bab2-ca1c-3d0e-441d-adb776a62579");
    private static final String TABLE = "due_t";

    @Autowired
    private DeltaSessionCommitService commitService;

    @Autowired
    private ChangelogSegmentService changelogSegmentService;

    @Autowired
    private CheckpointDueService checkpointDueService;

    @Autowired
    private CheckpointDueDispatcher dispatcher;

    @Autowired
    private CheckpointService checkpointService;

    @Autowired
    private SiteSchemaService siteSchemaService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clearRequestsAndDeclareSchema() {
        jdbc.update("UPDATE site_sync_state SET checkpoint_due_seq = NULL, checkpoint_due_epoch = NULL, "
                + "checkpoint_due_at = NULL, checkpoint_due_attempts = 0, checkpoint_due_retry_at = NULL "
                + "WHERE checkpoint_due_seq IS NOT NULL");
        Map<String, SchemaUploadRequestDto.TableSchemaDto> tables = new LinkedHashMap<>();
        tables.put(TABLE, new SchemaUploadRequestDto.TableSchemaDto(
                List.of(new SchemaUploadRequestDto.ColumnDto("id", "bigint", false),
                        new SchemaUploadRequestDto.ColumnDto("name", "varchar(255)", true)),
                List.of("id"), null));
        siteSchemaService.upsertSchema(SITE, new SchemaUploadRequestDto(tables));
    }

    @Test
    @DisplayName("a full session's commit writes the request and the dispatcher publishes the checkpoint at its last seq")
    void theDispatcherServesTheRequest() {
        assertThat(dispatcher.isEnabled()).as("this class's context turns the dispatcher on").isTrue();
        double waitsBefore = dueWaits();

        commitService.commit(SITE, IN_PROGRESS_BATCH, "FULL_SNAPSHOT", 1L, 5L, inserts(1, 5), true);

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(pointer()).isEqualTo(5L);
            assertThat(request()).isNull();
        });
        assertThat(dueWaits()).as("the wait from request to checkpoint is timed").isEqualTo(waitsBefore + 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM checkpoints WHERE site_id = ? AND table_name = ? "
                + "AND seq = 5 AND s3_key_parquet IS NOT NULL", Long.class, SITE, TABLE))
                .as("the table's snapshot is published at the request's seq").isEqualTo(1L);
    }

    @Test
    @DisplayName("the request names the session's last seq and the epoch its reset opened")
    void theRequestNamesTheSessionsSeqAndEpoch() {
        // The claim is held so the dispatcher cannot serve the request before it is read.
        jdbc.update("INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING", SITE);
        jdbc.update("UPDATE site_sync_state SET checkpoint_claim_token = ?, "
                + "checkpoint_claim_expires_at = CAST(current_timestamp AT TIME ZONE 'UTC' AS timestamp) "
                + "+ INTERVAL '10 minutes' WHERE site_id = ?", UUID.randomUUID(), SITE);
        try {
            commitService.commit(SITE, IN_PROGRESS_BATCH, "FULL_SNAPSHOT", 1L, 3L, inserts(1, 3), true);

            Map<String, Object> row = jdbc.queryForMap("SELECT baseline_epoch, checkpoint_due_seq, checkpoint_due_epoch, "
                    + "checkpoint_due_at, checkpoint_due_attempts FROM site_sync_state WHERE site_id = ?", SITE);
            assertThat(row.get("checkpoint_due_seq")).isEqualTo(3L);
            assertThat(row.get("checkpoint_due_epoch")).isEqualTo(row.get("baseline_epoch"));
            assertThat(row.get("checkpoint_due_at")).isNotNull();
            assertThat(row.get("checkpoint_due_attempts")).isEqualTo(0);
        } finally {
            releaseClaim();
        }
        // The commit woke the dispatcher; let it finish here rather than inside the next test, whose
        // fixture recreates the site at the same epoch numbers and so would not refuse a stale build.
        dispatcher.drainNow();
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(request()).isNull());
    }

    @Test
    @DisplayName("a snapshot with a DELTA tail behind it is checkpointed at the snapshot's end (#374)")
    void aSnapshotWithATailLandsAtTheSnapshotsEnd() {
        changelogSegmentService.persist(SITE, COMPLETED_BATCH, "FULL_SNAPSHOT", 1L, inserts(1, 6));
        changelogSegmentService.persist(SITE, TAIL_BATCH, "DELTA", 7L, inserts(7, 9));

        transactionTemplate.executeWithoutResult(status -> checkpointDueService.afterFullSession(SITE, 6L, true));

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(pointer()).isEqualTo(6L);
            assertThat(request()).isNull();
        });
    }

    @Test
    @DisplayName("a rolled-back commit leaves no request")
    void aRolledBackCommitLeavesNone() {
        assertThatThrownBy(() -> commitService.commit(SITE, COMPLETED_BATCH, "FULL_SNAPSHOT", 1L, 2L,
                inserts(1, 2), true)).isInstanceOf(RuntimeException.class);

        assertThat(requestOrNull()).isNull();
    }

    @Test
    @DisplayName("a DELTA commit writes no request")
    void aDeltaCommitWritesNone() {
        commitService.commit(SITE, IN_PROGRESS_BATCH, "DELTA", 1L, 2L, inserts(1, 2));

        assertThat(request()).isNull();
        assertThat(pointer()).isZero();
    }

    @Test
    @DisplayName("an empty full session clears a request left from before and writes none")
    void anEmptyFullSessionClears() {
        jdbc.update("INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING", SITE);
        writeRequest(50L, 0);

        commitService.commit(SITE, IN_PROGRESS_BATCH, "FULL_SNAPSHOT", 1L, 0L, List.of(), true);

        assertThat(request()).isNull();
    }

    @Test
    @DisplayName("any build that reaches forSeq clears the request — the nightly one included")
    void anyBuildClearsIt() {
        changelogSegmentService.persist(SITE, COMPLETED_BATCH, "FULL_SNAPSHOT", 1L, inserts(1, 5));
        jdbc.update("INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING", SITE);
        writeRequest(5L, 0);

        checkpointService.buildCheckpoint(SITE);

        assertThat(pointer()).isEqualTo(5L);
        assertThat(request()).isNull();
    }

    @Test
    @DisplayName("a claim held by another replica leaves the request and spends nothing")
    void aBusyClaimLeavesIt() {
        changelogSegmentService.persist(SITE, COMPLETED_BATCH, "FULL_SNAPSHOT", 1L, inserts(1, 3));
        jdbc.update("INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING", SITE);
        writeRequest(3L, 0);
        jdbc.update("UPDATE site_sync_state SET checkpoint_claim_token = ?, "
                + "checkpoint_claim_expires_at = CAST(current_timestamp AT TIME ZONE 'UTC' AS timestamp) "
                + "+ INTERVAL '10 minutes' WHERE site_id = ?", UUID.randomUUID(), SITE);
        try {
            dispatcher.drainNow();

            assertThat(request()).isEqualTo(3L);
            assertThat(attempts()).isZero();
            assertThat(pointer()).isZero();
        } finally {
            releaseClaim();
        }
    }

    @Test
    @DisplayName("a build that cannot reach forSeq spends an attempt and pauses the request in the row")
    void aFailureBacksOffInTheRow() {
        changelogSegmentService.persist(SITE, COMPLETED_BATCH, "FULL_SNAPSHOT", 1L, inserts(1, 3));
        jdbc.update("INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING", SITE);
        writeRequest(999L, 0);

        dispatcher.drainNow();

        assertThat(pointer()).as("the build itself ran").isEqualTo(3L);
        assertThat(request()).as("seq 999 is not covered").isEqualTo(999L);
        assertThat(attempts()).isEqualTo(1);
        Long pauseSeconds = jdbc.queryForObject("SELECT CAST(EXTRACT(EPOCH FROM (checkpoint_due_retry_at - "
                + "CAST(current_timestamp AT TIME ZONE 'UTC' AS timestamp))) AS BIGINT) "
                + "FROM site_sync_state WHERE site_id = ?", Long.class, SITE);
        assertThat(pauseSeconds).as("the first pause is the base delay").isBetween(50L, 61L);

        dispatcher.drainNow();

        assertThat(attempts()).as("a paused request is not offered again").isEqualTo(1);
    }

    @Test
    @DisplayName("a request of a discarded epoch is dropped rather than served")
    void aStaleRequestIsDropped() {
        changelogSegmentService.persist(SITE, COMPLETED_BATCH, "FULL_SNAPSHOT", 1L, inserts(1, 3));
        jdbc.update("INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING", SITE);
        writeRequest(3L, -1);

        dispatcher.drainNow();

        assertThat(request()).isNull();
        assertThat(attempts()).isZero();
    }

    /** Write a request by SQL, so nothing wakes the dispatcher. {@code epochOffset} -1 = a past epoch. */
    private void writeRequest(long forSeq, int epochOffset) {
        jdbc.update("UPDATE site_sync_state SET checkpoint_due_seq = ?, checkpoint_due_epoch = baseline_epoch + ?, "
                + "checkpoint_due_at = CAST(current_timestamp AT TIME ZONE 'UTC' AS timestamp), "
                + "checkpoint_due_attempts = 0, checkpoint_due_retry_at = NULL WHERE site_id = ?",
                forSeq, epochOffset, SITE);
    }

    private void releaseClaim() {
        jdbc.update("UPDATE site_sync_state SET checkpoint_claim_token = NULL, checkpoint_claim_expires_at = NULL "
                + "WHERE site_id = ?", SITE);
    }

    private long pointer() {
        return jdbc.queryForObject("SELECT last_checkpoint_seq FROM site_sync_state WHERE site_id = ?", Long.class, SITE);
    }

    private Long request() {
        return jdbc.queryForObject("SELECT checkpoint_due_seq FROM site_sync_state WHERE site_id = ?", Long.class, SITE);
    }

    private Long requestOrNull() {
        List<Long> rows = jdbc.queryForList("SELECT checkpoint_due_seq FROM site_sync_state WHERE site_id = ?",
                Long.class, SITE);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int attempts() {
        return jdbc.queryForObject("SELECT checkpoint_due_attempts FROM site_sync_state WHERE site_id = ?",
                Integer.class, SITE);
    }

    private double dueWaits() {
        return meterRegistry.get("delta.checkpoint.due.wait").timer().count();
    }

    private static List<ChangeRecord> inserts(long fromSeq, long toSeq) {
        List<ChangeRecord> records = new ArrayList<>();
        for (long seq = fromSeq; seq <= toSeq; seq++) {
            Map<String, Value> key = Map.of("id", Value.newBuilder().setIntValue(seq).build());
            Map<String, Value> data = new LinkedHashMap<>(key);
            data.put("name", Value.newBuilder().setStringValue("row-" + seq).build());
            records.add(ChangeRecord.newBuilder().setTable(TABLE).setOp(Op.INSERT).setSeq(seq)
                    .putAllKey(key).putAllData(data).build());
        }
        return records;
    }
}
