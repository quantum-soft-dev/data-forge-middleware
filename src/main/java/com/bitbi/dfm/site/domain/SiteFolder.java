package com.bitbi.dfm.site.domain;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A period folder of a site: Site → Folder → Table (issue #407, CR §2.1, §7.1).
 *
 * <p>Every site that has ever talked to DFM has at least one folder. A site that declared none is
 * the single folder {@link #DEFAULT_KEY}, and the data already on DFM is that folder's data. Rows
 * are never deleted, which is what keeps a retired folder's key from being reused.</p>
 *
 * <p>Package П1 only creates folders: the migration gives existing sites {@code default}, and an old
 * Loader's first request creates it for a new site. What moves a folder's state — a full session, a
 * wipe, a schema, a role change — arrives with later packages.</p>
 */
@Entity
@Table(name = "site_folders")
@Getter
@NoArgsConstructor
public class SiteFolder {

    /** The reserved key of the folder a site has when it declared none (CR §2.3). */
    public static final String DEFAULT_KEY = "default";

    @EmbeddedId
    private SiteFolderId id;

    /** Name the Loader declared; {@code null} = never declared (a migrated or old-Loader default). */
    @Column(name = "display_name", length = 255)
    private String displayName;

    /** Order of the period, uint32: greater is later, 0 = unknown. */
    @Column(name = "ordinal", nullable = false)
    private long ordinal;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private FolderRole role;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private FolderStatus status;

    @Column(name = "schema_version", nullable = false)
    private int schemaVersion;

    @Column(name = "generation", nullable = false)
    private long generation;

    @Column(name = "last_full_session_seq", nullable = false)
    private long lastFullSessionSeq;

    @Enumerated(EnumType.STRING)
    @Column(name = "load_state", nullable = false, length = 16)
    private FolderLoadState loadState;

    @Column(name = "created_at", nullable = false, updatable = false, insertable = false)
    private LocalDateTime createdAt;

    @Column(name = "retired_at")
    private LocalDateTime retiredAt;

    /** @return the site this folder belongs to */
    public UUID getSiteId() {
        return id.siteId();
    }

    /** @return the folder's technical key */
    public String getFolderKey() {
        return id.folderKey();
    }
}
