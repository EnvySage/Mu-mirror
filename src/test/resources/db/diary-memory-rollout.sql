-- Run after V23 on an isolated test database. All fixture changes are rolled back.
\set ON_ERROR_STOP on
BEGIN;
INSERT INTO users(id,username,password_hash) VALUES
  ('00000000-0000-0000-0000-000000091001','diary_fixture_a','test'),
  ('00000000-0000-0000-0000-000000091002','diary_fixture_b','test');
INSERT INTO records(id,user_id,content,source,status,user_reviewed,ai_processing_authorized,memory_state,index_policy_version)
VALUES (91001,'00000000-0000-0000-0000-000000091001','笔记','user','done',true,true,'READY',1);
INSERT INTO chunks(id,user_id,record_id,content,segment,ai_memory_approved)
VALUES (91001,'00000000-0000-0000-0000-000000091001',91001,'旧写法','旧写法',true),
       (91002,'00000000-0000-0000-0000-000000091001',91001,'不要引用','不要引用',false);
INSERT INTO user_terms(id,user_id,term,status,description,origin)
VALUES (91001,'00000000-0000-0000-0000-000000091001','小蓝','confirmed','旧含义','manual');
INSERT INTO chat_sessions(id,user_id) VALUES
  ('10000000-0000-0000-0000-000000091001','00000000-0000-0000-0000-000000091001');
INSERT INTO conversation_history(id,session_id,user_id,role,content,sources) VALUES
  (91001,'10000000-0000-0000-0000-000000091001','00000000-0000-0000-0000-000000091001','user','我喜欢琴',NULL),
  (91002,'10000000-0000-0000-0000-000000091001','00000000-0000-0000-0000-000000091001','assistant','你写过旧写法',
  '[{"record_id":91001,"chunk_id":91001,"quote_start_cp":0,"quote":"旧写法"}]');
INSERT INTO chat_memories(id,user_id,content,kind,source_session_id,source_message_ids,source_date,state,version)
VALUES ('20000000-0000-0000-0000-000000091001','00000000-0000-0000-0000-000000091001','我喜欢琴','preference',
 '10000000-0000-0000-0000-000000091001','[91001]',CURRENT_DATE,'ACTIVE',1);
UPDATE chat_memories SET content='我喜欢钢琴',version=2 WHERE source_session_id='10000000-0000-0000-0000-000000091001';

DO $$
DECLARE
  owner uuid := '00000000-0000-0000-0000-000000091001';
  other uuid := '00000000-0000-0000-0000-000000091002';
  sources jsonb := '{"sourceChunkVersions":[{"chunkId":91001,"version":1}]}';
  changed_count integer;
BEGIN
  BEGIN
    UPDATE user_terms SET description='未经同意的新含义',status='pending' WHERE id=91001;
    RAISE EXCEPTION USING MESSAGE='old writer could change a confirmed term', ERRCODE='XX001';
  EXCEPTION WHEN raise_exception THEN
    IF SQLERRM <> 'confirmed glossary term requires user authorization' THEN RAISE; END IF;
  END;
  IF NOT daily_recap_is_current(sources,owner) OR daily_recap_is_current(sources,other) OR
     daily_recap_is_current('{}',owner) OR NOT EXISTS (SELECT 1 FROM mirror_ai.chat_history WHERE id=91002)
  THEN RAISE EXCEPTION 'valid rehearsal setup was not readable'; END IF;

  PERFORM set_config('mirror.glossary_user_write','on',true);
  UPDATE user_terms SET description='新含义',origin='diary',source_record_id=91001,source_chunk_id=91001,
                        source_content_version=1
  WHERE id=91001 AND user_id=owner AND version=1;
  UPDATE user_terms SET description='迟到的修订' WHERE id=91001 AND user_id=owner AND version=1;
  GET DIAGNOSTICS changed_count = ROW_COUNT;
  IF changed_count<>0 OR (SELECT description FROM mirror_ai.glossary_terms WHERE id=91001)<>'新含义'
     OR NOT EXISTS (SELECT 1 FROM mirror_ai.glossary_term_history WHERE id=91001 AND description='旧含义' AND valid_until IS NOT NULL)
     OR (SELECT count(*) FROM mirror_ai.chat_memory_history WHERE user_id=owner)<>2
  THEN RAISE EXCEPTION 'revision history or version gate failed'; END IF;

  UPDATE chunks SET ai_memory_approved=false WHERE id=91001;
  UPDATE chat_memories SET state='FORGOTTEN',version=3 WHERE user_id=owner;
  IF daily_recap_is_current(sources,owner) OR EXISTS (SELECT 1 FROM mirror_ai.chat_history WHERE id=91002)
      OR EXISTS (SELECT 1 FROM mirror_ai.glossary_terms WHERE id=91001)
      OR EXISTS (SELECT 1 FROM mirror_ai.glossary_term_history WHERE id=91001 AND description='新含义')
      OR EXISTS (SELECT 1 FROM chat_memory_versions WHERE memory_id='20000000-0000-0000-0000-000000091001')
  THEN RAISE EXCEPTION 'withdrawn source or forgotten history remained visible'; END IF;
  UPDATE chunks SET ai_memory_approved=true, segment='更正写法', content_version=2 WHERE id=91001;
  IF daily_recap_is_current(sources,owner) OR EXISTS (SELECT 1 FROM mirror_ai.chat_history WHERE id=91002)
      OR EXISTS (SELECT 1 FROM mirror_ai.glossary_terms WHERE id=91001)
      OR EXISTS (SELECT 1 FROM mirror_ai.glossary_term_history WHERE id=91001 AND description='新含义')
  THEN RAISE EXCEPTION 'reapproved edit resurrected earlier derived content'; END IF;
END $$;
ROLLBACK;
