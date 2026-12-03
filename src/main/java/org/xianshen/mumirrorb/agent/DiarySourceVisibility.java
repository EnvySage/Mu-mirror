package org.xianshen.mumirrorb.agent;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.xianshen.mumirrorb.mapper.DiaryRecallAccessMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DiarySourceVisibility {
    public static final String UNAVAILABLE = "这条历史回复引用的日记目前无法核对。";

    private final DiaryRecallAccessMapper access;

    public boolean canReplay(UUID userId, List<Map<String, Object>> sources) {
        if (sources == null || sources.isEmpty()) return true;
        var records = new HashSet<Long>();
        for (var source : sources) {
            if (!(source.get("record_id") instanceof Number id) || id.longValue() <= 0) return false;
            records.add(id.longValue());
        }
        var rows = access.selectReadableQuotes(userId, records);
        return sources.stream().allMatch(source -> rows.stream().anyMatch(row -> matches(source, row)));
    }

    private static boolean matches(Map<String, Object> source, DiaryRecallAccessMapper.ReadableQuote row) {
        if (((Number) source.get("record_id")).longValue() != row.recordId()
                || !(source.get("quote") instanceof String quote) || quote.isBlank()) return false;
        Object chunk = source.get("chunk_id");
        Object position = source.get("quote_start_cp");
        if (chunk == null && position == null) return row.segment().startsWith(quote);
        if (!(chunk instanceof Number chunkId) || !(position instanceof Number offset)
                || chunkId.longValue() != row.chunkId() || offset.longValue() < 0
                || offset.longValue() > row.segment().length()) return false;
        int codePoints = row.segment().codePointCount(0, row.segment().length());
        return offset.intValue() <= codePoints
                && row.segment().startsWith(quote, row.segment().offsetByCodePoints(0, offset.intValue()));
    }
}
