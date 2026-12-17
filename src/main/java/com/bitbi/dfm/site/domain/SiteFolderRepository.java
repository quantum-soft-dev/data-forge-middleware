package com.bitbi.dfm.site.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository of {@link SiteFolder} (issue #407).
 */
public interface SiteFolderRepository {

    /**
     * @param siteId site identifier
     * @return the site's folders, retired ones included, in key order
     */
    List<SiteFolder> findBySiteId(UUID siteId);

    /**
     * @param siteId    site identifier
     * @param folderKey folder key
     * @return the folder, if the site has it
     */
    Optional<SiteFolder> findBySiteIdAndFolderKey(UUID siteId, String folderKey);

    /**
     * Create {@code default} — current, active, pending, at the site's sync-state schema version —
     * if and only if the site has no folder at all (CR §2.3, path 2). One statement: concurrent
     * callers create one row, and a site that already has folders is left alone.
     *
     * @param siteId site identifier
     * @return 1 if this call created the folder, 0 otherwise
     */
    int insertDefaultIfNoFolders(UUID siteId);
}
