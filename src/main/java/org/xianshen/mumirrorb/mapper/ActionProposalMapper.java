package org.xianshen.mumirrorb.mapper;

import org.apache.ibatis.annotations.*;
import org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler;
import org.xianshen.mumirrorb.pojo.DO.ActionProposal;
import java.util.List;
import java.util.UUID;

@Mapper
public interface ActionProposalMapper {
    @Select("SELECT * FROM assistant_actions WHERE user_id = #{userId}::uuid AND prepare_key = #{prepareKey}")
    @Results(id = "actionProposal", value = {
            @Result(column = "payload", property = "payload", typeHandler = JsonNodeTypeHandler.class),
            @Result(column = "preview", property = "preview", typeHandler = JsonNodeTypeHandler.class),
            @Result(column = "target_versions", property = "targetVersions", typeHandler = JsonNodeTypeHandler.class),
            @Result(column = "result", property = "result", typeHandler = JsonNodeTypeHandler.class)
    })
    ActionProposal findByPrepareKey(@Param("userId") UUID userId, @Param("prepareKey") String prepareKey);

    @Select("SELECT id FROM chat_sessions WHERE id=#{sessionId}::uuid AND user_id=#{userId}::uuid FOR UPDATE")
    UUID lockMemoryCandidateSession(@Param("userId") UUID userId, @Param("sessionId") UUID sessionId);

    @Select("SELECT count(*) FROM assistant_actions WHERE user_id=#{userId}::uuid " +
            "AND source_session_id=#{sessionId}::uuid AND kind='memory.accept'")
    int countMemoryCandidates(@Param("userId") UUID userId, @Param("sessionId") UUID sessionId);

    @Select("SELECT * FROM assistant_actions WHERE user_id = #{userId}::uuid AND id = #{actionId}::uuid")
    @ResultMap("actionProposal")
    ActionProposal findOwned(@Param("userId") UUID userId, @Param("actionId") UUID actionId);

    @Select("SELECT * FROM assistant_actions WHERE user_id = #{userId}::uuid AND id = #{actionId}::uuid FOR UPDATE")
    @ResultMap("actionProposal")
    ActionProposal lockOwned(@Param("userId") UUID userId, @Param("actionId") UUID actionId);

    @Select("SELECT * FROM assistant_actions WHERE id = #{actionId}::uuid FOR UPDATE")
    @ResultMap("actionProposal")
    ActionProposal lockForCompletion(@Param("actionId") UUID actionId);

    @Select("""
            SELECT * FROM assistant_actions
            WHERE user_id = #{userId}::uuid AND source_session_id = #{sessionId}::uuid
            ORDER BY created_at, id
            """)
    @ResultMap("actionProposal")
    List<ActionProposal> listForSession(@Param("userId") UUID userId, @Param("sessionId") UUID sessionId);

    @Select("""
            SELECT * FROM assistant_actions
            WHERE user_id = #{userId}::uuid AND kind IN ('record.create', 'record.organize')
              AND (state IN ('PENDING', 'EXECUTING', 'FAILED', 'STALE')
                OR (state = 'SUCCEEDED' AND updated_at > NOW() - INTERVAL '1 day'))
            ORDER BY CASE WHEN state IN ('PENDING', 'EXECUTING') THEN 0 ELSE 1 END, created_at DESC, id
            LIMIT 200
            """)
    @ResultMap("actionProposal")
    List<ActionProposal> listRecordWorkflows(@Param("userId") UUID userId);

    @Select("""
            SELECT a.* FROM assistant_actions a JOIN user_terms t
              ON t.user_id=a.user_id AND t.id::text=a.payload->>'termId'
            WHERE a.user_id=#{userId}::uuid AND a.kind='glossary.revise' AND a.state='PENDING'
              AND t.status='confirmed' AND t.version::text=a.payload->>'baseVersion'
              AND (a.payload->>'expiresAt')::timestamptz > now()
              AND EXISTS (SELECT 1 FROM mirror_ai.record_chunks c
                JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
                WHERE c.user_id=a.user_id AND c.record_id::text=a.payload->>'sourceRecordId'
                  AND c.chunk_id::text=a.payload->>'sourceChunkId' AND src.content_version::text=a.payload->>'sourceContentVersion')
            ORDER BY a.created_at DESC, a.id DESC LIMIT 30
            """)
    @ResultMap("actionProposal")
    List<ActionProposal> listGlossaryRevisions(@Param("userId") UUID userId);

