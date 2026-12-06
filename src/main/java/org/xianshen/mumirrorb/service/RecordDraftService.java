package org.xianshen.mumirrorb.service;

import org.xianshen.mumirrorb.pojo.DTO.RecordDraftDTO;
import java.util.UUID;

/** Prepares editable record proposals without creating records or changing authorization. */
public interface RecordDraftService {
    RecordDraftDTO prepare(UUID userId, RecordDraftDTO input);
    RecordDraftDTO prepareCore(UUID userId, RecordDraftDTO input);
    void reanalyzeCore(UUID userId, RecordDraftDTO draft);
    void addSuggestions(UUID userId, RecordDraftDTO draft);
}
