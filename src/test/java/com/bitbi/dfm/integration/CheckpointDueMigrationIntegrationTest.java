package com.bitbi.dfm.integration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V62 gives every site still waiting for its first checkpoint a request (issue #408, decision 1):
 * the last seq of the batch that holds the site's first committed segment, in its current epoch.
 *
 * <p>Run against a database of its own, the {@code BatchBaselineEpochMigrationIntegrationTest}
 * shape: the backfill is a statement over every site, and on the shared test database it would
 * write requests onto rows other classes own.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("V62 checkpoint request backfill (#408)")
class CheckpointDueMigrationIntegrationTest {

    private static final String LOCATION = "classpath:db/migration";
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 8, 0);

    private final String database = "v62_migration_" + UUID.randomUUID().toString().replace("-", "");
    private final UUID account = UUID.randomUUID();

    /** Pointer 0: a snapshot sealed in two segments, then a DELTA. */
    private final UUID waiting = UUID.randomUUID();
    private final UUID waitingSnapshot = UUID.randomUUID();
    private final UUID waitingDelta = UUID.randomUUID();
    /** Already has a checkpoint. */
    private final UUID checkpointed = UUID.randomUUID();
    /** Pointer 0 and nothing committed. */
    private final UUID empty = UUID.randomUUID();
    /** Pointer 0 and only provisional (unpublished) segments of a running re-baseline. */
    private final UUID provisionalOnly = UUID.randomUUID();

    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String url;
    private String user;
    private String password;

    @BeforeAll
    void migrateSeedAndMigrate() {
        connect();
        admin.execute("CREATE DATABASE " + database);
        jdbc = new JdbcTemplate(new DriverManagerDataSource(jdbcUrlOfOwnDatabase(), user, password));

        migrateTo("61");
        jdbc.update("""
                INSERT INTO accounts (id, email, name, is_active, created_at, updated_at)
                VALUES (?, ?, 'V62 migration', true, ?, ?)
                """, account, "v62-" + account + "@example.com", T0, T0);

        site(waiting, 3L, 0L);
        batch(waitingSnapshot, waiting, 1);
        batch(waitingDelta, waiting, 2);
        segment(waiting, waitingSnapshot, 1, 100, false);
        segment(waiting, waitingSnapshot, 101, 200, false);
        segment(waiting, waitingDelta, 201, 210, false);

        site(checkpointed, 1L, 200L);
        UUID checkpointedBatch = UUID.randomUUID();
        batch(checkpointedBatch, checkpointed, 1);
        segment(checkpointed, checkpointedBatch, 201, 300, false);

        site(empty, 0L, 0L);

        site(provisionalOnly, 2L, 0L);
        UUID provisionalBatch = UUID.randomUUID();
        batch(provisionalBatch, provisionalOnly, 1);
        segment(provisionalOnly, provisionalBatch, 1, 50, true);

        migrateTo("62");
    }

    @AfterAll
    void dropDatabase() {
        if (admin != null) {
            admin.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    @Test
    @DisplayName("a site waiting for its first checkpoint asks for the end of its first batch, in its epoch")
    void aWaitingSiteGetsARequest() {
        Map<String, Object> row = request(waiting);

        assertThat(row.get("checkpoint_due_seq")).as("the snapshot batch ends at 200, not the DELTA's 210")
                .isEqualTo(200L);
        assertThat(row.get("checkpoint_due_epoch")).isEqualTo(3L);
        assertThat(row.get("checkpoint_due_at")).isNotNull();
        assertThat(row.get("checkpoint_due_attempts")).isEqualTo(0);
        assertThat(row.get("checkpoint_due_retry_at")).isNull();
    }

    @Test
    @DisplayName("a site with a checkpoint, one with nothing committed and one with only provisional segments get none")
    void otherSitesGetNone() {
        assertThat(request(checkpointed).get("checkpoint_due_seq")).isNull();
        assertThat(request(empty).get("checkpoint_due_seq")).isNull();
        assertThat(request(provisionalOnly).get("checkpoint_due_seq")).isNull();
        assertThat(request(empty).get("checkpoint_due_attempts")).isEqualTo(0);
    }

    @Test
    @DisplayName("a half-written request is refused by the check constraint")
    void aHalfWrittenRequestIsRefused() {
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE site_sync_state SET checkpoint_due_seq = 5 WHERE site_id = ?", empty))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("the dispatcher's partial index exists")
    void theIndexExists() {
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM pg_indexes WHERE indexname = 'idx_site_sync_state_checkpoint_due'", Long.class))
                .isEqualTo(1L);
    }

    private Map<String, Object> request(UUID site) {
        return jdbc.queryForMap("SELECT checkpoint_due_seq, checkpoint_due_epoch, checkpoint_due_at, "
                + "checkpoint_due_attempts, checkpoint_due_retry_at FROM site_sync_state WHERE site_id = ?", site);
    }

    private void site(UUID site, long baselineEpoch, long lastCheckpointSeq) {
        jdbc.update("""
                INSERT INTO sites (id, account_id, domain, display_name, is_active, created_at, updated_at,
                                   site_name, client_api_version)
                VALUES (?, ?, ?, 'V62 migration', true, ?, ?, ?, 'V2')
                """, site, account, site + ".example.com", T0, T0, site + ".example.com");
        jdbc.update("INSERT INTO site_sync_state (site_id, baseline_epoch, last_checkpoint_seq) VALUES (?, ?, ?)",
                site, baselineEpoch, lastCheckpointSeq);
    }

    private void batch(UUID batch, UUID site, int hour) {
        LocalDateTime startedAt = T0.plusHours(hour);
        jdbc.update("""
                INSERT INTO batches (id, account_id, site_id, status, s3_path, uploaded_files_count,
                                     total_size, has_errors, started_at, created_at, completed_at)
                VALUES (?, ?, ?, 'COMPLETED', 'v62/', 0, 0, false, ?, ?, ?)
                """, batch, account, site, startedAt, startedAt, startedAt.plusMinutes(5));
    }

    private void segment(UUID site, UUID batch, long firstSeq, long lastSeq, boolean provisional) {
        jdbc.update("""
                INSERT INTO changelog_segments (site_id, batch_id, first_seq, last_seq, record_count,
                                                content_hash, s3_key, mode, provisional)
                VALUES (?, ?, ?, ?, ?, 'hash', ?, 'FULL_SNAPSHOT', ?)
                """, site, batch, firstSeq, lastSeq, lastSeq - firstSeq + 1,
                "delta/" + site + "/segments/" + firstSeq + ".pb.gz", provisional);
    }

    private void migrateTo(String version) {
        Flyway.configure()
                .dataSource(jdbcUrlOfOwnDatabase(), user, password)
                .locations(LOCATION)
                .target(version)
                .load()
                .migrate();
    }

    private String jdbcUrlOfOwnDatabase() {
        return url.replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
    }

    private void connect() {
        TestContainersManager containers = TestContainersManager.getInstance();
        if (containers.isUsingExternalServices()) {
            url = "jdbc:postgresql://localhost:5432/dataforge_test";
            user = "dataforge";
            password = "dataforge_test_password";
        } else {
            PostgreSQLContainer postgres = containers.getPostgresContainer();
            url = postgres.getJdbcUrl();
            user = postgres.getUsername();
            password = postgres.getPassword();
        }
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    }
}
