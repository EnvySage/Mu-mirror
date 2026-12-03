package org.xianshen.mumirrorb.tarot;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TarotMentionPolicyTest {
    @Test
    void recognizesDiscussionOfDrawingLuckWithoutTheWordTarot() {
        assertEquals(TarotMentionPolicy.Mode.EXPLICIT,
                TarotMentionPolicy.evaluate("我看占卜的运气也不怎么样，真倒霉", false));
    }

    @Test
    void keepsGenericQuestionsAndTasksOutOfTheDivinationContext() {
        assertEquals(TarotMentionPolicy.Mode.NONE, TarotMentionPolicy.evaluate("占卜是什么？", false));
        assertEquals(TarotMentionPolicy.Mode.NONE,
                TarotMentionPolicy.evaluate("占卜的运气怎么样，帮我写个函数", false));
    }

    @Test
    void respectsRequestsToStopOrResumeDivinationMentions() {
        assertEquals(TarotMentionPolicy.Mode.SUPPRESS, TarotMentionPolicy.evaluate("别再提占卜的运气", false));
        assertEquals(TarotMentionPolicy.Mode.RESUME, TarotMentionPolicy.evaluate("可以再提占卜了", true));
    }

    @Test
    void recognizesEmotionWithoutTreatingItAsAnExplicitRequest() {
        for (var question : new String[]{"今天真倒霉", "我今天心情很差", "有点焦虑", "今天好烦", "我今天\n心里挺难受的"}) {
            assertEquals(TarotMentionPolicy.Mode.CASUAL, TarotMentionPolicy.evaluate(question, false));
            assertEquals(TarotMentionPolicy.Mode.NONE, TarotMentionPolicy.evaluate(question, true));
        }
        assertEquals(TarotMentionPolicy.Mode.NONE,
                TarotMentionPolicy.evaluate("有点焦虑\n帮我总结今天的记录", false));
        assertEquals(TarotMentionPolicy.Mode.NONE, TarotMentionPolicy.evaluate("> 今天真倒霉\n我来问个问题", false));
    }
}
