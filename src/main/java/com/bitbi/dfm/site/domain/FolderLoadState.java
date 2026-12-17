package com.bitbi.dfm.site.domain;

/**
 * Stored load state of a period folder (CR §5.2). {@code loading} is derived from an open full-session batch and never stored.
 *
 * <p>Stored by name in {@code site_folders} (issue #407).</p>
 */
public enum FolderLoadState {
    PENDING, COMPLETE
}
