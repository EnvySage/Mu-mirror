package org.xianshen.mumirrorb.vault;

import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/** Internal Markdown attachments are stored in the diary original, never in AI segments. */
public final class DiaryImageTokens {
    private static final Pattern TOKEN = Pattern.compile("!\\[[^\\]\\\\\\r\\n]{0,120}]\\(vault:([1-9][0-9]{0,18})\\)");
    private static final Pattern MARKDOWN = Pattern.compile(
            "(?m)^ {0,3}(`{3,}|~{3,})([^\\r\\n]*)|(?<!`)(`+)(?!`)[^\\r\\n]+?\\3(?!`)|" + TOKEN);
    private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");
    private static final Pattern LINE_PREFIX = Pattern.compile("^ {0,3}(?:#{1,6}[ \\t]+|>[ \\t]?|[-*+][ \\t]+|\\d+[.)][ \\t]+)");
    private static final Pattern EDGE_EMPHASIS = Pattern.compile("^(?:\\*\\*|__|\\*|_|`)+|(?:\\*\\*|__|\\*|_|`)+$");
    private static final String MAX_ID = Long.toString(Long.MAX_VALUE);

    private DiaryImageTokens() {}

    public static List<Long> ids(String content) {
        var ids = new ArrayList<Long>();
        var seen = new HashSet<Long>();
        for (MatchResult image : attachments(content)) {
            long id = Long.parseLong(image.group(4));
            if (!seen.add(id)) throw new BusinessException(400, "一张日记图片只能插入一次");
            ids.add(id);
            if (ids.size() > 6) throw new BusinessException(400, "一篇日记最多 6 张图片");
        }
        return List.copyOf(ids);
    }

    /** Protect model inputs even when a legacy string contains a literal attachment token. */
    public static String withoutImages(String text) {
        if (text == null || !text.contains("(vault:")) return text;
        return TOKEN.matcher(text).replaceAll("");
    }

    /** The review attachment edit is permitted to add or remove attachment lines only. */
    public static boolean sameText(String before, String after) {
        if (Objects.equals(before, after)) return true;
        if (before == null || after == null || (ids(before).isEmpty() && ids(after).isEmpty())) return false;
        return WHITESPACE.matcher(withoutAttachments(before)).replaceAll("")
                .equals(WHITESPACE.matcher(withoutAttachments(after)).replaceAll(""));
    }

    /** A short plain-text title for asset lists; images and block markers are not part of it. */
    public static String titleFromContent(String content) {
        String title = withoutImages(content == null ? "" : content).lines()
                .map(line -> EDGE_EMPHASIS.matcher(
                        LINE_PREFIX.matcher(line.strip()).replaceFirst("").strip()).replaceAll("").strip())
                .filter(line -> !line.isEmpty())
                .findFirst().orElse("日记");
        return title.substring(0, title.offsetByCodePoints(0, Math.min(60, title.codePointCount(0, title.length()))));
    }

    private static List<MatchResult> attachments(String content) {
        if (content == null || !content.contains("(vault:")) return List.of();
        var matches = MARKDOWN.matcher(content);
        var result = new ArrayList<MatchResult>();
        String fence = null;
        while (matches.find()) {
            String marker = matches.group(1);
            if (marker != null) {
                if (fence == null) {
                    fence = marker;
                } else if (marker.charAt(0) == fence.charAt(0) && marker.length() >= fence.length()
                        && matches.group(2).isBlank()) {
                    fence = null;
                }
                continue;
            }
            String id = matches.group(4);
            if (fence == null && id != null && !escaped(content, matches.start())
                    && (id.length() < MAX_ID.length() || id.compareTo(MAX_ID) <= 0)) {
                result.add(matches.toMatchResult());
            }
        }
        return result;
    }

    private static String withoutAttachments(String content) {
        var result = new StringBuilder();
        int position = 0;
        for (MatchResult image : attachments(content)) {
            result.append(content, position, image.start());
            position = image.end();
        }
        return result.append(content, position, content.length()).toString();
    }

    private static boolean escaped(String content, int index) {
        int slashes = 0;
        while (index > 0 && content.charAt(--index) == '\\') slashes++;
        return slashes % 2 != 0;
    }
}
