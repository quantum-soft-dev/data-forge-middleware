package com.bitbi.dfm.site.application;

import com.bitbi.dfm.site.domain.SiteFolderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Period folders of a site (issue #407).
 *
 * <p>Package П1: the folder {@code default} appears by exactly three paths (CR §2.3) — the
 * migration, an old Loader's first request (this service), and a new Loader's first
 * {@code SyncFolders} (a later package).</p>
 */
@Service
public class SiteFolderService {

    private static final Logger logger = LoggerFactory.getLogger(SiteFolderService.class);

    private final SiteFolderRepository siteFolderRepository;

    public SiteFolderService(SiteFolderRepository siteFolderRepository) {
        this.siteFolderRepository = siteFolderRepository;
    }

    /**
     * The first request of a Loader that knows no folders, to a site that has none, creates
     * {@code default}: current, active, pending (CR §2.3, path 2). A site that already has a folder
     * is left alone; concurrent callers create one row.
     *
     * @param siteId site identifier
     * @return whether this call created the folder
     */
    @Transactional
    public boolean ensureDefaultFolder(UUID siteId) {
        boolean created = siteFolderRepository.insertDefaultIfNoFolders(siteId) == 1;
        if (created) {
            logger.info("Created the folder default for site {}: its first request from a Loader without "
                    + "folders", siteId);
        }
        return created;
    }
}
