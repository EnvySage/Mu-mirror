package org.xianshen.mumirrorb.service;

import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.vault.DiaryImageTokens;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DiaryImageTokensTest {
    @Test
    void bindsAtMostSixDistinctImagesInBodyOrder() {
        assertEquals(List.of(), DiaryImageTokens.ids("没有图片"));
        assertEquals(List.of(8L), DiaryImageTokens.ids("看海\n![](vault:8)"));
        assertEquals(List.of(7L, 3L, 12L, 6L, 9L, 5L), DiaryImageTokens.ids(
                "![](vault:7) ![](vault:3) ![](vault:12) ![](vault:6) ![](vault:9) ![](vault:5)"));
        assertThrows(BusinessException.class, () -> DiaryImageTokens.ids(
                "![](vault:1) ![](vault:2) ![](vault:3) ![](vault:4) ![](vault:5) ![](vault:6) ![](vault:7)"));
        assertThrows(BusinessException.class, () -> DiaryImageTokens.ids("![](vault:1) ![重复](vault:1)"));
    }

    @Test
    void codeAndEscapesDoNotBindDiaryAssets() {
        String content = "`![](vault:1)` \\![](vault:2) ![实际](vault:3)";
        assertEquals(List.of(3L), DiaryImageTokens.ids(content));
        assertEquals("`` \\ ", DiaryImageTokens.withoutImages(content));
    }

    @Test
    void fencedLiteralsStayInTheOriginalWithoutBinding() {
        assertEquals(List.of(3L), DiaryImageTokens.ids("~~~md\n![](vault:1)\n~~~\n![](vault:3)"));
        assertEquals(List.of(3L), DiaryImageTokens.ids("![](vault:3)\r\n~~~\r\n![](vault:1)"));
    }

    @Test
    void reviewImageChangesKeepOriginalWordsAndLiteralMarkdown() {
        assertTrue(DiaryImageTokens.sameText("看海\n![](vault:1)", "看海\n![](vault:2)"));
        assertFalse(DiaryImageTokens.sameText("看海\n![](vault:1)", "看山\n![](vault:2)"));
        assertFalse(DiaryImageTokens.sameText("`![](vault:1)`\n![](vault:2)", "`![](vault:3)`\n![](vault:2)"));
    }

    @Test
    void titleSkipsImagesAndBlockMarkers() {
        assertEquals("看海", DiaryImageTokens.titleFromContent("![](vault:1)\n# 看海\n正文"));
        assertEquals("看海", DiaryImageTokens.titleFromContent("> **看海**\n正文"));
        assertEquals("看海", DiaryImageTokens.titleFromContent("- 看海"));
        assertEquals("1. 看海", DiaryImageTokens.titleFromContent("1. 1. 看海"));
        assertEquals("日记", DiaryImageTokens.titleFromContent("![](vault:1)\n"));
    }
}
