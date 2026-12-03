package org.xianshen.mumirrorb.agent;

import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.mapper.DiaryRecallAccessMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DiarySourceVisibilityTest {
    @Test
    void verifiesCodePointOffsetAgainstCurrentlyReadableChunk() {
        var mapper = mock(DiaryRecallAccessMapper.class);
        var owner = UUID.randomUUID();
        var sources = List.<Map<String, Object>>of(Map.of(
                "record_id", 10L, "chunk_id", 21L, "quote_start_cp", 2, "quote", "琴颈太粗"));
        var visibility = new DiarySourceVisibility(mapper);
        when(mapper.selectReadableQuotes(owner, Set.of(10L))).thenReturn(List.of(
                new DiaryRecallAccessMapper.ReadableQuote(10L, 21L, "🎸：琴颈太粗")));
        assertTrue(visibility.canReplay(owner, sources));

        when(mapper.selectReadableQuotes(owner, Set.of(10L))).thenReturn(List.of(
                new DiaryRecallAccessMapper.ReadableQuote(10L, 22L, "🎸：琴颈太粗")));
        assertFalse(visibility.canReplay(owner, sources));
    }

    @Test
    void legacyQuoteAlsoNeedsCurrentMatchingText() {
        var mapper = mock(DiaryRecallAccessMapper.class);
        var owner = UUID.randomUUID();
        var sources = List.<Map<String, Object>>of(Map.of("record_id", 10L, "quote", "原来的文字"));
        var visibility = new DiarySourceVisibility(mapper);
        when(mapper.selectReadableQuotes(owner, Set.of(10L))).thenReturn(List.of(
                new DiaryRecallAccessMapper.ReadableQuote(10L, 21L, "仍有授权的其他段落")));
        assertFalse(visibility.canReplay(owner, sources));
    }
}
