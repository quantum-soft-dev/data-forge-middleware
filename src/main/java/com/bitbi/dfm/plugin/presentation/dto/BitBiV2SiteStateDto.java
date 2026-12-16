package com.bitbi.dfm.plugin.presentation.dto;

import com.bitbi.dfm.delta.application.CheckpointDueService.PendingCheckpoint;
import com.bitbi.dfm.plugin.application.BitBiV2QueryService;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * {@code GET /api/v1/plugins/bit-bi/v2/sites/{siteId}/state} (issue #386): where the site's history
 * stands, the position a v2 consumer compares its watermark {@code (epoch, seq)} against.
 *
 * @param siteId            the site
 * @param epoch             the site's baseline epoch; it moves on a history wipe and on a
 *                          re-baseline, and a changed value means the consumer's mirror belongs to a
 *                          discarded history and must be reloaded
 * @param checkpointSeq     the seq the current checkpoint snapshots are built at; 0 = no checkpoint yet
 * @param lastAppliedSeq    the highest seq the server has committed
 * @param schemaVersion     the version of the schema {@code /schema} serves; 0 = none submitted
 * @param historyEmpty      the site has no checkpoint, no request, no committed record and no open session: there is
 *                          nothing to wait for (issue #408)
 * @param checkpointPending a full session's standing checkpoint request (issue #408); absent from the
 *                          body when none stands
 */
@Schema(description = "Bit BI v2: a site's epoch, checkpoint pointer, applied watermark and schema version")
public record BitBiV2SiteStateDto(
        @Schema(description = "Site identifier", example = "0199baac-f852-753f-6fc3-7c994fc38654")
        UUID siteId,

        @Schema(description = "Baseline epoch; moves on a history wipe and on a re-baseline", example = "3")
        long epoch,

        @Schema(description = "Seq of the current checkpoint snapshots; 0 = no checkpoint yet", example = "5020646")
        long checkpointSeq,

        @Schema(description = "Highest seq the server has committed", example = "5023845")
        long lastAppliedSeq,

        @Schema(description = "Version of the schema /schema serves; 0 = none submitted", example = "2")
        int schemaVersion,

        @Schema(description = "True while the site has no checkpoint, no checkpoint request and no committed "
                + "record — nothing will be built until the client sends data (issue #408)", example = "false")
        boolean historyEmpty,

        @JsonInclude(JsonInclude.Include.NON_NULL)
        @Schema(description = "A full session's checkpoint request, while one stands (issue #408); "
                + "absent otherwise. The checkpoint that serves it reaches checkpointSeq >= forSeq",
                nullable = true)
        CheckpointPending checkpointPending
) {

    /**
     * A full session's standing checkpoint request.
     *
     * @param forSeq the seq the checkpoint will reach: the full session's last seq
     * @param since  when the request was written
     * @param state  {@code building} while a build of the site is running, {@code queued} otherwise
     */
    @Schema(description = "A full session's checkpoint request (issue #408)")
    public record CheckpointPending(
            @Schema(description = "The seq the checkpoint will reach: the full session's last seq",
                    example = "5020646")
            long forSeq,

            @Schema(description = "When the request was written", example = "2026-12-15T10:42:07.123Z")
            Instant since,

            @Schema(description = "building while a build of the site runs, queued otherwise",
                    allowableValues = {"queued", "building"}, example = "queued")
            String state
    ) {

        static CheckpointPending from(PendingCheckpoint pending) {
            return new CheckpointPending(pending.forSeq(),
                    pending.since() == null ? null : pending.since().toInstant(ZoneOffset.UTC),
                    pending.building() ? "building" : "queued");
        }
    }

    /**
     * @param state the read model
     * @return its wire form
     */
    public static BitBiV2SiteStateDto from(BitBiV2QueryService.SiteState state) {
        return new BitBiV2SiteStateDto(state.siteId(), state.epoch(), state.checkpointSeq(),
                state.lastAppliedSeq(), state.schemaVersion(), state.historyEmpty(),
                state.checkpointPending() == null ? null : CheckpointPending.from(state.checkpointPending()));
    }
}
