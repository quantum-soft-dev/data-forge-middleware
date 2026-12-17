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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V63 gives every site with historical state the folder {@code default} (issue #410, package П1 of
 * #407; CR §2.3, §7.1).
 *
 * <p>Run against a database of its own, the {@code CheckpointDueMigrationIntegrationTest} shape: the
 * backfill is a statement over every site, and on the shared test database it would write folders
 * for rows other classes own.</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("V63 site_folders and the migration to default (#410)")
class SiteFoldersMigrationIntegrationTest {

    private static final String LOCATION = "classpath:db/migration";
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 8, 0);

    private final String database = "v63_migration_" + UUID.randomUUID().toString().replace("-", "");
    private final UUID account = UUID.randomUUID();

    /** Applied data in epoch 2, a completed FULL_SNAPSHOT of epoch 2 and an older one of epoch 1. */
    private final UUID applied = UUID.randomUUID();
    /** Applied data, but retention has removed every batch: still complete. */
    private final UUID pruned = UUID.randomUUID();
    /** Applied data, waiting for a re-baseline. */
    private final UUID rebaseline = UUID.randomUUID();
    /** A published checkpoint and nothing applied in the counter. */
    private final UUID checkpointOnly = UUID.randomUUID();
    /** No sync state, a legacy (V1) batch only. */
    private final UUID legacyBatch = UUID.randomUUID();
    /** No sync state, a stored schema only. */
    private final UUID schemaOnly = UUID.randomUUID();
    /** A sync-state row of zeros and nothing else: no history. */
    private final UUID zeroState = UUID.randomUUID();
    /** A site row and nothing else. */
    private final UUID bare = UUID.randomUUID();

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

        migrateTo("62");
        jdbc.update("""
                INSERT INTO accounts (id, email, name, is_active, created_at, updated_at)
                VALUES (?, ?, 'V63 migration', true, ?, ?)
                """, account, "v63-" + account + "@example.com", T0, T0);

        site(applied);
        syncState(applied, 500L, 0L, 2L, 3, false);
        batch(applied, "FULL_SNAPSHOT", "COMPLETED", 1L, 900L, 5); // later, but another epoch
        batch(applied, "FULL_SNAPSHOT", "COMPLETED", 2L, 400L, 2);
        batch(applied, "DELTA", "COMPLETED", 2L, 500L, 3);
        batch(applied, "FULL_SNAPSHOT", "FAILED", 2L, null, 4);

        site(pruned);
        syncState(pruned, 300L, 250L, 0L, 1, false);

        site(rebaseline);
        syncState(rebaseline, 300L, 0L, 0L, 1, true);

        site(checkpointOnly);
        syncState(checkpointOnly, 0L, 120L, 0L, 0, false);

        site(legacyBatch);
        batch(legacyBatch, null, "COMPLETED", null, null, 1);

        site(schemaOnly);
        jdbc.update("""
                INSERT INTO site_schemas (id, site_id, schema_data, schema_version, created_at, updated_at)
                VALUES (?, ?, '{}'::jsonb, 2, ?, ?)
                """, UUID.randomUUID(), schemaOnly, T0, T0);

        site(zeroState);
        syncState(zeroState, 0L, 0L, 0L, 0, false);

        site(bare);

        migrateTo("63");
    }

    @AfterAll
    void dropDatabase() {
        if (admin != null) {
            admin.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    @Test
    @DisplayName("a site with applied data gets default: current, active, complete, the epoch's last full session")
    void anAppliedSiteGetsACompleteDefault() {
        Map<String, Object> folder = folder(applied);

        assertThat(folder.get("folder_key")).isEqualTo("default");
        assertThat(folder.get("role")).isEqualTo("CURRENT");
        assertThat(folder.get("status")).isEqualTo("ACTIVE");
        assertThat(folder.get("load_state")).isEqualTo("COMPLETE");
        assertThat(folder.get("schema_version")).isEqualTo(3);
        assertThat(folder.get("generation")).isEqualTo(0L);
        assertThat(folder.get("ordinal")).isEqualTo(0L);
        assertThat(folder.get("display_name")).as("never declared by a Loader").isNull();
        assertThat(folder.get("retired_at")).isNull();
        assertThat(folder.get("created_at")).isNotNull();
        assertThat(folder.get("last_full_session_seq"))
                .as("the completed FULL_SNAPSHOT of epoch 2, not epoch 1's 900 nor the failed one")
                .isEqualTo(400L);
    }

    @Test
    @DisplayName("a site whose FULL_SNAPSHOT batch retention removed is still complete, with no last full session")
    void aPrunedSiteIsStillComplete() {
        Map<String, Object> folder = folder(pruned);

        assertThat(folder.get("load_state")).isEqualTo("COMPLETE");
        assertThat(folder.get("last_full_session_seq")).isEqualTo(0L);
        assertThat(folder.get("schema_version")).isEqualTo(1);
    }

    @Test
    @DisplayName("a site waiting for a re-baseline is pending")
    void aSiteWaitingForARebaselineIsPending() {
        assertThat(folder(rebaseline).get("load_state")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("a published checkpoint alone counts as applied data")
    void aCheckpointAloneIsComplete() {
        assertThat(folder(checkpointOnly).get("load_state")).isEqualTo("COMPLETE");
    }

    @Test
    @DisplayName("a site with only a legacy batch or only a schema gets a pending default")
    void otherHistoryGetsAPendingDefault() {
        assertThat(folder(legacyBatch).get("load_state")).isEqualTo("PENDING");
        assertThat(folder(legacyBatch).get("schema_version")).isEqualTo(0);
        assertThat(folder(schemaOnly).get("load_state")).isEqualTo("PENDING");
        assertThat(folder(schemaOnly).get("schema_version")).as("from site_schemas when no sync state")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("a site with no history gets no folder")
    void aSiteWithNoHistoryGetsNone() {
        assertThat(folders(zeroState)).isEmpty();
        assertThat(folders(bare)).isEmpty();
    }

    @Test
    @DisplayName("site_sync_state carries the legacy folder columns, default by default")
    void theLegacyFolderColumnsDefaultToDefault() {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT legacy_folder_key, checkpoint_legacy_folder_key FROM site_sync_state WHERE site_id = ?",
                applied);
        assertThat(row.get("legacy_folder_key")).isEqualTo("default");
        assertThat(row.get("checkpoint_legacy_folder_key")).isEqualTo("default");

        jdbc.update("UPDATE site_sync_state SET checkpoint_legacy_folder_key = NULL WHERE site_id = ?", pruned);
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE site_sync_state SET legacy_folder_key = NULL WHERE site_id = ?", pruned))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("a second current folder among the non-retired ones is refused; an archive is not")
    void oneCurrentPerSite() {
        insertFolder(pruned, "f2025", "ARCHIVE", "ACTIVE", 0L, null);
        assertThatThrownBy(() -> insertFolder(pruned, "f2026", "CURRENT", "ACTIVE", 0L, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("a key outside [a-z][a-z0-9_]{0,15} is refused")
    void theKeyFormatIsChecked() {
        for (String key : List.of("2025", "F2025", "a-b", "abcdefghijklmnopq", "")) {
            assertThatThrownBy(() -> insertFolder(rebaseline, key, "ARCHIVE", "ACTIVE", 0L, null))
                    .as(key).isInstanceOf(DataIntegrityViolationException.class);
        }
        insertFolder(rebaseline, "a_23456789012345", "ARCHIVE", "ACTIVE", 0L, null);
    }

    @Test
    @DisplayName("retired is never current, and retired_at is set exactly when retired")
    void retiredIsConsistent() {
        assertThatThrownBy(() -> insertFolder(checkpointOnly, "old", "ARCHIVE", "RETIRED", 0L, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertFolder(checkpointOnly, "old", "ARCHIVE", "ACTIVE", 0L, T0))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE site_folders SET status = 'RETIRED', retired_at = ? WHERE site_id = ? AND folder_key = 'default'",
                T0, checkpointOnly))
                .isInstanceOf(DataIntegrityViolationException.class);
        insertFolder(checkpointOnly, "old", "ARCHIVE", "RETIRED", 0L, T0);
    }

    @Test
    @DisplayName("ordinal is a uint32")
    void ordinalIsAUint32() {
        insertFolder(schemaOnly, "max", "ARCHIVE", "ACTIVE", 4_294_967_295L, null);
        assertThatThrownBy(() -> insertFolder(schemaOnly, "over", "ARCHIVE", "ACTIVE", 4_294_967_296L, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertFolder(schemaOnly, "neg", "ARCHIVE", "ACTIVE", -1L, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("deleting a site deletes its folders")
    void folderRowsGoWithTheirSite() {
        UUID doomed = UUID.randomUUID();
        site(doomed);
        insertFolder(doomed, "default", "CURRENT", "ACTIVE", 0L, null);

        jdbc.update("DELETE FROM sites WHERE id = ?", doomed);

        assertThat(folders(doomed)).isEmpty();
    }

    /** The backfilled folder; the constraint tests add other folders to some of these sites. */
    private Map<String, Object> folder(UUID site) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM site_folders WHERE site_id = ? AND folder_key = 'default'", site);
        assertThat(rows).as("default of " + site).hasSize(1);
        return rows.get(0);
    }

    private List<Map<String, Object>> folders(UUID site) {
        return jdbc.queryForList("SELECT * FROM site_folders WHERE site_id = ? ORDER BY folder_key", site);
    }

    private void insertFolder(UUID site, String key, String role, String status, long ordinal,
                              LocalDateTime retiredAt) {
        jdbc.update("""
                INSERT INTO site_folders (site_id, folder_key, role, status, load_state, ordinal, retired_at)
                VALUES (?, ?, ?, ?, 'PENDING', ?, ?)
                """, site, key, role, status, ordinal, retiredAt);
    }

    private void site(UUID site) {
        jdbc.update("""
                INSERT INTO sites (id, account_id, domain, display_name, is_active, created_at, updated_at,
                                   site_name, client_api_version)
                VALUES (?, ?, ?, 'V63 migration', true, ?, ?, ?, 'V2')
                """, site, account, site + ".example.com", T0, T0, site + ".example.com");
    }

    private void syncState(UUID site, long lastApplied, long lastCheckpoint, long baselineEpoch,
                           int schemaVersion, boolean rebaselineRequested) {
        jdbc.update("""
                INSERT INTO site_sync_state (site_id, last_applied_seq, last_checkpoint_seq, baseline_epoch,
                                             schema_version, rebaseline_requested)
                VALUES (?, ?, ?, ?, ?, ?)
                """, site, lastApplied, lastCheckpoint, baselineEpoch, schemaVersion, rebaselineRequested);
    }

    private void batch(UUID site, String mode, String status, Long baselineEpoch, Long lastSeq, int hour) {
        LocalDateTime startedAt = T0.plusHours(hour);
        jdbc.update("""
                INSERT INTO batches (id, account_id, site_id, status, s3_path, uploaded_files_count,
                                     total_size, has_errors, started_at, created_at, completed_at,
                                     session_mode, baseline_epoch, first_seq, last_seq)
                VALUES (?, ?, ?, ?, 'v63/', 0, 0, false, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), account, site, status, startedAt, startedAt, startedAt.plusMinutes(5),
                mode, baselineEpoch, lastSeq == null ? null : 1L, lastSeq);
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
