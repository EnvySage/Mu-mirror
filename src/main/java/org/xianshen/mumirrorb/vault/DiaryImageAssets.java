package org.xianshen.mumirrorb.vault;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.common.enums.ResultCode;
import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DiaryImageAssets {
    public static final String CATEGORY = "diary";
    public static final int MAX_IMAGES = 6;

    private final NamedParameterJdbcTemplate jdbc;

    @Transactional
    public void reserve(UUID userId, UUID proposalId, Long sourceRecordId, List<Long> assetIds) {
        Set<Long> wanted = checkedIds(assetIds);
        List<Attachment> locked = lockAssets(userId, proposalId, sourceRecordId, wanted, false);
        validateAttachments(locked, wanted, sourceRecordId, proposalId);
        for (Attachment asset : locked) {
            if (!wanted.contains(asset.id())) {
                softDelete(asset.id());
            } else if (asset.recordId() == null && !Objects.equals(asset.proposalId(), proposalId)) {
                jdbc.update("UPDATE vault_items SET diary_proposal_id = :proposal WHERE id = :id",
                        Map.of("proposal", proposalId, "id", asset.id()));
            }
        }
    }

    @Transactional
    public void bind(UUID userId, UUID proposalId, long recordId, List<Long> assetIds) {
        Set<Long> wanted = checkedIds(assetIds);
        List<Attachment> locked = lockAssets(userId, proposalId, recordId, wanted, true);
        validateAttachments(locked, wanted, recordId, proposalId);
        for (Attachment asset : locked) {
            if (wanted.contains(asset.id())) {
                if (asset.recordId() == null) {
                    jdbc.update("""
                            UPDATE vault_items
                            SET diary_record_id = :record, diary_proposal_id = NULL, diary_saved_at = now()
                            WHERE id = :id
                            """, Map.of("record", recordId, "id", asset.id()));
                }
            } else if (asset.recordId() != null) {
                detach(asset.id());
            } else {
                softDelete(asset.id());
            }
        }
    }

    @Transactional
    public void detach(UUID userId, long recordId) {
        for (Attachment asset : lockAssets(userId, null, recordId, Set.of(), true)) {
            detach(asset.id());
        }
    }

    @Transactional
    public void discard(UUID userId, UUID proposalId) {
        for (Attachment asset : lockAssets(userId, proposalId, null, Set.of(), false)) {
            softDelete(asset.id());
        }
    }

    public void assertDeletable(UUID userId, long assetId) {
        checkDeletable(singleAsset(userId, assetId, false));
    }

    @Transactional
    public void deleteUnbound(UUID userId, long assetId) {
        checkDeletable(singleAsset(userId, assetId, true));
        softDelete(assetId);
    }

    @Scheduled(fixedDelayString = "${mirror.vault.diary-cleanup-delay-ms:3600000}",
            initialDelayString = "${mirror.vault.diary-cleanup-delay-ms:3600000}")
    @Transactional
    public void cleanupExpired() {
        List<Long> expired = jdbc.queryForList("""
                SELECT v.id
                FROM vault_items v
                WHERE v.category = 'diary' AND v.deleted_at IS NULL
                  AND v.diary_saved_at IS NULL AND v.created_at <= now() - interval '24 hours'
                  AND NOT EXISTS (SELECT 1 FROM assistant_actions a
                                  WHERE a.id = v.diary_proposal_id AND a.user_id = v.user_id
                                    AND a.state IN ('PENDING', 'EXECUTING'))
                ORDER BY v.created_at, v.id
                LIMIT 128 FOR UPDATE OF v SKIP LOCKED
                """, Map.of(), Long.class);
        expired.forEach(this::softDelete);
    }

    public void storeThumbnail(long assetId, byte[] thumbnail) {
        jdbc.update("INSERT INTO vault_thumbnails(vault_item_id, data) VALUES (:id, :data)",
                Map.of("id", assetId, "data", thumbnail));
    }

    public byte[] thumbnail(UUID userId, long assetId) {
        return jdbc.query("""
                SELECT t.data
                FROM vault_thumbnails t
                JOIN vault_items v ON v.id = t.vault_item_id
                WHERE v.id = :id AND v.user_id = :owner AND v.category = 'diary' AND v.deleted_at IS NULL
                """, Map.of("owner", userId, "id", assetId),
                rs -> rs.next() ? rs.getBytes("data") : null);
    }

    public long thumbnailBytes(UUID userId) {
        Long size = jdbc.queryForObject("""
                SELECT coalesce(sum(octet_length(t.data)), 0)
                FROM vault_thumbnails t
                JOIN vault_items v ON v.id = t.vault_item_id
                WHERE v.user_id = :owner AND v.deleted_at IS NULL
                """, Map.of("owner", userId), Long.class);
        return size == null ? 0 : size;
    }

    public Map<Long, RecordInfo> recordInfo(UUID userId, Collection<Long> recordIds) {
        if (recordIds == null || recordIds.isEmpty()) {
            return Map.of();
        }
        var parameters = new MapSqlParameterSource().addValue("owner", userId).addValue("ids", recordIds);
        Map<Long, RecordInfo> result = new HashMap<>();
        jdbc.query("""
                SELECT r.id, (r.created_at AT TIME ZONE 'Asia/Shanghai')::date AS diary_date,
                       title.value, r.content
                FROM records r
                LEFT JOIN LATERAL (
                    SELECT c.metadata->>'title' AS value
                    FROM chunks c WHERE c.record_id = r.id AND c.user_id = r.user_id
                      AND nullif(btrim(c.metadata->>'title'), '') IS NOT NULL
                    ORDER BY c.id LIMIT 1
                ) title ON true
                WHERE r.id IN (:ids) AND r.user_id = :owner AND r.deleted_at IS NULL AND r.source = 'user'
                """, parameters, rs -> {
            String title = rs.getString("value");
            if (title == null || title.isBlank()) {
                title = DiaryImageTokens.titleFromContent(rs.getString("content"));
            }
            long id = rs.getLong("id");
            result.put(id, new RecordInfo(id, title, rs.getObject("diary_date", LocalDate.class)));
        });
        return result;
    }

    public RecordInfo recordInfo(UUID userId, long recordId) {
        return jdbc.query("""
                SELECT (r.created_at AT TIME ZONE 'Asia/Shanghai')::date AS diary_date,
                       title.value, r.content
                FROM records r
                LEFT JOIN LATERAL (
                    SELECT c.metadata->>'title' AS value
                    FROM chunks c WHERE c.record_id = r.id AND c.user_id = r.user_id
                      AND nullif(btrim(c.metadata->>'title'), '') IS NOT NULL
                    ORDER BY c.id LIMIT 1
                ) title ON true
                WHERE r.id = :id AND r.user_id = :owner AND r.deleted_at IS NULL AND r.source = 'user'
                """, Map.of("owner", userId, "id", recordId), rs -> {
            if (!rs.next()) {
                return null;
            }
            String title = rs.getString("value");
            if (title == null || title.isBlank()) {
                title = titleFromContent(rs.getString("content"));
            }
            return new RecordInfo(recordId, title, rs.getObject("diary_date", LocalDate.class));
        });
    }

    public void lockQuota(UUID userId) {
        jdbc.query("SELECT id FROM users WHERE id = :owner FOR NO KEY UPDATE",
                Map.of("owner", userId), rs -> null);
    }

    private Attachment singleAsset(UUID userId, long assetId, boolean forUpdate) {
        String sql = """
                SELECT id, diary_record_id, diary_proposal_id, diary_saved_at IS NOT NULL AS saved
                FROM vault_items
                WHERE id = :id AND user_id = :owner AND category = 'diary' AND deleted_at IS NULL
                """;
        Attachment asset = jdbc.query(sql + (forUpdate ? " FOR UPDATE" : ""),
                Map.of("id", assetId, "owner", userId), rs -> rs.next()
                        ? new Attachment(rs.getLong("id"), rs.getObject("diary_record_id", Long.class),
                            rs.getObject("diary_proposal_id", UUID.class), rs.getBoolean("saved"))
                        : null);
        if (asset == null) {
            throw imageNotFound();
        }
        return asset;
    }

    private List<Attachment> lockAssets(UUID userId, UUID proposalId, Long recordId,
                                         Set<Long> wanted, boolean includeRecord) {
        var parameters = new MapSqlParameterSource()
                .addValue("owner", userId)
                .addValue("wanted", wanted.isEmpty() ? Set.of(-1L) : wanted)
                .addValue("proposal", proposalId)
                .addValue("record", includeRecord ? recordId : null);
        return jdbc.query("""
                SELECT id, diary_record_id, diary_proposal_id, diary_saved_at IS NOT NULL AS saved
                FROM vault_items
                WHERE user_id = :owner AND category = 'diary' AND deleted_at IS NULL
                  AND (id IN (:wanted) OR diary_proposal_id = CAST(:proposal AS uuid)
                       OR diary_record_id = CAST(:record AS bigint))
                ORDER BY id FOR UPDATE
                """, parameters, (rs, row) -> new Attachment(rs.getLong("id"),
                rs.getObject("diary_record_id", Long.class), rs.getObject("diary_proposal_id", UUID.class),
                rs.getBoolean("saved")));
    }

    private static Set<Long> checkedIds(List<Long> ids) {
        if (ids.size() > MAX_IMAGES) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "单篇日记最多 6 张图片");
        }
        Set<Long> unique = new HashSet<>(ids);
        if (unique.size() != ids.size() || unique.stream().anyMatch(id -> id == null || id < 1)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "日记图片不能重复引用或使用无效编号");
        }
        return unique;
    }

    private static void validateAttachments(List<Attachment> locked, Set<Long> wanted,
                                            Long recordId, UUID proposalId) {
        int found = 0;
        for (Attachment asset : locked) {
            if (!wanted.contains(asset.id())) {
                continue;
            }
            found++;
            boolean differentRecord = asset.recordId() != null && !Objects.equals(asset.recordId(), recordId);
            boolean differentProposal = asset.proposalId() != null && !Objects.equals(asset.proposalId(), proposalId);
            if (differentRecord || differentProposal || (asset.saved() && asset.recordId() == null)) {
                throw new BusinessException(409, "这张图片已被其他日记或审核稿使用，请重新选图");
            }
        }
        if (found != wanted.size()) {
            throw imageNotFound();
        }
    }

    private void checkDeletable(Attachment asset) {
        if (asset.recordId() != null || (asset.proposalId() != null && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM assistant_actions WHERE id = :id
                               AND state IN ('PENDING', 'EXECUTING'))
                """, Map.of("id", asset.proposalId()), Boolean.class)))) {
            throw new BusinessException(409, "图片已关联日记，请从日记中移除");
        }
    }

    private void softDelete(long assetId) {
        var parameters = Map.of("id", assetId);
        jdbc.update("""
                UPDATE vault_items SET deleted_at = now(), diary_proposal_id = NULL
                WHERE id = :id
                """, parameters);
        jdbc.update("DELETE FROM vault_thumbnails WHERE vault_item_id = :id", parameters);
        jdbc.update("DELETE FROM vault_blobs WHERE vault_item_id = :id", parameters);
    }

    private void detach(long assetId) {
        jdbc.update("UPDATE vault_items SET diary_record_id = NULL WHERE id = :id",
                Map.of("id", assetId));
    }

    private static String titleFromContent(String content) {
        return DiaryImageTokens.titleFromContent(content);
    }

    private static BusinessException imageNotFound() {
        return new BusinessException(ResultCode.RECORD_NOT_FOUND, "日记图片不存在或已删除");
    }

    private record Attachment(long id, Long recordId, UUID proposalId, boolean saved) { }

    public record RecordInfo(long id, String title, LocalDate date) { }
}
