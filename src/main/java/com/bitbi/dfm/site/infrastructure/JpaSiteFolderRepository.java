package com.bitbi.dfm.site.infrastructure;

import com.bitbi.dfm.site.domain.SiteFolder;
import com.bitbi.dfm.site.domain.SiteFolderId;
import com.bitbi.dfm.site.domain.SiteFolderRepository;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JPA implementation of {@link SiteFolderRepository}.
 */
@Repository
public interface JpaSiteFolderRepository extends JpaRepository<SiteFolder, SiteFolderId>, SiteFolderRepository {

    @Override
    @Query("SELECT f FROM SiteFolder f WHERE f.id.siteId = :siteId ORDER BY f.id.folderKey")
    List<SiteFolder> findBySiteId(@Param("siteId") UUID siteId);

    @Override
    @Query("SELECT f FROM SiteFolder f WHERE f.id.siteId = :siteId AND f.id.folderKey = :folderKey")
    Optional<SiteFolder> findBySiteIdAndFolderKey(@Param("siteId") UUID siteId,
                                                  @Param("folderKey") String folderKey);

    /**
     * {@inheritDoc}
     *
     * <p>Two concurrent first requests both pass {@code NOT EXISTS} under their own snapshots and
     * both insert {@code default}; the second waits on the first's key and then does nothing. Any
     * unique violation is absorbed, the one-current index included.</p>
     */
    @Override
    @Transactional
    @Modifying
    @Query(value = """
            INSERT INTO site_folders (site_id, folder_key, role, status, load_state, schema_version)
            SELECT :siteId, 'default', 'CURRENT', 'ACTIVE', 'PENDING',
                   COALESCE((SELECT ss.schema_version FROM site_sync_state ss WHERE ss.site_id = :siteId), 0)
             WHERE NOT EXISTS (SELECT 1 FROM site_folders f WHERE f.site_id = :siteId)
            ON CONFLICT DO NOTHING
            """, nativeQuery = true)
    int insertDefaultIfNoFolders(@Param("siteId") UUID siteId);
}
