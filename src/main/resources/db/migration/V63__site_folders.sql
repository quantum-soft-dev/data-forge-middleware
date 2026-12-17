-- V63: period folders — every site has folders; a site that declared none is the folder `default`
-- (issue #410, package П1 of #407; CR documents/cr-period-folders.ru.md §2.3, §7.1 in
-- quantum-soft-dev/dbf-data-extractor).
--
-- A folder is a namespace inside a site: Site -> Folder -> Table. seq, the session, the epoch and
-- the checkpoint pointer stay per site. The data already on DFM is the data of `default`; nothing is
-- moved, rewritten or reloaded. This migration only creates the folders; what changes a folder's
-- state (a full session, a wipe, a schema) arrives with later packages, which re-derive these
-- columns from their authoritative source.

CREATE TABLE site_folders (
    site_id               UUID         NOT NULL REFERENCES sites(id) ON DELETE CASCADE,
    folder_key            VARCHAR(16)  NOT NULL,
    display_name          VARCHAR(255),
    ordinal               BIGINT       NOT NULL DEFAULT 0,
    role                  VARCHAR(16)  NOT NULL,
    status                VARCHAR(24)  NOT NULL,
    schema_version        INTEGER      NOT NULL DEFAULT 0,
    generation            BIGINT       NOT NULL DEFAULT 0,
    last_full_session_seq BIGINT       NOT NULL DEFAULT 0,
    load_state            VARCHAR(16)  NOT NULL,
    created_at            TIMESTAMP    NOT NULL DEFAULT CAST(current_timestamp AT TIME ZONE 'UTC' AS timestamp),
    retired_at            TIMESTAMP,
    CONSTRAINT pk_site_folders PRIMARY KEY (site_id, folder_key),
    CONSTRAINT chk_site_folders_key CHECK (folder_key ~ '^[a-z][a-z0-9_]{0,15}$'),
    CONSTRAINT chk_site_folders_role CHECK (role IN ('CURRENT', 'ARCHIVE')),
    CONSTRAINT chk_site_folders_status CHECK (status IN ('ACTIVE', 'SOURCE_UNAVAILABLE', 'RETIRED')),
    CONSTRAINT chk_site_folders_load_state CHECK (load_state IN ('PENDING', 'COMPLETE')),
    CONSTRAINT chk_site_folders_ordinal CHECK (ordinal BETWEEN 0 AND 4294967295),
    CONSTRAINT chk_site_folders_counters CHECK (schema_version >= 0 AND generation >= 0
                                                AND last_full_session_seq >= 0),
    CONSTRAINT chk_site_folders_retired_not_current CHECK (NOT (status = 'RETIRED' AND role = 'CURRENT')),
    CONSTRAINT chk_site_folders_retired_at CHECK ((status = 'RETIRED') = (retired_at IS NOT NULL))
);

-- Exactly one current folder per site among the non-retired ones. Rows are never deleted: that is
-- what keeps a retired folder's key from being reused.
CREATE UNIQUE INDEX uk_site_folders_one_current
    ON site_folders (site_id)
    WHERE role = 'CURRENT' AND status <> 'RETIRED';

COMMENT ON TABLE site_folders IS
    'Period folders of a site (issue #407). A site that declared none has one folder, default. '
    'Rows are never deleted, so a key is never reused.';
COMMENT ON COLUMN site_folders.folder_key IS
    'Technical key, [a-z][a-z0-9_]{0,15}, assigned once by the Loader''s Configurator; default is reserved.';
COMMENT ON COLUMN site_folders.display_name IS
    'Name the Loader declared (Unicode, NFC, 1-255). NULL = never declared (a migrated default, or one '
    'an old Loader created).';
COMMENT ON COLUMN site_folders.ordinal IS
    'Order of the period, uint32: greater is later, 0 = unknown. Ties are allowed.';
COMMENT ON COLUMN site_folders.load_state IS
    'PENDING = no full session of this folder in the current epoch; COMPLETE = one was committed. '
    '"loading" is derived from an open full-session batch, never stored.';
COMMENT ON COLUMN site_folders.generation IS
    'Incremented by every committed full replacement of this folder; monotonic for the life of '
    '(site, folder_key), across epochs and wipes.';
COMMENT ON COLUMN site_folders.last_full_session_seq IS
    'Last seq of this folder''s last committed full session in the current epoch; 0 = none or unknown.';

-- The folder the old Bit BI v2 shape serves, and the one the published checkpoint was built for
-- (CR §8.1). Mapped by the package that moves them; a wipe empties the second.
ALTER TABLE site_sync_state
    ADD COLUMN legacy_folder_key            VARCHAR(16) NOT NULL DEFAULT 'default',
    ADD COLUMN checkpoint_legacy_folder_key VARCHAR(16)          DEFAULT 'default';

COMMENT ON COLUMN site_sync_state.legacy_folder_key IS
    'Folder the old Bit BI v2 shape serves (issue #407, CR §8.1).';
COMMENT ON COLUMN site_sync_state.checkpoint_legacy_folder_key IS
    'Legacy folder the published checkpoint was built for; NULL after a wipe (CR §5.1, §8.1).';

-- Every site with historical state becomes the folder default (CR §2.3). Its load state comes from
-- the sync state alone — never from a FULL_SNAPSHOT batch: retention removes batches after 45 days,
-- and batches started before V47 carry no session_mode, so a working site would read as never
-- loaded. last_full_session_seq is informational: the last completed FULL_SNAPSHOT of the current
-- epoch if that batch still exists, else 0.
INSERT INTO site_folders (site_id, folder_key, display_name, ordinal, role, status, schema_version,
                          generation, last_full_session_seq, load_state)
SELECT s.id,
       'default',
       NULL,
       0,
       'CURRENT',
       'ACTIVE',
       COALESCE(ss.schema_version, sch.schema_version, 0),
       0,
       COALESCE((SELECT b.last_seq
                   FROM batches b
                  WHERE b.site_id = s.id
                    AND b.session_mode = 'FULL_SNAPSHOT'
                    AND b.status IN ('COMPLETED', 'COMPLETED_WITH_WARNINGS')
                    AND b.last_seq IS NOT NULL
                    AND b.baseline_epoch = ss.baseline_epoch
                  ORDER BY b.started_at DESC, b.id DESC
                  LIMIT 1), 0),
       CASE
           WHEN (ss.last_applied_seq > 0 OR ss.last_checkpoint_seq > 0)
                AND NOT ss.rebaseline_requested THEN 'COMPLETE'
           ELSE 'PENDING'
       END
  FROM sites s
  LEFT JOIN site_sync_state ss ON ss.site_id = s.id
  LEFT JOIN site_schemas sch ON sch.site_id = s.id
 WHERE ss.last_applied_seq > 0
    OR ss.last_checkpoint_seq > 0
    OR sch.site_id IS NOT NULL
    OR EXISTS (SELECT 1 FROM changelog_segments c WHERE c.site_id = s.id)
    OR EXISTS (SELECT 1 FROM batches b WHERE b.site_id = s.id)
    OR EXISTS (SELECT 1 FROM checkpoints c WHERE c.site_id = s.id);