    @Select("SELECT EXISTS(SELECT 1 FROM chat_sessions WHERE id = #{sessionId}::uuid AND user_id = #{userId}::uuid)")
    boolean sessionOwned(@Param("userId") UUID userId, @Param("sessionId") UUID sessionId);

    @Select("""
            SELECT EXISTS(SELECT 1 FROM conversation_history
              WHERE id = #{messageId} AND user_id = #{userId}::uuid
                AND session_id = #{sessionId}::uuid AND role = 'user')
            """)
    boolean sourceMessageOwned(@Param("userId") UUID userId, @Param("sessionId") UUID sessionId,
                               @Param("messageId") Long messageId);

    @Insert("""
            INSERT INTO assistant_actions
              (id, user_id, kind, prepare_key, state, version, preparation_status, payload, preview,
               target_versions, source_session_id, source_message_id, created_at, updated_at)
            VALUES (#{id}::uuid, #{userId}::uuid, #{kind}, #{prepareKey}, #{state}, #{version},
              #{preparationStatus}, #{payload,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              #{preview,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              #{targetVersions,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              #{sourceSessionId}::uuid, #{sourceMessageId}, #{createdAt}, #{updatedAt})
            ON CONFLICT (user_id, prepare_key) DO NOTHING
            """)
    int insertIfAbsent(ActionProposal proposal);

    @Update("""
            UPDATE assistant_actions SET state = #{p.state}, version = #{p.version},
              preparation_status = #{p.preparationStatus},
              payload = #{p.payload,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              preview = #{p.preview,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              target_versions = #{p.targetVersions,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              request_id = #{p.requestId}, execution_version = #{p.executionVersion},
              result = #{p.result,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              error_code = #{p.errorCode}, updated_at = #{p.updatedAt}
            WHERE id = #{p.id}::uuid AND user_id = #{p.userId}::uuid AND version = #{expectedVersion}
            """)
    int save(@Param("p") ActionProposal proposal, @Param("expectedVersion") int expectedVersion);

    @Update("""
            UPDATE assistant_actions SET
              payload = #{p.payload,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              preview = #{p.preview,typeHandler=org.xianshen.mumirrorb.common.handler.JsonNodeTypeHandler},
              updated_at = NOW()
            WHERE id=#{p.id}::uuid AND user_id=#{p.userId}::uuid AND version=#{version}
              AND state='PENDING' AND preparation_status='READY'
              AND payload#>>'{recordDraft,suggestionStatus}'='PENDING'
            """)
    int saveSuggestions(@Param("p") ActionProposal proposal, @Param("version") int version);

    @Update("""
            UPDATE assistant_actions SET
              payload=jsonb_set(payload,'{recordDraft,suggestionStatus}','"FAILED"'),
              preview=jsonb_set(preview,'{recordDraft,suggestionStatus}','"FAILED"'),
              updated_at=NOW()
            WHERE state='PENDING' AND preparation_status='READY'
              AND payload#>>'{recordDraft,suggestionStatus}'='PENDING'
              AND ((#{actionId}::uuid IS NULL AND updated_at < NOW() - INTERVAL '5 minutes')
                OR (id=#{actionId}::uuid AND user_id=#{userId}::uuid AND version=#{version}))
            """)
    int failSuggestions(@Param("userId") UUID userId, @Param("actionId") UUID actionId, @Param("version") int version);

    @Update("""
            UPDATE assistant_actions SET preparation_status='FAILED', error_code='PREPARATION_FAILED',
              version=version+1, updated_at=NOW()
            WHERE state='PENDING' AND preparation_status='RUNNING'
              AND kind IN ('record.create','record.organize') AND updated_at < NOW() - INTERVAL '5 minutes'
            """)
    int expireRecordPreparation();
}
