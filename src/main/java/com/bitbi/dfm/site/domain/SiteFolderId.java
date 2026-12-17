package com.bitbi.dfm.site.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serializable;
import java.util.UUID;

/**
 * Primary key of {@link SiteFolder}: the site and the folder's key.
 *
 * @param siteId    site the folder belongs to
 * @param folderKey the folder's technical key
 */
@Embeddable
public record SiteFolderId(
        @Column(name = "site_id", nullable = false, updatable = false) UUID siteId,
        @Column(name = "folder_key", nullable = false, updatable = false, length = 16) String folderKey
) implements Serializable {
}
