package org.xianshen.mumirrorb.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class GlossaryRevisionHandler implements ActionHandler {
    public static final String KIND = "glossary.revise";
    private static final Set<String> FIELDS = Set.of("termId", "baseVersion", "description",
            "aliases", "sourceRecordId", "sourceChunkId", "sourceContentVersion", "expiresAt");
    private final JdbcTemplate database;
    private final ObjectMapper json;

    @Override public Set<String> kinds() {
        return Set.of(KIND);
    }

    @Override public JsonNode validateAndPreview(UUID userId, String kind, JsonNode payload) {
        if (payload == null || !payload.isObject() || payload.size() != FIELDS.size())
            throw conflict("词义建议字段无效");
        payload.fieldNames().forEachRemaining(key -> {
            if (!FIELDS.contains(key)) throw conflict("词义建议字段无效");
        });
        long termId = id(payload, "termId");
        id(payload, "baseVersion");
        long chunk = id(payload, "sourceChunkId");
        long record = id(payload, "sourceRecordId");
        long sourceVersion = id(payload, "sourceContentVersion");
        var aliases = payload.path("aliases");
        var description = payload.path("description");
        if (!description.isTextual() || description.asText().isBlank() || description.asText().length() > 500
                || !aliases.isArray() || aliases.size() > 20) throw conflict("建议释义或别名无效");
        for (JsonNode alias : aliases) {
            if (!alias.isTextual() || alias.asText().isBlank() || alias.asText().length() > 100)
                throw conflict("建议别名无效");
        }
        OffsetDateTime expiry;
        try {
            expiry = OffsetDateTime.parse(payload.path("expiresAt").asText());
        } catch (java.time.format.DateTimeParseException ex) {
            throw conflict("建议有效期无效");
        }
        if (!expiry.isAfter(OffsetDateTime.now())) throw conflict("建议已过期，请重新抽取");
        if (!Boolean.TRUE.equals(database.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM mirror_ai.record_chunks c
                JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
                WHERE c.user_id=? AND c.record_id=? AND c.chunk_id=? AND src.content_version=?)
                """, Boolean.class, userId, record, chunk, sourceVersion))) throw conflict("这条建议的日记依据已无法使用");

        var current = database.query("""
                SELECT term,description,version FROM user_terms
                WHERE user_id=? AND id=? AND status='confirmed'
                """, (rs, n) -> new Term(rs.getString("term"), rs.getString("description"), rs.getLong("version")),
                userId, termId).stream().findFirst().orElseThrow(() -> conflict("已生效词条不存在"));
        var preview = json.createObjectNode().put("requiresConfirmation", true).put("term", current.name())
                .put("currentDescription", current.description());
        preview.putObject("targetVersions").put("termVersion", Long.toString(current.version()));
        return preview;
    }

    @Override public void validatePreparation(String kind, JsonNode payload, JsonNode preview) {
        if (payload.path("baseVersion").asLong() != preview.path("targetVersions").path("termVersion").asLong())
            throw conflict("词义已更新，请重新抽取");
    }

    @Override public void validateEdit(String kind, JsonNode original, JsonNode edited) {
        if (!original.equals(edited)) throw conflict("请在词条编辑入口手动修改释义");
    }

    @Override public ActionExecution execute(AuthorizedAction action) {
        var payload = action.getPayload();
        database.queryForObject("SELECT set_config('mirror.glossary_user_write','on',true)", String.class);
        int changed = database.update("""
                UPDATE user_terms SET description=?, aliases=?::jsonb, origin='diary',
                    source_chunk_id=?, source_record_id=?, source_content_version=?, last_confirmed_at=now(), updated_at=now()
                WHERE user_id=? AND id=? AND status='confirmed' AND version=?
                  AND EXISTS (SELECT 1 FROM mirror_ai.record_chunks c
                    JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
                    WHERE c.user_id=? AND c.record_id=? AND c.chunk_id=? AND src.content_version=?)
                """, payload.path("description").asText().strip(), payload.path("aliases").toString(),
                id(payload, "sourceChunkId"), id(payload, "sourceRecordId"), id(payload, "sourceContentVersion"), action.getUserId(),
                id(payload, "termId"), id(payload, "baseVersion"), action.getUserId(),
                id(payload, "sourceRecordId"), id(payload, "sourceChunkId"), id(payload, "sourceContentVersion"));
        if (changed != 1) throw conflict("词义或来源已变化，请刷新后重试");
        return ActionExecution.applied(json.createObjectNode().put("termId", id(payload, "termId")));
    }

    private static long id(JsonNode payload, String name) {
        var value = payload.path(name);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() <= 0)
            throw conflict("建议的词条或来源无效");
        return value.asLong();
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(409, message);
    }

    private record Term(String name, String description, long version) {}
}
