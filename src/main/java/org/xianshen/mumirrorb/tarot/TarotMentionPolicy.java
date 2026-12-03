package org.xianshen.mumirrorb.tarot;

/** Deliberately conservative: uncertainty means no unsolicited tarot. */
public final class TarotMentionPolicy {
    public enum Mode { NONE, EXPLICIT, CASUAL, SUPPRESS, RESUME }
    public enum DrawPreference { LATEST, DAILY, QUESTION }

    private static final String DAILY_DRAW = "(日牌|每日运势|今日运势|每日抽牌)";
    private static final String QUESTION_DRAW = "(问题牌|问一问.{0,8}(?:的牌|抽到|占卜|塔罗))";

    public static Mode evaluate(String question, boolean suppressed) {
        String q = messageText(question);
        if (q.matches("(?s).*(别|不要|停止|不想|不可以|不能).{0,6}(塔罗|日牌|运势|占卜).*")) return Mode.SUPPRESS;
        if (q.matches("(?s).*(恢复|可以继续|重新开启|可以再提).{0,6}(塔罗|日牌|运势|占卜).*")
                || (suppressed && q.matches("(现在)?可以再提(了|啦)?[。！!]?"))) return Mode.RESUME;
        if (q.matches("(?is).*(代码|函数|编程|SQL|待办|标记|删除|查找|查询|搜索|查.{0,8}记录|帮我写|翻译|总结|制定|生成|提醒|安排).*") ) return Mode.NONE;
        if (q.matches("(?s).*(塔罗|" + DAILY_DRAW + "|" + QUESTION_DRAW
                + "|今天.{0,4}(抽到|牌|运势)|占卜.{0,4}(运气|运势|结果|抽到|牌)).*")) return Mode.EXPLICIT;
        if (!suppressed && q.length() <= 100 && q.matches("(?s).*(想尝试|有点犹豫|期待|怕不会|最近感觉|最近觉得"
                + "|(?:今天|最近|总是|真|太).{0,6}倒霉|心情.{0,4}(?:很差|不好|低落)"
                + "|(?:有点|好|很|挺|太)(?:焦虑|难过|难受|沮丧|烦躁?|疲惫|低落|委屈)).*")) return Mode.CASUAL;
        return Mode.NONE;
    }

    public static DrawPreference drawPreference(String question) {
        String q = messageText(question);
        boolean daily = q.matches("(?s).*" + DAILY_DRAW + ".*");
        boolean specificQuestion = q.matches("(?s).*" + QUESTION_DRAW + ".*");
        if (daily == specificQuestion) return DrawPreference.LATEST;
        return daily ? DrawPreference.DAILY : DrawPreference.QUESTION;
    }

    private static String messageText(String question) {
        return (question == null ? "" : question).replaceAll("(?s)```.*?```", "")
                .replaceAll("(?m)^\\s*>.*$", "").strip();
    }
}
