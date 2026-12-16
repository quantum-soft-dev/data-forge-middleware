package com.bitbi.dfm.delta.domain;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A full session's checkpoint request as the dispatcher read it (issue #408). A failure is
 * recorded against exactly this reading — seq, epoch and attempt count — so a request replaced in
 * the meantime is never charged for an attempt it did not make.
 *
 * @param siteId      the site
 * @param forSeq      the seq the checkpoint must reach
 * @param epoch       the baseline epoch the request was opened in
 * @param attempts    failed builds already spent on it
 * @param requestedAt when it was written (UTC)
 */
public record CheckpointDueTicket(UUID siteId, long forSeq, long epoch, int attempts, LocalDateTime requestedAt) {
}
