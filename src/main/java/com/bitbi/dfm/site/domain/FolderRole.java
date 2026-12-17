package com.bitbi.dfm.site.domain;

/**
 * Role of a period folder (CR §2.1): exactly one {@code CURRENT} folder per site among the non-retired ones.
 *
 * <p>Stored by name in {@code site_folders} (issue #407).</p>
 */
public enum FolderRole {
    CURRENT, ARCHIVE
}
