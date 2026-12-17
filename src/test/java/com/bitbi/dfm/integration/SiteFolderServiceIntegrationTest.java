package com.bitbi.dfm.integration;

import com.bitbi.dfm.site.application.SiteFolderService;
import com.bitbi.dfm.site.domain.FolderLoadState;
import com.bitbi.dfm.site.domain.FolderRole;
import com.bitbi.dfm.site.domain.FolderStatus;
import com.bitbi.dfm.site.domain.SiteFolder;
import com.bitbi.dfm.site.domain.SiteFolderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The second path by which {@code default} appears (issue #410; CR §2.3 path 2): the first request
 * of an old Loader to a site with no folders creates it, atomically, exactly once.
 *
 * <p>The creation is one native statement, a contract neither the compiler nor CI checks, so it is
 * driven here against the real database, concurrency included.</p>
 */
@DisplayName("SiteFolderService.ensureDefaultFolder — the old Loader's first request (#410)")
class SiteFolderServiceIntegrationTest extends BaseIntegrationTest {

    /** The seeded admin account; the site below is removed with the fixture's %.example.com sweep. */
    private static final UUID ACCOUNT = UUID.fromString("a1b2c3d4-e5f6-7890-abcd-ef1234567890");

    @Autowired
    private SiteFolderService siteFolderService;

    @Autowired
    private SiteFolderRepository siteFolderRepository;

    @Autowired
    private JdbcTemplate jdbc;

    private UUID site;

    @BeforeEach
    void createSite() {
        site = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now(java.time.ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO sites (id, account_id, domain, display_name, is_active, created_at, updated_at,
                                   site_name, client_api_version)
                VALUES (?, ?, ?, 'folders', true, ?, ?, ?, 'V2')
                """, site, ACCOUNT, site + ".example.com", now, now, site + ".example.com");
    }

    @Test
    @DisplayName("a site with no folders gets default: current, active, pending, the sync state's schema version")
    void createsDefault() {
        jdbc.update("INSERT INTO site_sync_state (site_id, schema_version) VALUES (?, 4)", site);

        boolean created = siteFolderService.ensureDefaultFolder(site);

        assertThat(created).isTrue();
        List<SiteFolder> folders = siteFolderRepository.findBySiteId(site);
        assertThat(folders).hasSize(1);
        SiteFolder folder = folders.get(0);
        assertThat(folder.getFolderKey()).isEqualTo(SiteFolder.DEFAULT_KEY);
        assertThat(folder.getRole()).isEqualTo(FolderRole.CURRENT);
        assertThat(folder.getStatus()).isEqualTo(FolderStatus.ACTIVE);
        assertThat(folder.getLoadState()).isEqualTo(FolderLoadState.PENDING);
        assertThat(folder.getSchemaVersion()).isEqualTo(4);
        assertThat(folder.getGeneration()).isZero();
        assertThat(folder.getLastFullSessionSeq()).isZero();
        assertThat(folder.getOrdinal()).isZero();
        assertThat(folder.getDisplayName()).isNull();
        assertThat(folder.getRetiredAt()).isNull();
        assertThat(folder.getCreatedAt()).isNotNull();
    }

    @Test
    @DisplayName("a site with no sync state row gets default at schema version 0")
    void createsDefaultWithoutSyncState() {
        assertThat(siteFolderService.ensureDefaultFolder(site)).isTrue();

        assertThat(siteFolderRepository.findBySiteId(site))
                .singleElement()
                .extracting(SiteFolder::getSchemaVersion)
                .isEqualTo(0);
    }

    @Test
    @DisplayName("a second call changes nothing")
    void secondCallIsANoOp() {
        assertThat(siteFolderService.ensureDefaultFolder(site)).isTrue();
        jdbc.update("UPDATE site_folders SET load_state = 'COMPLETE' WHERE site_id = ?", site);

        assertThat(siteFolderService.ensureDefaultFolder(site)).isFalse();

        assertThat(siteFolderRepository.findBySiteId(site))
                .singleElement()
                .extracting(SiteFolder::getLoadState)
                .isEqualTo(FolderLoadState.COMPLETE);
    }

    @Test
    @DisplayName("a site that has any folder, even only a retired archive, is left alone")
    void aSiteWithFoldersIsLeftAlone() {
        // A retired archive and no current folder: the one-current index would not stop a default
        // here, so only "the site has no folder at all" can.
        jdbc.update("""
                INSERT INTO site_folders (site_id, folder_key, role, status, load_state, retired_at)
                VALUES (?, 'f2020', 'ARCHIVE', 'RETIRED', 'COMPLETE', ?)
                """, site, LocalDateTime.of(2026, 1, 1, 0, 0));

        assertThat(siteFolderService.ensureDefaultFolder(site)).isFalse();

        assertThat(siteFolderRepository.findBySiteId(site))
                .extracting(SiteFolder::getFolderKey)
                .containsExactly("f2020");
    }

    @Test
    @DisplayName("eight concurrent first requests create exactly one default")
    void concurrentFirstRequestsCreateOne() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return siteFolderService.ensureDefaultFolder(site);
                }));
            }
            int created = 0;
            for (Future<Boolean> result : results) {
                if (result.get(30, TimeUnit.SECONDS)) {
                    created++;
                }
            }
            assertThat(created).as("exactly one caller reports the creation").isEqualTo(1);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
        assertThat(siteFolderRepository.findBySiteId(site)).hasSize(1);
    }

    @Test
    @DisplayName("folders are read in key order, enums mapped from the stored spelling")
    void readsFolders() {
        jdbc.update("""
                INSERT INTO site_folders (site_id, folder_key, display_name, ordinal, role, status, load_state,
                                          schema_version, generation, last_full_session_seq, retired_at)
                VALUES (?, 'f2025', '2025', 2025, 'ARCHIVE', 'RETIRED', 'COMPLETE', 2, 3, 77, ?),
                       (?, 'default', NULL, 0, 'CURRENT', 'SOURCE_UNAVAILABLE', 'PENDING', 1, 0, 0, NULL)
                """, site, LocalDateTime.of(2026, 12, 1, 0, 0), site);

        List<SiteFolder> folders = siteFolderRepository.findBySiteId(site);

        assertThat(folders).extracting(SiteFolder::getFolderKey).containsExactly("default", "f2025");
        SiteFolder archive = folders.get(1);
        assertThat(archive.getDisplayName()).isEqualTo("2025");
        assertThat(archive.getOrdinal()).isEqualTo(2025L);
        assertThat(archive.getRole()).isEqualTo(FolderRole.ARCHIVE);
        assertThat(archive.getStatus()).isEqualTo(FolderStatus.RETIRED);
        assertThat(archive.getLoadState()).isEqualTo(FolderLoadState.COMPLETE);
        assertThat(archive.getGeneration()).isEqualTo(3L);
        assertThat(archive.getLastFullSessionSeq()).isEqualTo(77L);
        assertThat(archive.getRetiredAt()).isEqualTo(LocalDateTime.of(2026, 12, 1, 0, 0));
        assertThat(folders.get(0).getStatus()).isEqualTo(FolderStatus.SOURCE_UNAVAILABLE);
        assertThat(siteFolderRepository.findBySiteIdAndFolderKey(site, "f2025")).isPresent();
        assertThat(siteFolderRepository.findBySiteIdAndFolderKey(site, "nope")).isEmpty();
    }
}
