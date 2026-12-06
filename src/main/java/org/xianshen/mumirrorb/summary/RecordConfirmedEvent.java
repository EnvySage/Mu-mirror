package org.xianshen.mumirrorb.summary;

import java.util.UUID;

/** Emitted after a user record is confirmed, so its written day can be re-summarized. */
public record RecordConfirmedEvent(UUID userId, Long recordId) {}
