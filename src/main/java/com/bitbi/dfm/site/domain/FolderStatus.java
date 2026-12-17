package com.bitbi.dfm.site.domain;

/**
 * Status of a period folder (CR §2.1). {@code ACTIVE} and {@code SOURCE_UNAVAILABLE} are moved by the Loader; {@code RETIRED} only by a DFM operator, and is final.
 *
 * <p>Stored by name in {@code site_folders} (issue #407).</p>
 */
public enum FolderStatus {
    ACTIVE, SOURCE_UNAVAILABLE, RETIRED
}
