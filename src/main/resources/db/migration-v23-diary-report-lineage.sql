-- Validate persisted daily summary inputs against the same authorized view used by Graph.
CREATE OR REPLACE FUNCTION daily_recap_is_current(summary_metadata jsonb, owner_id uuid)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT CASE
      WHEN COALESCE(jsonb_typeof(summary_metadata->'sourceChunkVersions'),'') <> 'array' THEN false
      WHEN jsonb_array_length(summary_metadata->'sourceChunkVersions') = 0 THEN false
      ELSE NOT EXISTS (
        SELECT 1
        FROM jsonb_array_elements(summary_metadata->'sourceChunkVersions') AS refs(ref)
        WHERE NOT EXISTS (
          SELECT 1
          FROM mirror_ai.record_chunks AS visible
          JOIN chunks AS c ON c.id=visible.chunk_id AND c.user_id=visible.user_id
          WHERE visible.user_id=owner_id
            AND visible.chunk_id::text=refs.ref->>'chunkId'
            AND c.content_version::text=refs.ref->>'version'
        )
      )
    END;
$$;

-- A prior assistant response with a revoked diary citation cannot reenter context.
CREATE OR REPLACE VIEW mirror_ai.chat_history WITH (security_barrier = true) AS
SELECT h.id,h.user_id,h.session_id,h.role,h.content,h.is_fallback,h.created_at
FROM conversation_history h
JOIN chat_sessions s ON s.id=h.session_id AND s.user_id=h.user_id
WHERE NOT EXISTS (
  SELECT 1 FROM chat_source_exclusions e
  WHERE e.user_id=h.user_id AND e.source_kind='chat_message' AND e.source_id=h.id
)
AND NOT EXISTS (
  SELECT 1
  FROM jsonb_array_elements_text(h.context_source_message_ids) AS source(value)
  JOIN chat_source_exclusions AS e ON e.user_id=h.user_id
     AND e.source_kind='chat_message' AND e.source_id=source.value::bigint
)
AND (h.role <> 'assistant' OR NOT EXISTS (
  SELECT 1 FROM jsonb_array_elements(
    CASE WHEN jsonb_typeof(h.sources)='array' THEN h.sources ELSE '[]'::jsonb END
  ) AS refs(ref)
  WHERE NOT EXISTS (
    SELECT 1 FROM mirror_ai.record_chunks c
    WHERE c.user_id=h.user_id AND c.record_id::text=refs.ref->>'record_id'
      AND COALESCE(refs.ref->>'quote','') <> ''
      AND CASE
        WHEN refs.ref ? 'chunk_id' AND refs.ref ? 'quote_start_cp'
          THEN c.chunk_id::text=refs.ref->>'chunk_id'
          AND CASE WHEN (refs.ref->>'quote_start_cp') ~ '^[0-9]{1,6}$'
                   THEN substr(c.segment,(refs.ref->>'quote_start_cp')::int + 1,
                               char_length(refs.ref->>'quote'))=refs.ref->>'quote'
                   ELSE false END
        WHEN refs.ref ? 'chunk_id' OR refs.ref ? 'quote_start_cp' THEN false
        ELSE starts_with(c.segment,refs.ref->>'quote')
      END
  )
));
