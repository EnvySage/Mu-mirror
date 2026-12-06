-- ============================================================
-- Mu-mirror-B 基准 DDL（设计文档 v2.1 对齐版）
-- 全量新建形态：不含任何 ALTER/DROP 堆叠，从空库一次建齐。
-- 幂等：可重复执行（IF NOT EXISTS）。
--
-- 执行顺序（docker-entrypoint-initdb.d 按文件名字典序）：
--   1. schema.sql        ← 本文件，唯一权威基准（chunks 已并入）
--   2. migration-v2.sql  ← 仅存量旧库迁移用；空库执行为无害空操作
--   3. migration-v3-record-ai-authorization.sql ← 授权字段迁移；空库执行为无害空操作
--   4. migration-v4-mirror-archive-lineage.sql ← 镜子归档/依赖迁移；空库执行为无害空操作
--   5. chunks.sql        ← 已并入本文件，仅存占位说明，无 DDL
-- 对应设计文档：Mu-mirror-B/docs/archive/2026-09-03-system-design-v2.md 第三章、3.4、裁决 #2/#6/#8/#9/#14/#17/#18/#20
-- ============================================================

CREATE EXTENSION IF NOT EXISTS vector;

-- ============================================================
-- 用户表（不变）
-- ============================================================
CREATE TABLE IF NOT EXISTS users (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    username VARCHAR(50) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    growth_axes_configured BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_users_username ON users(username);

-- ============================================================
-- 记录表（v2.1：source 区分用户/系统生成，裁决 #20；segment 列已废除，裁决 #2）
-- ============================================================
CREATE TABLE IF NOT EXISTS records (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    content TEXT NOT NULL,                              -- 原始输入，不可修改
    source VARCHAR(20) DEFAULT 'user',                  -- user=用户输入 / system=系统生成（每日总结，裁决 #17）
    status VARCHAR(20) DEFAULT 'processing',            -- record_only/processing/reviewing/done/failed
    user_reviewed BOOLEAN DEFAULT FALSE,
    ai_processing_authorized BOOLEAN NOT NULL DEFAULT FALSE,
    processing_version INTEGER NOT NULL DEFAULT 0,
    index_policy_version SMALLINT NOT NULL DEFAULT 0
        CONSTRAINT records_index_policy_version_check CHECK (index_policy_version IN (0, 1)),
    created_at TIMESTAMPTZ DEFAULT NOW(),
    updated_at TIMESTAMPTZ DEFAULT NOW(),
    deleted_at TIMESTAMPTZ,                             -- 软删除
    fail_reason TEXT                                    -- 失败原因（仅 failed；前端卡片透出，8.2）
);
CREATE INDEX IF NOT EXISTS idx_records_user_id ON records(user_id);
CREATE INDEX IF NOT EXISTS idx_records_created_at ON records(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_records_status ON records(status);
CREATE INDEX IF NOT EXISTS idx_records_deleted_at ON records(deleted_at);
CREATE INDEX IF NOT EXISTS idx_records_user_not_deleted ON records(user_id, created_at)
    WHERE deleted_at IS NULL;

-- ============================================================
-- 向量块表（v2.0 唯一业务单元：segment + AI 元数据 + 向量）
-- ============================================================
CREATE TABLE IF NOT EXISTS chunks (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    record_id BIGINT NOT NULL REFERENCES records(id),
    content TEXT NOT NULL,              -- 整条记录原文（冗余存储，检索展示用）
    segment TEXT,                       -- 语义片段（embedding 输入文本；唯一真源，裁决 #2）
    metadata JSONB,                     -- AI 元数据（title/summary/contentType/mood/keywords/taskStatus）
    classified_segment TEXT,            -- 生成当前 metadata 时所用的 segment 文本；NULL = 未分类/文本已改
    user_edited BOOLEAN DEFAULT FALSE,  -- 用户是否编辑过（文本或元数据），统计用
    ai_memory_approved BOOLEAN NOT NULL DEFAULT FALSE, -- 用户逐片段确认后才进入后续 AI 记忆
    embedding_enabled BOOLEAN NOT NULL DEFAULT TRUE, -- 独立索引选择；旧调用默认 true
    embedding_status VARCHAR(24) NOT NULL DEFAULT 'not_requested', -- 持久 embedding 工作状态
    content_version BIGINT NOT NULL DEFAULT 1,          -- segment 变化时递增，屏蔽迟到向量
    embedding_error TEXT,                                -- 最近一次向量失败摘要
    todo_approved BOOLEAN NOT NULL DEFAULT FALSE,       -- 待办需另行确认
    vault_item_id BIGINT,               -- 外键在 vault_items 建表后补齐，解决两表循环引用
    embedding vector(1024),             -- BGE-m3，硬约束 1024 维（裁决 #18）
    created_at TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_chunks_user_id ON chunks(user_id);
CREATE INDEX IF NOT EXISTS idx_chunks_record_id ON chunks(record_id);
CREATE INDEX IF NOT EXISTS idx_chunks_vault_item ON chunks(vault_item_id);  -- vault 消化 chunks 溯源/级联清
CREATE INDEX IF NOT EXISTS idx_chunks_embedding ON chunks USING hnsw (embedding vector_cosine_ops);

CREATE TABLE IF NOT EXISTS chunk_embedding_jobs (
    id BIGSERIAL PRIMARY KEY,
    chunk_id BIGINT NOT NULL REFERENCES chunks(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    content_version BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'processing', 'ready', 'failed', 'cancelled')),
    attempts INTEGER NOT NULL DEFAULT 0,
    available_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    lease_until TIMESTAMPTZ,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_jobs_due
    ON chunk_embedding_jobs(status, available_at, id) WHERE status = 'pending';
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_jobs_expired_lease
    ON chunk_embedding_jobs(lease_until, id) WHERE status = 'processing';
CREATE UNIQUE INDEX IF NOT EXISTS uq_chunk_embedding_job_active_version
    ON chunk_embedding_jobs(chunk_id, content_version)
    WHERE status IN ('pending', 'processing');
CREATE INDEX IF NOT EXISTS idx_chunk_embedding_jobs_chunk
    ON chunk_embedding_jobs(chunk_id, created_at DESC);

-- ============================================================
-- 用户配置表（AI 模型配置，每个用户一条）
-- rag_half_life：RAG 时间衰减半衰期（天，7-365），6.4 规划项
-- mirror_lookback：镜子回看深度档位 0-3（rolling-mirror-design.md §2）
-- ============================================================
CREATE TABLE IF NOT EXISTS user_settings (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID UNIQUE NOT NULL REFERENCES users(id),
    ai_provider VARCHAR(50),                        -- AI 提供商：openai/zhipu/qwen
    ai_protocol VARCHAR(20) DEFAULT 'anthropic',    -- openai / anthropic
    ai_api_key TEXT,                                -- API Key（AES-256-GCM 加密）
    ai_base_url TEXT,
    ai_model VARCHAR(100),
    embedding_source VARCHAR(20) DEFAULT 'local',   -- local / api
    embedding_base_url TEXT,
    embedding_api_key TEXT,                         -- 加密
    embedding_model VARCHAR(100),
    review_mode VARCHAR(20) DEFAULT 'manual',       -- manual / auto
    rag_half_life INT DEFAULT 30,
    mirror_lookback INT DEFAULT 1,                  -- 回看深度 0=纯继承上月镜子 / 1=上月原文 / 2=近三月原文 / 3=全部原文
    created_at TIMESTAMPTZ DEFAULT NOW(),
    updated_at TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_user_settings_user_id ON user_settings(user_id);

-- ============================================================
-- 画像快照（取代旧 mirror_profiles，6.5）
-- 每用户仅 ~14 份（手动保 2 + 月度保 12）→ 不建向量索引，顺序扫描更快（裁决 #14）
-- period_month：monthly 快照归属月份 yyyy-MM（rolling-mirror-design.md §4-B；幂等判断精确列）
-- ============================================================
CREATE TABLE IF NOT EXISTS profile_snapshots (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    snapshot_type VARCHAR(20) NOT NULL,   -- manual（用户触发）/ monthly（每月1号定时）
    period_month CHAR(7),                 -- monthly 归属月份 yyyy-MM（manual 为 NULL）；历史行按内容/created_at 补值
    mood_analysis TEXT,
    learning_analysis TEXT,
    todo_analysis TEXT,
    rhythm_analysis TEXT,
    user_tags JSONB,                      -- ["技术学习", "夜猫子"]
    overall_summary TEXT,
    embedding vector(1024),               -- 漂移检测用（五维文本按固定顺序拼接后向量化）
    invalidated BOOLEAN NOT NULL DEFAULT FALSE, -- 来源授权变化后不再进入后续AI推断
    version_no INT NOT NULL DEFAULT 1,    -- 同一归属月份的历史版本号
    is_current BOOLEAN NOT NULL DEFAULT TRUE, -- monthly 每月最多一个当前版本；旧版本仍归档
    lineage_tracked BOOLEAN NOT NULL DEFAULT FALSE, -- TRUE 表示已记录生成输入依赖
      archive_discontinuity BOOLEAN NOT NULL DEFAULT FALSE, -- 累计链存在无法重建的历史断点
    invalidated_at TIMESTAMPTZ,            -- 退出后续 AI 上下文的时间
    invalidated_reason VARCHAR(80),        -- 退出上下文的原因
    created_at TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_snapshots_user ON profile_snapshots(user_id, snapshot_type, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_snapshots_period ON profile_snapshots(user_id, snapshot_type, period_month);
DROP INDEX IF EXISTS uq_snapshots_user_period;
-- 同一 (user, monthly, 归属月份) 只允许一个当前版，旧版本保留为只读归档。
CREATE UNIQUE INDEX IF NOT EXISTS uq_snapshots_user_period_current
    ON profile_snapshots(user_id, period_month)
    WHERE snapshot_type = 'monthly' AND period_month IS NOT NULL AND is_current = TRUE;

CREATE TABLE IF NOT EXISTS snapshot_inputs (
    snapshot_id BIGINT NOT NULL REFERENCES profile_snapshots(id) ON DELETE CASCADE,
    input_kind VARCHAR(16) NOT NULL,       -- snapshot / record / chunk
    input_id BIGINT NOT NULL,              -- 不设来源外键，物理清除后保留墓碑
    input_role VARCHAR(24) NOT NULL,        -- parent / stats / todo / learning / lookback / correction_index
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (snapshot_id, input_kind, input_id, input_role)
);
CREATE INDEX IF NOT EXISTS idx_snapshot_inputs_source ON snapshot_inputs(input_kind, input_id, snapshot_id);
COMMENT ON TABLE snapshot_inputs IS '快照实际使用的父快照与原始来源 ID；不存正文，来源删除后保留归档墓碑';

-- ============================================================
-- 会话（6.6；无 last_message_at，统一用 updated_at，裁决 #9）
-- ============================================================
CREATE TABLE IF NOT EXISTS chat_sessions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id),
    title VARCHAR(200),
    created_at TIMESTAMPTZ DEFAULT NOW(),
    updated_at TIMESTAMPTZ DEFAULT NOW()   -- 每次新消息触碰；会话列表按它倒序
);
CREATE INDEX IF NOT EXISTS idx_sessions_user ON chat_sessions(user_id, updated_at DESC);

-- ============================================================
-- 对话历史（sources 落库，裁决 #8：来源追溯是对话模块核心卖点）
-- ============================================================
CREATE TABLE IF NOT EXISTS conversation_history (
    id BIGSERIAL PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES chat_sessions(id) ON DELETE CASCADE,
    user_id UUID NOT NULL REFERENCES users(id),
    role VARCHAR(20) NOT NULL,             -- user / assistant
    content TEXT NOT NULL,
    sources JSONB,                         -- [{record_id, quote, date}]，assistant 消息的来源追溯
    tools_used JSONB,                      -- [{tool, summary}]，assistant 消息用过的工具（历史回放工具轨迹芯片）
    vault_refs JSONB,                      -- [{n, vault_item_id, display_name, ...}]，对话文件卡（历史回放）
    is_fallback BOOLEAN NOT NULL DEFAULT FALSE, -- true=系统兜底文案，不进后续轮次历史上下文（chat-loop-design.md §6.2）
    created_at TIMESTAMPTZ DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_history_session ON conversation_history(session_id, created_at ASC);
CREATE INDEX IF NOT EXISTS idx_history_user ON conversation_history(user_id, created_at DESC);

-- ============================================================
-- user_terms 个人词典（lexicon-design.md v1.0，2026-09-05）
-- 机器猜的 pending 只展示不注入；confirmed 才生效（哲学同审核机制）
-- ============================================================
CREATE TABLE IF NOT EXISTS user_terms (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL,
    term VARCHAR(100) NOT NULL,
    aliases JSONB DEFAULT '[]'::jsonb,     -- ["毕设","那个设计"]
    description TEXT NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'pending',  -- pending/confirmed/dismissed
    query_hit_count INT DEFAULT 0,          -- 用户提问命中（注入优先级）
    content_hit_count INT DEFAULT 0,        -- 入库内容命中（过期沉底）
    last_confirmed_at TIMESTAMPTZ,          -- confirmed 卡片"最后确认于x日"
    last_seen_at TIMESTAMPTZ,               -- 最近语料出现（衰减依据）
    source_chunk_id BIGINT,              -- 外键在 chunks 建表后补齐，解决两表循环引用
    source_record_id BIGINT,                -- 佐证 chunk 所在记录（F 契约：跳记录详情直接用；@agent-DB 已在活库补列）
    created_at TIMESTAMPTZ DEFAULT now(),
    updated_at TIMESTAMPTZ DEFAULT now(),
    CONSTRAINT uq_user_terms UNIQUE (user_id, term)
);
CREATE INDEX IF NOT EXISTS idx_user_terms_user_status ON user_terms(user_id, status);

-- ============================================================
-- vault 用户资产保管 + tool_calls 工具审计（dialogue-enhancement-ideas.md C/E 组，2026-09-05）
-- 存储定稿：Postgres BYTEA 直存（数据主权 100% 收敛），20MB 单文件上限（配置化）
-- 三档消化：文本全消化/图片借用户描述/音视频元数据；SHA-256 去重；硬删除
-- ============================================================
CREATE TABLE IF NOT EXISTS vault_items (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL,
    original_name VARCHAR(255) NOT NULL,     -- 清洗后原文件名（路径穿越防护）
    storage_key VARCHAR(500) NOT NULL,       -- {userId}/{yyyyMM}/{uuid}.ext（VaultStorage 接口抽象参数）
    size_bytes BIGINT NOT NULL,
    mime VARCHAR(100) NOT NULL,              -- magic bytes 校验后的真实 mime
    sha256 VARCHAR(64),                      -- 同用户同内容去重
    payment_receipt BOOLEAN NOT NULL DEFAULT FALSE,
    category VARCHAR(20),                    -- 复用 contentType 枚举
    description VARCHAR(500),                -- 用户一句话提示 / LLM 自动命名（三层渐进）
    digest_status VARCHAR(20) NOT NULL DEFAULT 'pending',
    -- 五态（fix-batch B7，§3.3b 确认门禁）：pending（排队）→ extracted（提取完待确认）
    --   → confirmed（已确认+已 embed，进检索）；skipped（音视频零消化）；failed（消化失败）
    --   旧 done 态迁移见 migration-v2.sql B7 段（文本 done→confirmed / 图片 done→extracted）
    source_chunk_id BIGINT REFERENCES chunks(id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ DEFAULT now(),
    deleted_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_vault_items_user ON vault_items(user_id, deleted_at);
CREATE UNIQUE INDEX IF NOT EXISTS uq_vault_sha ON vault_items(user_id, sha256) WHERE sha256 IS NOT NULL AND deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS vault_blobs (
    vault_item_id BIGINT PRIMARY KEY REFERENCES vault_items(id) ON DELETE CASCADE,
    data BYTEA NOT NULL
);

-- chunks 与 vault_items 双向引用，等两张表都创建后再补外键，保证空库可一次初始化。
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'chunks'::regclass
          AND conname IN ('chunks_vault_item_id_fkey', 'fk_chunks_vault_item')
    ) THEN
        ALTER TABLE chunks
            ADD CONSTRAINT fk_chunks_vault_item
            FOREIGN KEY (vault_item_id) REFERENCES vault_items(id) ON DELETE CASCADE;
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'vault_items'::regclass
          AND conname IN ('vault_items_source_chunk_id_fkey', 'fk_vault_items_source_chunk')
    ) THEN
        ALTER TABLE vault_items
            ADD CONSTRAINT fk_vault_items_source_chunk
            FOREIGN KEY (source_chunk_id) REFERENCES chunks(id) ON DELETE SET NULL;
    END IF;
END
$$;

-- toolcalling 审计（论文素材：工具使用频率/成功率/延迟分布）
CREATE TABLE IF NOT EXISTS tool_calls (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL,
    session_id UUID,
    tool VARCHAR(50) NOT NULL,
    args JSONB DEFAULT '{}'::jsonb,
    result_summary VARCHAR(500),
    success BOOLEAN NOT NULL DEFAULT true,
    latency_ms INT,
    created_at TIMESTAMPTZ DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_tool_calls_user ON tool_calls(user_id, created_at);

-- ============================================================
-- 待办登记表（todo-registry-design.md §2，2026-09-09）
-- 跨日记待办状态跟踪：新日记提及旧待办 → LLM 判别 → 建议更新 → 用户裁决。
-- 真源唯一（裁决 #33）：chunk.metadata.taskStatus 保持唯一真源，registry.current_status 是索引（物化）；
-- 关联是用户背书的产物：origin=登记时原始片段，evidence=确认建议时才落（机器猜的不落库，裁决 #22 一脉）。
-- ============================================================
CREATE TABLE IF NOT EXISTS todo_registry (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title VARCHAR(200) NOT NULL,
    origin_kind VARCHAR(16) NOT NULL DEFAULT 'record' CHECK (origin_kind IN ('record', 'direct')),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    notes TEXT,
    due_at TIMESTAMPTZ,
    current_status VARCHAR(20) NOT NULL DEFAULT 'not_started',  -- not_started/in_progress/completed
    source_chunk_id BIGINT REFERENCES chunks(id) ON DELETE SET NULL,  -- 原始待办片段；被删→orphan 关闭
    created_at TIMESTAMPTZ DEFAULT now(),
    updated_at TIMESTAMPTZ DEFAULT now(),
    closed_at TIMESTAMPTZ,                    -- completed 时刻（追溯）
    deleted_at TIMESTAMPTZ,                    -- registry is authoritative; sources remain read only
    CONSTRAINT todo_registry_direct_source_check
        CHECK (origin_kind != 'direct' OR source_chunk_id IS NULL)
);
CREATE INDEX IF NOT EXISTS idx_todo_reg_user ON todo_registry(user_id, current_status);
-- 活行部分索引：查询口径一律 deleted_at IS NULL，命中该索引避免全表筛
CREATE INDEX IF NOT EXISTS idx_todo_reg_user_active
    ON todo_registry(user_id, current_status) WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS todo_registry_links (
    id BIGSERIAL PRIMARY KEY,
    todo_id BIGINT NOT NULL REFERENCES todo_registry(id) ON DELETE CASCADE,
    chunk_id BIGINT NOT NULL REFERENCES chunks(id) ON DELETE CASCADE,
    relation VARCHAR(10) NOT NULL,            -- origin / evidence
    created_at TIMESTAMPTZ DEFAULT now(),
    UNIQUE(todo_id, chunk_id)
);

CREATE TABLE IF NOT EXISTS todo_suggestions (
    id BIGSERIAL PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    todo_id BIGINT NOT NULL REFERENCES todo_registry(id) ON DELETE CASCADE,
    evidence_chunk_id BIGINT NOT NULL REFERENCES chunks(id) ON DELETE CASCADE,  -- 触发建议的新日记片段
    suggested_status VARCHAR(20) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'pending',  -- pending/confirmed/dismissed
    created_at TIMESTAMPTZ DEFAULT now(),
    resolved_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_todo_sug_user ON todo_suggestions(user_id, status);

-- ============================================================
-- Assistant growth redesign final shape (v6-v10).
-- Kept in migration order so an empty database starts at the same catalog
-- shape as an existing database upgraded through migration-v10.
-- These statements are intentionally idempotent with the corresponding
-- migration files; the migration files remain the upgrade path for old DBs.
-- ============================================================


-- Begin migration-v6-assistant-actions.sql (fresh-install final schema parity).
-- Persistent assistant proposals only. No business data backfill and no model calls.
-- UNIQUE(user_id, prepare_key) survives cancellation; never delete a key to retry a model call.
CREATE TABLE IF NOT EXISTS assistant_actions (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    kind VARCHAR(100) NOT NULL,
    prepare_key VARCHAR(240) NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING', 'EXECUTING', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'STALE')),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version > 0),
    preparation_status VARCHAR(24) NOT NULL DEFAULT 'READY'
        CHECK (preparation_status IN ('RUNNING', 'READY', 'FAILED')),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    preview JSONB NOT NULL CHECK (jsonb_typeof(preview) = 'object'),
    target_versions JSONB NOT NULL CHECK (jsonb_typeof(target_versions) = 'object'),
    source_session_id UUID REFERENCES chat_sessions(id) ON DELETE SET NULL,
    source_message_id BIGINT REFERENCES conversation_history(id) ON DELETE SET NULL,
    request_id VARCHAR(240),
    execution_version INTEGER,
    result JSONB,
    error_code VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_assistant_actions_prepare UNIQUE (user_id, prepare_key),
    CONSTRAINT ck_assistant_actions_success CHECK
        (state <> 'SUCCEEDED' OR (result IS NOT NULL AND
            result->>'outcome' IS NOT NULL AND result->>'outcome' IN ('APPLIED', 'SAVED_ONLY_FALLBACK'))),
    CONSTRAINT ck_assistant_actions_execution CHECK
        (state NOT IN ('EXECUTING', 'SUCCEEDED', 'FAILED') OR
            (execution_version IS NOT NULL AND execution_version > 0 AND request_id IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_assistant_actions_session
    ON assistant_actions(user_id, source_session_id, created_at, id);
CREATE INDEX IF NOT EXISTS idx_assistant_actions_state
    ON assistant_actions(user_id, state, updated_at);
CREATE INDEX IF NOT EXISTS idx_assistant_actions_executing
    ON assistant_actions(updated_at, id) WHERE state = 'EXECUTING';

COMMENT ON TABLE assistant_actions IS
    'AI business proposal: only authenticated explicit confirmation may submit; cancelled preparation keys are retained';

-- Confirmation transaction boundary (Spring @Transactional, PostgreSQL READ COMMITTED):
-- 1. SELECT ... WHERE id=:id AND user_id=:authenticatedOwner FOR UPDATE.
-- 2. Check proposal version/READY; handler locks targets in stable order and supplies current versions.
-- 3. Mismatch persists STALE and returns code 409 plus the current card (no domain write).
-- 4. Transition EXECUTING, execute domain SQL/enqueue durable jobs, persist actual result, COMMIT together.
--    A thrown handler/SQL/commit error rolls back all effects; the caller must GET before retrying.
--    Handler adapters must join this transaction; no external effects before commit / REQUIRES_NEW.
-- 5. Duplicate confirms lock the same card and return its durable state, regardless of request_id.
--    request_id is audit metadata, NOT the once-only execution gate.
-- Async recovery query (worker internal, never model-facing):
-- SELECT id, kind, user_id, execution_version, result FROM assistant_actions
-- WHERE state='EXECUTING' ORDER BY updated_at, id;
-- result.jobIds contains handler-specific durable job IDs. Reconcile existing job status, do not execute again.
-- completeAsync(id, execution_version, terminalResult) locks the card and only changes a matching
-- EXECUTING generation. Duplicate/late callbacks cannot overwrite terminal or cancelled state.
-- terminalResult includes state=SUCCEEDED|FAILED (SUCCEEDED default), actual object IDs/effects,
-- outcome=APPLIED|SAVED_ONLY_FALLBACK for success, errorCode for failure.
-- Validate migration, concurrent confirmation, and rollback in an isolated PostgreSQL test DB;
-- Mockito tests alone do not prove the transaction or concurrency contract.


-- Begin migration-v7-todo-direct-operations.sql (fresh-install final schema parity).
-- Registry owns current todo state. Existing NULL-source rows remain record orphans.
-- This migration never updates source chunks or authorizes their use as memory.
ALTER TABLE todo_registry ADD COLUMN IF NOT EXISTS origin_kind VARCHAR(16) NOT NULL DEFAULT 'record';
ALTER TABLE todo_registry ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 1;
ALTER TABLE todo_registry ADD COLUMN IF NOT EXISTS notes TEXT;
ALTER TABLE todo_registry ADD COLUMN IF NOT EXISTS due_at TIMESTAMPTZ;
ALTER TABLE todo_registry ALTER COLUMN title TYPE VARCHAR(200);
DO $$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'todo_registry_origin_kind_check' AND conrelid = 'todo_registry'::regclass) THEN
        ALTER TABLE todo_registry ADD CONSTRAINT todo_registry_origin_kind_check CHECK (origin_kind IN ('record', 'direct'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'todo_registry_version_check' AND conrelid = 'todo_registry'::regclass) THEN
        ALTER TABLE todo_registry ADD CONSTRAINT todo_registry_version_check CHECK (version > 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'todo_registry_direct_source_check' AND conrelid = 'todo_registry'::regclass) THEN
        ALTER TABLE todo_registry ADD CONSTRAINT todo_registry_direct_source_check CHECK (origin_kind != 'direct' OR source_chunk_id IS NULL);
    END IF;
END $$;
CREATE INDEX IF NOT EXISTS idx_todo_registry_active_owner ON todo_registry(user_id, created_at DESC, id DESC) WHERE deleted_at IS NULL;
-- All domain updates/deletes use owner + version + deleted_at predicates and increment version.
-- Run only in a provisioned isolated database until the application migration is approved.


-- Begin migration-v8-record-memory-state.sql (fresh-install final schema parity).
-- Assistant record preference and the record memory lifecycle.
-- Existing users remain ONLY_SAVE; preference changes apply to future records only.
ALTER TABLE user_settings
    ADD COLUMN IF NOT EXISTS default_record_mode VARCHAR(20) NOT NULL DEFAULT 'ONLY_SAVE';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'user_settings_default_record_mode_check'
    ) THEN
        ALTER TABLE user_settings
            ADD CONSTRAINT user_settings_default_record_mode_check
            CHECK (default_record_mode IN ('ONLY_SAVE', 'AI_ASSISTED'));
    END IF;
END $$;

ALTER TABLE records
    ADD COLUMN IF NOT EXISTS memory_state VARCHAR(16) NOT NULL DEFAULT 'NONE',
    ADD COLUMN IF NOT EXISTS memory_action_id UUID,
    ADD COLUMN IF NOT EXISTS memory_action_execution_version INTEGER,
    ADD COLUMN IF NOT EXISTS memory_failure_reason TEXT,
    ADD COLUMN IF NOT EXISTS correction_of_record_id BIGINT;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'records_correction_of_record_id_fkey') THEN
        ALTER TABLE records ADD CONSTRAINT records_correction_of_record_id_fkey
            FOREIGN KEY (correction_of_record_id) REFERENCES records(id) ON DELETE SET NULL;
    END IF;
END $$;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'records_memory_state_check'
    ) THEN
        ALTER TABLE records ADD CONSTRAINT records_memory_state_check
            CHECK (memory_state IN ('NONE', 'PENDING', 'READY', 'DISABLED'));
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_records_memory_state_user
    ON records(user_id, memory_state, id) WHERE deleted_at IS NULL;

-- Conservative metadata-only backfill. READY requires proof that every explicitly
-- approved chunk has a stored vector and is marked ready. No model calls are made.
-- Existing records that cannot be proven complete remain NONE and can be reviewed again.
UPDATE records r
SET memory_state = 'READY'
WHERE r.memory_state = 'NONE'
  AND r.source = 'user'
  AND r.deleted_at IS NULL
  AND r.status = 'done'
  AND r.user_reviewed = TRUE
  AND EXISTS (
      SELECT 1 FROM chunks c
      WHERE c.record_id = r.id AND c.user_id = r.user_id AND c.ai_memory_approved = TRUE
  )
  AND NOT EXISTS (
      SELECT 1 FROM chunks c
      WHERE c.record_id = r.id AND c.user_id = r.user_id AND c.ai_memory_approved = TRUE
        AND (c.embedding IS NULL OR c.embedding_status <> 'ready')
  );

COMMENT ON COLUMN records.memory_state IS
    'Record-level AI gate: READY; version 0 additionally requires every approved vector ready, version 1 requires confirmed authorization';

CREATE OR REPLACE FUNCTION record_memory_is_complete(target_record_id BIGINT)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
AS $$
    SELECT EXISTS (
        SELECT 1 FROM records r
        WHERE r.id = target_record_id AND r.source = 'user' AND r.deleted_at IS NULL
          AND r.memory_state = 'READY'
          AND EXISTS (SELECT 1 FROM chunks c WHERE c.record_id = r.id AND c.user_id = r.user_id
                      AND c.ai_memory_approved = TRUE)
          AND NOT EXISTS (SELECT 1 FROM chunks c WHERE c.record_id = r.id AND c.user_id = r.user_id
                          AND c.ai_memory_approved = TRUE
                          AND (c.embedding IS NULL OR c.embedding_status <> 'ready'))
    );
$$;


COMMENT ON COLUMN records.index_policy_version IS
    'Server-owned index policy: 0=legacy complete-vector gate, 1=reviewed authorized content readable independently of vectors';
COMMENT ON COLUMN chunks.embedding_enabled IS
    'Whether this chunk is eligible for vector indexing; independent of ai_memory_approved; missing legacy choice defaults true';

CREATE OR REPLACE FUNCTION record_ai_is_readable(target_record_id BIGINT)
RETURNS BOOLEAN
LANGUAGE SQL
STABLE
AS $$
    SELECT EXISTS (
        SELECT 1 FROM records r
        WHERE r.id = target_record_id
          AND (
              (r.index_policy_version = 0 AND record_memory_is_complete(r.id))
              OR
              (r.index_policy_version = 1
               AND r.source = 'user' AND r.deleted_at IS NULL AND r.status = 'done'
               AND r.user_reviewed = TRUE AND r.ai_processing_authorized = TRUE
               AND r.memory_state = 'READY'
               AND EXISTS (
                   SELECT 1 FROM chunks c
                   WHERE c.record_id = r.id AND c.user_id = r.user_id
                     AND c.ai_memory_approved = TRUE
                     AND c.segment IS NOT NULL AND btrim(c.segment) <> ''
               ))
          )
    );
$$;

-- Begin migration-v9-growth.sql (fresh-install final schema parity).
CREATE TABLE IF NOT EXISTS growth_axes (
 user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 dimension_id VARCHAR(40) NOT NULL, name VARCHAR(80) NOT NULL, description TEXT NOT NULL DEFAULT '',
 definition_version BIGINT NOT NULL DEFAULT 1, updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id, dimension_id), CHECK(definition_version > 0)
);
ALTER TABLE records ADD COLUMN IF NOT EXISTS growth_suggestions TEXT NOT NULL DEFAULT '[]',
 ADD COLUMN IF NOT EXISTS growth_axes_version BIGINT NOT NULL DEFAULT 0;
CREATE TABLE IF NOT EXISTS growth_entries (
 id BIGSERIAL PRIMARY KEY, user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 dimension_id VARCHAR(40) NOT NULL, points INTEGER NOT NULL CHECK(points BETWEEN 0 AND 100),
 reason TEXT NOT NULL, definition_version BIGINT NOT NULL, source_type VARCHAR(20) NOT NULL,
 source_record_id BIGINT REFERENCES records(id) ON DELETE CASCADE, action_id UUID, correction_of BIGINT REFERENCES growth_entries(id),
 version BIGINT NOT NULL DEFAULT 1, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 CONSTRAINT growth_entry_source_check CHECK(source_type IN ('record','manual')),
 CONSTRAINT growth_entry_manual_record_check CHECK((source_type='manual' AND source_record_id IS NULL) OR (source_type='record' AND source_record_id IS NOT NULL))
);
CREATE TABLE IF NOT EXISTS growth_axis_history (
 user_id UUID NOT NULL, dimension_id VARCHAR(40) NOT NULL, definition_version BIGINT NOT NULL,
 name VARCHAR(80) NOT NULL, description TEXT NOT NULL, captured_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 PRIMARY KEY(user_id, dimension_id, definition_version)
);
CREATE TABLE IF NOT EXISTS growth_entry_history (
 id BIGSERIAL PRIMARY KEY, entry_id BIGINT NOT NULL, user_id UUID NOT NULL, dimension_id VARCHAR(40) NOT NULL,
 points INTEGER NOT NULL, reason TEXT NOT NULL, definition_version BIGINT NOT NULL, entry_version BIGINT NOT NULL,
 replaced_at TIMESTAMPTZ NOT NULL DEFAULT now(), replacement_request_id UUID
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_growth_record_axis ON growth_entries(user_id, source_record_id, dimension_id) WHERE source_record_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_growth_entries_user_recent ON growth_entries(user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_growth_entries_record ON growth_entries(user_id, source_record_id) WHERE source_record_id IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_growth_manual_request ON growth_entries(user_id, action_id) WHERE source_type='manual' AND action_id IS NOT NULL;


-- Begin migration-v10-daily-memory.sql (fresh-install final schema parity).
-- Per-user daily sessions and review-only chat-memory candidates.
-- Legacy sessions intentionally retain NULL day_key/timezone; no history backfill.
-- Existing snapshots remain usable until a forget event conservatively retires unknown chat lineage.
ALTER TABLE profile_snapshots
    ADD COLUMN IF NOT EXISTS chat_lineage_known BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE profile_snapshots ALTER COLUMN chat_lineage_known SET DEFAULT TRUE;
COMMENT ON COLUMN profile_snapshots.chat_lineage_known IS
    'Whether chat-message lineage is complete; migrated snapshots remain unknown until rebuilt';

ALTER TABLE chat_sessions ADD COLUMN IF NOT EXISTS day_key DATE;
ALTER TABLE chat_sessions ADD COLUMN IF NOT EXISTS timezone VARCHAR(64);
CREATE UNIQUE INDEX IF NOT EXISTS uq_chat_sessions_user_day
    ON chat_sessions(user_id, day_key) WHERE day_key IS NOT NULL;

CREATE TABLE IF NOT EXISTS chat_day_summaries (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    source_date DATE NOT NULL,
    source_session_id UUID NOT NULL REFERENCES chat_sessions(id) ON DELETE CASCADE,
    summary TEXT,
    source_hash CHAR(64) NOT NULL,
    state VARCHAR(20) NOT NULL CHECK (state IN ('PROCESSING','READY','FAILED')),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    lease_until TIMESTAMPTZ,
    error_code VARCHAR(100),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, source_date)
);
CREATE INDEX IF NOT EXISTS idx_chat_day_summary_session ON chat_day_summaries(source_session_id);

CREATE TABLE IF NOT EXISTS chat_memories (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    content TEXT NOT NULL,
    kind VARCHAR(30) NOT NULL,
    source_session_id UUID NOT NULL REFERENCES chat_sessions(id) ON DELETE CASCADE,
    source_message_ids JSONB NOT NULL,
    source_date DATE NOT NULL,
    event_date DATE,
    expires_at TIMESTAMPTZ,
    state VARCHAR(20) NOT NULL CHECK (state IN ('ACTIVE','FORGOTTEN')),
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_chat_memories_user_state ON chat_memories(user_id, state, expires_at);

-- Tombstones contain provenance IDs only, never copies of forgotten chat content.
CREATE TABLE IF NOT EXISTS chat_source_exclusions (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    source_kind VARCHAR(24) NOT NULL,
    source_id BIGINT NOT NULL,
    source_version BIGINT,
    source_fingerprint CHAR(64),
    reason VARCHAR(40) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, source_kind, source_id)
);
CREATE INDEX IF NOT EXISTS idx_chat_source_exclusions_source
    ON chat_source_exclusions(source_kind, source_id);

-- IDs only: assistant turns can depend on older remembered chat sources.
ALTER TABLE conversation_history
    ADD COLUMN IF NOT EXISTS context_source_message_ids JSONB NOT NULL DEFAULT '[]'::jsonb;


-- Begin migration-v11-agent-v2.sql (fresh-install final schema parity).
-- Read-only data boundary for the Python graph_v2 engine.
-- Runs after migration-v10-daily-memory.sql. This is v11 because the growth
-- redesign already owns v4 (mirror archive lineage) through v10.

CREATE SCHEMA IF NOT EXISTS mirror_ai;

CREATE OR REPLACE VIEW mirror_ai.record_chunks WITH (security_barrier = true) AS
SELECT
    c.id AS chunk_id,
    c.record_id,
    c.user_id,
    c.segment,
    c.metadata,
    c.embedding,
    r.created_at,
    c.embedding_enabled,
    c.embedding_status,
    r.index_policy_version
FROM chunks AS c
JOIN records AS r
  ON r.id = c.record_id
 AND r.user_id = c.user_id
WHERE r.source = 'user'
  AND r.status = 'done'
  AND r.deleted_at IS NULL
  AND r.memory_state = 'READY'
  AND (
      (r.index_policy_version = 0 AND NOT EXISTS (
          SELECT 1 FROM chunks AS incomplete
          WHERE incomplete.record_id = r.id
            AND incomplete.user_id = r.user_id
            AND incomplete.ai_memory_approved = TRUE
            AND (incomplete.embedding IS NULL OR incomplete.embedding_status <> 'ready')
      ))
      OR
      (r.index_policy_version = 1
       AND r.user_reviewed = TRUE AND r.ai_processing_authorized = TRUE)
  )
  AND c.ai_memory_approved = TRUE
  AND c.segment IS NOT NULL
  AND btrim(c.segment) <> '';

CREATE OR REPLACE VIEW mirror_ai.glossary_terms WITH (security_barrier = true) AS
SELECT
    id,
    user_id,
    term,
    aliases,
    description,
    query_hit_count,
    last_confirmed_at
FROM user_terms
WHERE status = 'confirmed';

CREATE OR REPLACE VIEW mirror_ai.chat_history WITH (security_barrier = true) AS
SELECT
    h.id,
    h.user_id,
    h.session_id,
    h.role,
    h.content,
    h.is_fallback,
    h.created_at
FROM conversation_history AS h
JOIN chat_sessions AS s
  ON s.id = h.session_id
 AND s.user_id = h.user_id
WHERE NOT EXISTS (
    SELECT 1
    FROM chat_source_exclusions AS x
    WHERE x.user_id = h.user_id
      AND x.source_kind = 'chat_message'
      AND x.source_id = h.id
)
AND NOT EXISTS (
    SELECT 1
    FROM jsonb_array_elements_text(h.context_source_message_ids) AS source(value)
    JOIN chat_source_exclusions AS x
      ON x.user_id = h.user_id
     AND x.source_kind = 'chat_message'
     AND x.source_id = source.value::bigint
);

CREATE OR REPLACE VIEW mirror_ai.profiles WITH (security_barrier = true) AS
SELECT
    id,
    user_id,
    snapshot_type,
    period_month,
    mood_analysis,
    learning_analysis,
    todo_analysis,
    rhythm_analysis,
    user_tags,
    overall_summary,
    embedding,
    created_at
FROM profile_snapshots
WHERE invalidated = FALSE;

CREATE OR REPLACE VIEW mirror_ai.vault_metadata WITH (security_barrier = true) AS
SELECT
    id,
    user_id,
    original_name,
    mime,
    size_bytes,
    category,
    description,
    digest_status,
    created_at
FROM vault_items
WHERE deleted_at IS NULL;

-- Only the selected segment is exposed. In the current Java pipeline,
-- vault chunks store this same segment in chunks.content; keeping the view on
-- the fragment column avoids exposing diary record content through this API.
CREATE OR REPLACE VIEW mirror_ai.vault_content WITH (security_barrier = true) AS
SELECT
    c.id AS chunk_id,
    c.record_id,
    c.vault_item_id,
    c.user_id,
    c.segment,
    c.metadata,
    c.embedding,
    r.created_at
FROM chunks AS c
JOIN vault_items AS v
  ON v.id = c.vault_item_id
 AND v.user_id = c.user_id
JOIN records AS r
  ON r.id = c.record_id
 AND r.user_id = c.user_id
WHERE v.digest_status = 'confirmed'
  AND v.deleted_at IS NULL
  AND r.source = 'vault'
  AND r.deleted_at IS NULL
  AND c.segment IS NOT NULL
  AND btrim(c.segment) <> ''
  AND COALESCE(c.metadata->>'keyChunk', 'false') <> 'true';

CREATE OR REPLACE VIEW mirror_ai.vault_keys WITH (security_barrier = true) AS
SELECT
    c.id AS chunk_id,
    c.record_id,
    c.vault_item_id,
    c.user_id,
    c.segment,
    c.metadata,
    c.embedding,
    r.created_at
FROM chunks AS c
JOIN vault_items AS v
  ON v.id = c.vault_item_id
 AND v.user_id = c.user_id
JOIN records AS r
  ON r.id = c.record_id
 AND r.user_id = c.user_id
WHERE v.digest_status = 'confirmed'
  AND v.deleted_at IS NULL
  AND r.source = 'vault'
  AND r.deleted_at IS NULL
  AND c.segment IS NOT NULL
  AND btrim(c.segment) <> ''
  AND c.metadata->>'keyChunk' = 'true';

CREATE OR REPLACE VIEW mirror_ai.todos WITH (security_barrier = true) AS
SELECT
    t.id,
    t.user_id,
    t.title,
    t.current_status,
    t.source_chunk_id,
    c.record_id,
    r.created_at
FROM todo_registry AS t
JOIN chunks AS c
  ON c.id = t.source_chunk_id
 AND c.user_id = t.user_id
JOIN records AS r
  ON r.id = c.record_id
 AND r.user_id = c.user_id
WHERE t.deleted_at IS NULL
  AND r.source = 'user'
  AND r.status = 'done'
  AND r.deleted_at IS NULL
  AND c.todo_approved = TRUE;

COMMENT ON SCHEMA mirror_ai IS
    'Fixed, read-only projections for the graph_v2 Python service';
COMMENT ON VIEW mirror_ai.record_chunks IS
    'Only complete, user-owned records with every approved embedding ready and separately approved non-empty chunks';
COMMENT ON VIEW mirror_ai.vault_content IS
    'Confirmed live vault body segments for explicit file reads; key chunks are excluded';
COMMENT ON VIEW mirror_ai.vault_keys IS
    'Confirmed live vault key segments for file discovery';
COMMENT ON VIEW mirror_ai.todos IS
    'Todos with independent todo_approved authorization; memory authorization is not required';

-- Java-owned request/run lifecycle. session_id deliberately has no FK so deleting
-- a chat can retain the short-lived idempotency tombstone without restoring text.
CREATE TABLE IF NOT EXISTS agent_runs (
    run_id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id),
    session_id UUID NOT NULL,
    client_request_id UUID NOT NULL,
    request_hash CHAR(64) NOT NULL,
    engine VARCHAR(16) NOT NULL CHECK (engine IN ('legacy', 'graph_v2')),
    mode VARCHAR(12) NOT NULL DEFAULT 'live' CHECK (mode IN ('live', 'shadow')),
    parent_run_id UUID REFERENCES agent_runs(run_id) ON DELETE SET NULL,
    question_hash CHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL CHECK (status IN (
        'running', 'cancel_requested', 'completed', 'failed', 'cancelled', 'abandoned'
    )),
    outcome VARCHAR(32),
    user_message_id BIGINT REFERENCES conversation_history(id) ON DELETE SET NULL,
    assistant_message_id BIGINT REFERENCES conversation_history(id) ON DELETE SET NULL,
    started_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    finished_at TIMESTAMPTZ,
    lease_expires_at TIMESTAMPTZ NOT NULL,
    stop_reason VARCHAR(64),
    error_code VARCHAR(64),
    plan_rounds INTEGER NOT NULL DEFAULT 0 CHECK (plan_rounds >= 0),
    tool_call_count INTEGER NOT NULL DEFAULT 0 CHECK (tool_call_count >= 0),
    last_event_seq BIGINT NOT NULL DEFAULT 0 CHECK (last_event_seq >= 0),
    glossary_hits_applied BOOLEAN NOT NULL DEFAULT FALSE,
    metrics JSONB NOT NULL DEFAULT '{}'::jsonb
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_runs_user_request
    ON agent_runs(user_id, client_request_id);
CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_runs_active_live_session
    ON agent_runs(session_id)
    WHERE mode = 'live' AND status IN ('running', 'cancel_requested');
CREATE INDEX IF NOT EXISTS idx_agent_runs_lease
    ON agent_runs(lease_expires_at)
    WHERE status IN ('running', 'cancel_requested');
CREATE INDEX IF NOT EXISTS idx_agent_runs_retention
    ON agent_runs(finished_at)
    WHERE finished_at IS NOT NULL;

ALTER TABLE conversation_history
    ADD COLUMN IF NOT EXISTS run_id UUID REFERENCES agent_runs(run_id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS created_records JSONB NOT NULL DEFAULT '[]'::jsonb;
CREATE UNIQUE INDEX IF NOT EXISTS uq_history_run_role
    ON conversation_history(run_id, role)
    WHERE run_id IS NOT NULL;

ALTER TABLE tool_calls
    ADD COLUMN IF NOT EXISTS run_id UUID REFERENCES agent_runs(run_id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS call_id VARCHAR(64),
    ADD COLUMN IF NOT EXISTS engine VARCHAR(16),
    ADD COLUMN IF NOT EXISTS code VARCHAR(64);
CREATE UNIQUE INDEX IF NOT EXISTS uq_tool_calls_run_call
    ON tool_calls(run_id, call_id)
    WHERE run_id IS NOT NULL AND call_id IS NOT NULL;

-- Successful create_record receipts survive record deletion and are retained with the run.
CREATE TABLE IF NOT EXISTS agent_command_receipts (
    user_id UUID NOT NULL REFERENCES users(id),
    call_id UUID NOT NULL,
    run_id UUID NOT NULL REFERENCES agent_runs(run_id),
    command_name VARCHAR(32) NOT NULL CHECK (command_name = 'create_record'),
    request_hash CHAR(64) NOT NULL,
    result_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, call_id)
);
CREATE INDEX IF NOT EXISTS idx_agent_command_receipts_run
    ON agent_command_receipts(run_id, created_at);


-- Tarot v2 fresh-install schema. Existing installations use migration-v12 and migration-v14.
CREATE TABLE IF NOT EXISTS tarot_daily_draw (
 id UUID PRIMARY KEY, user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 draw_date DATE NOT NULL, card_id TEXT NOT NULL, catalog_version TEXT NOT NULL,
 client_request_id UUID NOT NULL, created_at TIMESTAMPTZ NOT NULL,
 orientation TEXT NOT NULL DEFAULT 'upright' CHECK (orientation IN ('upright','reversed')),
 UNIQUE(user_id,draw_date), UNIQUE(user_id,client_request_id), UNIQUE(user_id,id)
);
CREATE INDEX IF NOT EXISTS tarot_daily_history ON tarot_daily_draw(user_id,created_at DESC,id DESC);
CREATE TABLE IF NOT EXISTS tarot_daily_request (
 user_id UUID NOT NULL, client_request_id UUID NOT NULL, draw_id UUID NOT NULL,
 PRIMARY KEY(user_id,client_request_id),
 FOREIGN KEY(user_id,draw_id) REFERENCES tarot_daily_draw(user_id,id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS tarot_collection (
 user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE, card_id TEXT NOT NULL,
 first_obtained_at TIMESTAMPTZ NOT NULL, daily_draw_count BIGINT NOT NULL CHECK(daily_draw_count>0),
 PRIMARY KEY(user_id,card_id)
);
CREATE TABLE IF NOT EXISTS tarot_preferences (
 user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
 diary_enabled BOOLEAN NOT NULL DEFAULT TRUE, diary_days INTEGER NOT NULL DEFAULT 7 CHECK(diary_days IN(7,30,90)),
 todos_enabled BOOLEAN NOT NULL DEFAULT FALSE, mirror_enabled BOOLEAN NOT NULL DEFAULT FALSE,
 version BIGINT NOT NULL DEFAULT 0, updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS tarot_reading (
 id UUID PRIMARY KEY, user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 card_id TEXT NOT NULL, catalog_version TEXT NOT NULL, client_request_id UUID NOT NULL,
 created_at TIMESTAMPTZ NOT NULL, latest_analysis_id UUID,
 orientation TEXT NOT NULL DEFAULT 'upright' CHECK (orientation IN ('upright','reversed')),
 UNIQUE(user_id,client_request_id), UNIQUE(user_id,id)
);
CREATE INDEX IF NOT EXISTS tarot_reading_latest ON tarot_reading(user_id,created_at DESC,id DESC);
CREATE TABLE IF NOT EXISTS tarot_analysis (
 id UUID PRIMARY KEY, user_id UUID NOT NULL, reading_id UUID NOT NULL, client_request_id UUID NOT NULL,
 payload_hash TEXT NOT NULL, question TEXT NOT NULL, options JSONB NOT NULL,
 status TEXT NOT NULL CHECK(status IN('pending','running','completed','failed','stale')),
 text TEXT, source_refs JSONB NOT NULL DEFAULT '[]', notices JSONB NOT NULL DEFAULT '[]', error_code TEXT,
 created_at TIMESTAMPTZ NOT NULL DEFAULT now(), started_at TIMESTAMPTZ, completed_at TIMESTAMPTZ, expires_at TIMESTAMPTZ NOT NULL,
 UNIQUE(user_id,client_request_id), UNIQUE(user_id,id),
 FOREIGN KEY(user_id,reading_id) REFERENCES tarot_reading(user_id,id) ON DELETE CASCADE
);
CREATE UNIQUE INDEX IF NOT EXISTS tarot_analysis_one_running ON tarot_analysis(reading_id) WHERE status IN('pending','running');
CREATE INDEX IF NOT EXISTS tarot_analysis_versions ON tarot_analysis(user_id,reading_id,created_at DESC,id DESC);
CREATE TABLE IF NOT EXISTS tarot_chat_state (
 user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 session_id UUID NOT NULL REFERENCES chat_sessions(id) ON DELETE CASCADE,
 suppressed BOOLEAN NOT NULL DEFAULT FALSE, last_offered_date DATE, last_offered_run_id UUID,
 PRIMARY KEY(user_id,session_id)
);

-- Model connection profiles (v15 fresh-install schema)
-- Persist named LLM connections while retaining user_settings as the effective runtime config.
-- Apply after v14. Existing settings are lazily imported without changing any effective LLM fields.
CREATE TABLE IF NOT EXISTS user_model_profiles (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name VARCHAR(80) NOT NULL,
    ai_provider VARCHAR(50) NOT NULL,
    ai_protocol VARCHAR(20) NOT NULL CHECK (ai_protocol IN ('openai', 'anthropic')),
    ai_base_url TEXT,
    ai_model VARCHAR(100) NOT NULL,
    ai_api_key TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (user_id, id)
);
CREATE INDEX IF NOT EXISTS idx_user_model_profiles_user_id ON user_model_profiles(user_id);
ALTER TABLE user_settings ADD COLUMN IF NOT EXISTS active_model_profile_id UUID;
DO $$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'user_settings_active_model_profile_fk'
        AND conrelid = 'user_settings'::regclass) THEN
        ALTER TABLE user_settings ADD CONSTRAINT user_settings_active_model_profile_fk
            FOREIGN KEY (user_id, active_model_profile_id) REFERENCES user_model_profiles(user_id, id);
    END IF;
END $$;

-- BEGIN GENERATED ACHIEVEMENTS V16
-- Apply after v15. Repeatable; definitions are loaded by the application catalog.
CREATE TABLE IF NOT EXISTS achievement_definition (
 code TEXT PRIMARY KEY, definition JSONB NOT NULL, rule_version INTEGER NOT NULL CHECK(rule_version>0),
 enabled BOOLEAN NOT NULL DEFAULT TRUE, updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS achievement_event (
 id BIGSERIAL PRIMARY KEY, user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 event_key TEXT NOT NULL UNIQUE, kind TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 processed_at TIMESTAMPTZ, attempts INTEGER NOT NULL DEFAULT 0,
 available_at TIMESTAMPTZ NOT NULL DEFAULT now(), last_error TEXT
);
CREATE INDEX IF NOT EXISTS achievement_event_due ON achievement_event(available_at,id) WHERE processed_at IS NULL;
CREATE TABLE IF NOT EXISTS user_activity_fact (
 user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE, kind TEXT NOT NULL, subject_key TEXT NOT NULL,
 occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(), PRIMARY KEY(user_id,kind,subject_key)
);
CREATE TABLE IF NOT EXISTS user_achievement (
 user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 code TEXT NOT NULL REFERENCES achievement_definition(code), rule_version INTEGER NOT NULL,
 unlocked_at TIMESTAMPTZ NOT NULL DEFAULT now(), acknowledged_at TIMESTAMPTZ,
 PRIMARY KEY(user_id,code)
);
CREATE INDEX IF NOT EXISTS user_achievement_pending ON user_achievement(user_id,unlocked_at,code) WHERE acknowledged_at IS NULL;
CREATE TABLE IF NOT EXISTS user_achievement_showcase (
 user_id UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
 capacity INTEGER NOT NULL DEFAULT 8 CHECK(capacity IN(8,10)), codes JSONB NOT NULL DEFAULT '[]',
 version BIGINT NOT NULL DEFAULT 0, updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
 CHECK(jsonb_typeof(codes)='array' AND jsonb_array_length(codes)<=capacity)
);
ALTER TABLE agent_runs ADD COLUMN IF NOT EXISTS achievement_model_profile_id UUID;

-- A profile revision is an opaque identity. No credentials or content enter facts.
CREATE OR REPLACE FUNCTION achievement_profile_key(p UUID) RETURNS TEXT LANGUAGE SQL STABLE AS $$
 SELECT id::text || ':' || extract(epoch from updated_at)::text FROM user_model_profiles WHERE id=p
$$;

CREATE OR REPLACE FUNCTION achievement_fact_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO achievement_event(user_id,event_key,kind)
 VALUES(NEW.user_id,'fact:'||NEW.user_id||':'||NEW.kind||':'||NEW.subject_key,'activity.changed')
 ON CONFLICT(event_key) DO NOTHING;
 RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS achievement_fact_changed ON user_activity_fact;
CREATE TRIGGER achievement_fact_changed AFTER INSERT ON user_activity_fact
 FOR EACH ROW EXECUTE FUNCTION achievement_fact_change();

CREATE OR REPLACE FUNCTION achievement_capture_model() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 SELECT active_model_profile_id INTO NEW.achievement_model_profile_id FROM user_settings WHERE user_id=NEW.user_id;
 RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS achievement_run_model ON agent_runs;
CREATE TRIGGER achievement_run_model BEFORE INSERT ON agent_runs FOR EACH ROW EXECUTE FUNCTION achievement_capture_model();

CREATE OR REPLACE FUNCTION achievement_domain_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
 row_data JSONB; prior JSONB; owner UUID; subject TEXT; profile_key TEXT;
BEGIN
 row_data := CASE WHEN TG_OP='DELETE' THEN to_jsonb(OLD) ELSE to_jsonb(NEW) END;
 prior := CASE WHEN TG_OP='UPDATE' THEN to_jsonb(OLD) ELSE '{}'::jsonb END;
 owner := (row_data->>'user_id')::uuid;
 IF NOT EXISTS(SELECT 1 FROM users WHERE id=owner) THEN RETURN NULL; END IF;
 subject := coalesce(row_data->>'id',row_data->>'run_id',row_data->>'dimension_id',owner::text);
 INSERT INTO achievement_event(user_id,event_key,kind)
 VALUES(owner,TG_TABLE_NAME||':'||owner||':'||subject||':'||txid_current(),TG_TABLE_NAME||'.changed')
 ON CONFLICT(event_key) DO NOTHING;
 IF TG_OP='DELETE' THEN RETURN NULL; END IF;
 IF TG_TABLE_NAME='agent_runs' AND row_data->>'mode'='live'
    AND row_data->>'status'='completed' AND prior->>'status' IS DISTINCT FROM 'completed'
    AND EXISTS(SELECT 1 FROM conversation_history WHERE id=(row_data->>'assistant_message_id')::bigint
      AND user_id=owner AND NOT is_fallback AND btrim(content)<>'') THEN
   INSERT INTO user_activity_fact(user_id,kind,subject_key,occurred_at)
   VALUES(owner,'chat.completed',subject,coalesce((row_data->>'finished_at')::timestamptz,now()))
   ON CONFLICT DO NOTHING;
   IF row_data->>'achievement_model_profile_id' IS NOT NULL THEN
     INSERT INTO user_activity_fact(user_id,kind,subject_key)
     VALUES(owner,'chat.model_used',row_data->>'achievement_model_profile_id') ON CONFLICT DO NOTHING;
   END IF;
   IF coalesce((row_data->>'glossary_hits_applied')::boolean,false)
      OR EXISTS(SELECT 1 FROM user_activity_fact WHERE user_id=owner AND kind='glossary.matched' AND subject_key=subject) THEN
     INSERT INTO user_activity_fact(user_id,kind,subject_key) VALUES(owner,'glossary.used',subject) ON CONFLICT DO NOTHING;
   END IF;
 ELSIF TG_TABLE_NAME='todo_registry' AND row_data->>'current_status'='completed'
   AND row_data->>'deleted_at' IS NULL AND (row_data->>'origin_kind'='direct' OR row_data->>'source_chunk_id' IS NOT NULL) THEN
   INSERT INTO user_activity_fact(user_id,kind,subject_key) VALUES(owner,'todo.completed',subject) ON CONFLICT DO NOTHING;
 ELSIF TG_TABLE_NAME='growth_axes' AND TG_OP='UPDATE'
   AND (row_data->>'name' IS DISTINCT FROM prior->>'name' OR row_data->>'description' IS DISTINCT FROM prior->>'description') THEN
   INSERT INTO user_activity_fact(user_id,kind,subject_key) VALUES(owner,'growth.customized',subject) ON CONFLICT DO NOTHING;
 ELSIF TG_TABLE_NAME='user_settings' AND row_data->>'active_model_profile_id' IS NOT NULL THEN
   SELECT achievement_profile_key(p.id) INTO profile_key FROM user_model_profiles p
   WHERE p.id=(row_data->>'active_model_profile_id')::uuid AND p.user_id=owner
     AND p.ai_provider=row_data->>'ai_provider' AND p.ai_protocol=row_data->>'ai_protocol'
     AND p.ai_model=row_data->>'ai_model' AND p.ai_api_key=row_data->>'ai_api_key'
     AND coalesce(p.ai_base_url,'')=coalesce(row_data->>'ai_base_url','');
   IF profile_key IS NOT NULL THEN
     INSERT INTO user_activity_fact(user_id,kind,subject_key) VALUES(owner,'model.activated',profile_key) ON CONFLICT DO NOTHING;
   END IF;
 END IF;
 RETURN NULL;
END $$;
DO $$
DECLARE relation TEXT;
BEGIN
 FOREACH relation IN ARRAY ARRAY['records','chunks','agent_runs','user_settings','user_model_profiles',
   'todo_registry','assistant_actions','growth_entries','growth_axes','profile_snapshots',
   'tarot_daily_draw','tarot_collection','vault_items','user_terms']
 LOOP
   EXECUTE format('DROP TRIGGER IF EXISTS achievement_changed ON %I',relation);
   EXECUTE format('CREATE TRIGGER achievement_changed AFTER INSERT OR UPDATE OR DELETE ON %I FOR EACH ROW EXECUTE FUNCTION achievement_domain_change()',relation);
 END LOOP;
END $$;

-- Reconcile users created before this migration. Re-running does not enqueue twice.
INSERT INTO user_activity_fact(user_id,kind,subject_key,occurred_at)
 SELECT a.user_id,'chat.completed',a.run_id::text,coalesce(a.finished_at,a.started_at)
 FROM agent_runs a JOIN conversation_history h ON h.id=a.assistant_message_id AND h.user_id=a.user_id
 WHERE a.mode='live' AND a.status='completed' AND NOT h.is_fallback AND btrim(h.content)<>''
 ON CONFLICT DO NOTHING;
INSERT INTO user_activity_fact(user_id,kind,subject_key,occurred_at)
 SELECT a.user_id,'glossary.used',a.run_id::text,coalesce(a.finished_at,a.started_at)
 FROM agent_runs a JOIN conversation_history h ON h.id=a.assistant_message_id AND h.user_id=a.user_id
 WHERE a.mode='live' AND a.status='completed' AND a.glossary_hits_applied AND NOT h.is_fallback AND btrim(h.content)<>''
 ON CONFLICT DO NOTHING;
INSERT INTO user_activity_fact(user_id,kind,subject_key,occurred_at)
 SELECT user_id,'todo.completed',id::text,coalesce(closed_at,updated_at,created_at)
 FROM todo_registry WHERE current_status='completed' AND deleted_at IS NULL
 AND (origin_kind='direct' OR source_chunk_id IS NOT NULL) ON CONFLICT DO NOTHING;
INSERT INTO user_activity_fact(user_id,kind,subject_key)
 SELECT user_id,'growth.customized',dimension_id FROM growth_axes WHERE definition_version>1
 ON CONFLICT DO NOTHING;
INSERT INTO achievement_event(user_id,event_key,kind)
 SELECT id,'v16:bootstrap:'||id,'catalog.reconcile' FROM users ON CONFLICT DO NOTHING;
COMMENT ON TABLE achievement_event IS 'Transactional outbox; no diary text, API keys or model prompts';
COMMENT ON TABLE user_activity_fact IS 'Durable deduplicated milestones and validated UI opens; current-state metrics read business tables';
-- END GENERATED ACHIEVEMENTS V16

-- BEGIN GENERATED ACHIEVEMENTS V17
-- Apply after V16. Durable, validated observations and independent plating grants.
ALTER TABLE user_achievement ADD COLUMN IF NOT EXISTS plated_at TIMESTAMPTZ,
 ADD COLUMN IF NOT EXISTS plating_rule_version INTEGER,
 ADD COLUMN IF NOT EXISTS plating_acknowledged_at TIMESTAMPTZ;
CREATE INDEX IF NOT EXISTS user_achievement_plating_pending ON user_achievement(user_id,plated_at,code)
 WHERE plated_at IS NOT NULL AND plating_acknowledged_at IS NULL;
CREATE TABLE IF NOT EXISTS user_achievement_activity (
 id BIGSERIAL PRIMARY KEY, user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
 kind TEXT NOT NULL, subject_id TEXT NOT NULL, related_id TEXT NOT NULL DEFAULT '',
 context_id TEXT NOT NULL DEFAULT '', value TEXT NOT NULL DEFAULT '',
 occurred_at TIMESTAMPTZ NOT NULL DEFAULT now(), day_key DATE NOT NULL,
 UNIQUE(user_id,kind,subject_id,related_id,context_id,value,day_key)
);
CREATE INDEX IF NOT EXISTS achievement_activity_user_kind ON user_achievement_activity(user_id,kind,occurred_at,id);
ALTER TABLE agent_runs ADD COLUMN IF NOT EXISTS achievement_settings JSONB NOT NULL DEFAULT '{}';
ALTER TABLE records ADD COLUMN IF NOT EXISTS achievement_default_mode TEXT;

CREATE OR REPLACE FUNCTION achievement_observe(p_user UUID,p_kind TEXT,p_subject TEXT,
 p_related TEXT DEFAULT '',p_context TEXT DEFAULT '',p_value TEXT DEFAULT '',p_at TIMESTAMPTZ DEFAULT now())
 RETURNS VOID LANGUAGE SQL AS $$
 INSERT INTO user_achievement_activity(user_id,kind,subject_id,related_id,context_id,value,occurred_at,day_key)
 VALUES(p_user,p_kind,p_subject,coalesce(p_related,''),coalesce(p_context,''),coalesce(p_value,''),p_at,
   (p_at AT TIME ZONE 'Asia/Shanghai')::date) ON CONFLICT DO NOTHING
$$;
CREATE OR REPLACE FUNCTION achievement_observation_changed() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO achievement_event(user_id,event_key,kind)
 VALUES(NEW.user_id,'observation:'||NEW.id,'activity.changed') ON CONFLICT DO NOTHING;
 RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS achievement_observed ON user_achievement_activity;
CREATE TRIGGER achievement_observed AFTER INSERT ON user_achievement_activity
 FOR EACH ROW EXECUTE FUNCTION achievement_observation_changed();

-- The configuration identity is a one-way fingerprint, never a copied credential.
CREATE OR REPLACE FUNCTION achievement_connection_key(p_user UUID,p_kind TEXT) RETURNS TEXT LANGUAGE SQL STABLE AS $$
 SELECT CASE p_kind WHEN 'chat' THEN md5(concat_ws(chr(31),ai_provider,ai_protocol,ai_base_url,ai_model,ai_api_key))
 WHEN 'embedding' THEN md5(concat_ws(chr(31),embedding_source,embedding_base_url,embedding_model,embedding_api_key)) END
 FROM user_settings WHERE user_id=p_user
$$;
CREATE OR REPLACE FUNCTION achievement_capture_model() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 SELECT p.id INTO NEW.achievement_model_profile_id FROM user_settings s JOIN user_model_profiles p
  ON p.id=s.active_model_profile_id AND p.user_id=s.user_id
  AND p.ai_provider IS NOT DISTINCT FROM s.ai_provider AND p.ai_protocol IS NOT DISTINCT FROM s.ai_protocol
  AND p.ai_model IS NOT DISTINCT FROM s.ai_model AND p.ai_api_key IS NOT DISTINCT FROM s.ai_api_key
  AND coalesce(p.ai_base_url,'')=coalesce(s.ai_base_url,'') WHERE s.user_id=NEW.user_id;
 SELECT jsonb_build_object('chat',achievement_connection_key(NEW.user_id,'chat'),
  'embedding',achievement_connection_key(NEW.user_id,'embedding'),
  'record',s.default_record_mode,'memory',s.rag_half_life::text,'lookback',s.mirror_lookback::text,
  'chatVerified',EXISTS(SELECT 1 FROM user_achievement_activity a WHERE a.user_id=NEW.user_id
    AND a.kind='connection.verified' AND a.subject_id='chat' AND a.context_id=achievement_connection_key(NEW.user_id,'chat'))
    OR EXISTS(SELECT 1 FROM user_activity_fact f WHERE f.user_id=NEW.user_id AND f.kind='model.verified'
      AND f.subject_key=achievement_profile_key(NEW.achievement_model_profile_id)),
  'embeddingVerified',EXISTS(SELECT 1 FROM user_achievement_activity a WHERE a.user_id=NEW.user_id
    AND a.kind='connection.verified' AND a.subject_id='embedding' AND a.context_id=achievement_connection_key(NEW.user_id,'embedding')))
 INTO NEW.achievement_settings FROM user_settings s WHERE s.user_id=NEW.user_id;
 NEW.achievement_settings:=coalesce(NEW.achievement_settings,'{}');
 RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION achievement_capture_record_mode() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
 SELECT default_record_mode INTO NEW.achievement_default_mode FROM user_settings WHERE user_id=NEW.user_id;
 RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS achievement_record_mode ON records;
CREATE TRIGGER achievement_record_mode BEFORE INSERT ON records FOR EACH ROW EXECUTE FUNCTION achievement_capture_record_mode();

CREATE OR REPLACE FUNCTION achievement_progress_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE r JSONB; old_r JSONB; u UUID; subject TEXT; tag TEXT; message_id BIGINT; session_key TEXT; config JSONB;
 segment JSONB; old_segment JSONB; changed BOOLEAN;
BEGIN
 r:=to_jsonb(NEW); old_r:=CASE WHEN TG_OP='UPDATE' THEN to_jsonb(OLD) ELSE '{}'::jsonb END;
 u:=(r->>'user_id')::uuid;
 IF NOT EXISTS(SELECT 1 FROM users WHERE id=u) THEN RETURN NEW; END IF;
 subject:=coalesce(r->>'id',r->>'run_id',r->>'dimension_id');
 IF TG_TABLE_NAME='records' AND r->>'source'='user' AND r->>'deleted_at' IS NULL THEN
  IF TG_OP='UPDATE' AND old_r->>'status'='record_only'
   AND length(regexp_replace(r->>'content','[[:space:]　]','','g'))
     >length(regexp_replace(old_r->>'content','[[:space:]　]','','g')) THEN
   PERFORM achievement_observe(u,'record.edited',subject);
  END IF;
  IF r->>'status' IN('record_only','done') AND (TG_OP='INSERT' OR old_r->>'status' IS DISTINCT FROM r->>'status')
   AND ((r->>'achievement_default_mode'='ONLY_SAVE' AND r->>'status'='record_only')
    OR (r->>'achievement_default_mode'='AI_ASSISTED' AND r->>'status'='done' AND (r->>'ai_processing_authorized')::boolean)) THEN
   PERFORM achievement_observe(u,'settings.used','record','','',r->>'achievement_default_mode');
  END IF;
 ELSIF TG_TABLE_NAME='chunks' THEN
  IF TG_OP='UPDATE' AND NOT coalesce((old_r->>'ai_memory_approved')::boolean,false)
   AND coalesce((r->>'user_edited')::boolean,false)
   AND (r->>'segment' IS DISTINCT FROM old_r->>'segment' OR r->'metadata' IS DISTINCT FROM old_r->'metadata') THEN
   PERFORM achievement_observe(u,'memory.edited',subject,r->>'record_id');
  END IF;
  IF coalesce((r->>'ai_memory_approved')::boolean,false) AND NOT coalesce((old_r->>'ai_memory_approved')::boolean,false)
   AND EXISTS(SELECT 1 FROM user_achievement_activity a WHERE a.user_id=u AND a.kind='memory.edited'
     AND a.subject_id=subject AND a.related_id=r->>'record_id')
   AND EXISTS(SELECT 1 FROM records WHERE id=(r->>'record_id')::bigint AND user_id=u AND source='user' AND deleted_at IS NULL) THEN
   PERFORM achievement_observe(u,'memory.reviewed',subject,r->>'record_id');
  END IF;
  IF coalesce((r->>'user_edited')::boolean,false) AND (TG_OP='INSERT' OR r->'metadata' IS DISTINCT FROM old_r->'metadata') THEN
   FOR tag IN SELECT jsonb_array_elements_text(CASE
    WHEN jsonb_typeof(r->'metadata'->'userTags')='array' THEN r->'metadata'->'userTags'
    WHEN jsonb_typeof(r->'metadata'->'user_tags')='array' THEN r->'metadata'->'user_tags'
    WHEN jsonb_typeof(r->'metadata'->'tags')='array' THEN r->'metadata'->'tags' ELSE '[]'::jsonb END)
   LOOP
    IF nullif(btrim(tag),'') IS NOT NULL AND NOT coalesce(old_r->'metadata'->'userTags','[]'::jsonb) ? tag
     AND NOT coalesce(old_r->'metadata'->'user_tags','[]'::jsonb) ? tag
     AND NOT coalesce(old_r->'metadata'->'tags','[]'::jsonb) ? tag THEN
     PERFORM achievement_observe(u,'record.tagged',r->>'record_id',tag);
    END IF;
   END LOOP;
  END IF;
 ELSIF TG_TABLE_NAME='assistant_actions' AND TG_OP='UPDATE' AND r->>'state'='PENDING' AND old_r->>'state'='PENDING'
  AND r->>'preparation_status'='READY' AND old_r->>'preparation_status'='READY'
  AND r->>'kind' IN('record.create','record.organize') THEN
  FOR segment IN SELECT jsonb_array_elements(CASE WHEN jsonb_typeof(r->'payload'->'recordDraft'->'segments')='array'
    THEN r->'payload'->'recordDraft'->'segments' ELSE '[]'::jsonb END)
  LOOP
   IF nullif(segment->>'draftId','') IS NULL THEN CONTINUE; END IF;
   SELECT s INTO old_segment FROM jsonb_array_elements(CASE
    WHEN jsonb_typeof(old_r->'payload'->'recordDraft'->'segments')='array' THEN old_r->'payload'->'recordDraft'->'segments'
    ELSE '[]'::jsonb END) s WHERE s->>'draftId'=segment->>'draftId' LIMIT 1;
   IF old_segment IS NULL THEN
    SELECT NOT EXISTS(SELECT 1 FROM jsonb_array_elements(CASE
      WHEN jsonb_typeof(old_r->'payload'->'recordDraft'->'segments')='array' THEN old_r->'payload'->'recordDraft'->'segments'
      ELSE '[]'::jsonb END) s WHERE (s - ARRAY['memoryEnabled','todoEnabled','draftId']::text[])
       IS NOT DISTINCT FROM (segment - ARRAY['memoryEnabled','todoEnabled','draftId']::text[])) INTO changed;
   ELSE
    changed:=(segment - ARRAY['memoryEnabled','todoEnabled','draftId']::text[])
     IS DISTINCT FROM (old_segment - ARRAY['memoryEnabled','todoEnabled','draftId']::text[]);
   END IF;
   IF changed AND nullif(btrim(segment->>'text'),'') IS NOT NULL THEN
    PERFORM achievement_observe(u,'memory.draft_edited',subject,segment->>'draftId');
   END IF;
  END LOOP;
 ELSIF TG_TABLE_NAME='todo_registry' AND r->>'deleted_at' IS NULL THEN
  IF TG_OP='INSERT' AND r->>'origin_kind'='direct' AND nullif(btrim(r->>'notes'),'') IS NOT NULL THEN
   PERFORM achievement_observe(u,'todo.created',subject);
  ELSIF TG_OP='UPDATE' AND (r->>'title' IS DISTINCT FROM old_r->>'title'
   OR r->>'notes' IS DISTINCT FROM old_r->>'notes' OR r->>'current_status' IS DISTINCT FROM old_r->>'current_status'
   OR r->>'due_at' IS DISTINCT FROM old_r->>'due_at') THEN
   PERFORM achievement_observe(u,'todo.edited',subject);
  END IF;
 ELSIF TG_TABLE_NAME='growth_axes' AND TG_OP='UPDATE'
  AND (r->>'name' IS DISTINCT FROM old_r->>'name' OR r->>'description' IS DISTINCT FROM old_r->>'description')
  AND nullif(btrim(r->>'name'),'') IS NOT NULL AND nullif(btrim(r->>'description'),'') IS NOT NULL
  AND NOT EXISTS(SELECT 1 FROM growth_entries WHERE user_id=u AND dimension_id=r->>'dimension_id' AND points>0) THEN
  PERFORM achievement_observe(u,'growth.named',r->>'dimension_id');
 ELSIF TG_TABLE_NAME='growth_entries' AND (r->>'points')::integer>0
  AND (TG_OP='INSERT' OR coalesce((old_r->>'points')::integer,0)<=0) THEN
  PERFORM achievement_observe(u,'growth.scored',subject,r->>'dimension_id','','',
    CASE WHEN TG_OP='INSERT' THEN coalesce((r->>'created_at')::timestamptz,now()) ELSE now() END);
 ELSIF TG_TABLE_NAME='user_settings' AND TG_OP='UPDATE' THEN
  IF r->>'default_record_mode' IS DISTINCT FROM old_r->>'default_record_mode' THEN
   PERFORM achievement_observe(u,'settings.saved','record','','',r->>'default_record_mode'); END IF;
  IF r->>'rag_half_life' IS DISTINCT FROM old_r->>'rag_half_life' THEN
   PERFORM achievement_observe(u,'settings.saved','memory','','',r->>'rag_half_life'); END IF;
  IF r->>'mirror_lookback' IS DISTINCT FROM old_r->>'mirror_lookback' THEN
   PERFORM achievement_observe(u,'settings.saved','lookback','','',r->>'mirror_lookback'); END IF;
 ELSIF TG_TABLE_NAME='agent_runs' AND r->>'mode'='live' AND r->>'status'='completed'
  AND old_r->>'status' IS DISTINCT FROM 'completed' THEN
  message_id:=(r->>'assistant_message_id')::bigint;
  IF EXISTS(SELECT 1 FROM conversation_history h WHERE h.id=message_id AND h.user_id=u AND h.role='assistant'
    AND h.session_id=(r->>'session_id')::uuid AND NOT h.is_fallback AND btrim(h.content)<>'') THEN
   PERFORM achievement_observe(u,'chat.reply_completed',message_id::text,r->>'session_id',
    r->>'achievement_model_profile_id',subject,coalesce((r->>'finished_at')::timestamptz,now()));
   IF r->>'achievement_model_profile_id' IS NOT NULL THEN
    PERFORM achievement_observe(u,'chat.model_completed',subject,r->>'achievement_model_profile_id','','',
     coalesce((r->>'finished_at')::timestamptz,now()));
   END IF;
   IF EXISTS(SELECT 1 FROM conversation_history h CROSS JOIN LATERAL jsonb_array_elements(
     CASE WHEN jsonb_typeof(h.sources)='array' THEN h.sources ELSE '[]'::jsonb END) s
     JOIN records rec ON rec.id::text=coalesce(s->>'record_id',s->>'recordId') AND rec.user_id=u
      AND rec.source='user' AND rec.deleted_at IS NULL WHERE h.id=message_id) THEN
    PERFORM achievement_observe(u,'chat.memory_completed',message_id::text,r->>'session_id',
     r->>'achievement_model_profile_id',subject,coalesce((r->>'finished_at')::timestamptz,now()));
    IF coalesce((r->'achievement_settings'->>'chatVerified')::boolean,false)
      AND coalesce((r->'achievement_settings'->>'embeddingVerified')::boolean,false) THEN
     PERFORM achievement_observe(u,'chat.memory_configured',message_id::text,r->>'session_id',
      r->>'achievement_model_profile_id',subject,coalesce((r->>'finished_at')::timestamptz,now()));
    END IF;
    IF r->'achievement_settings'->>'memory' IS NOT NULL THEN
     PERFORM achievement_observe(u,'settings.used','memory','','',r->'achievement_settings'->>'memory',
      coalesce((r->>'finished_at')::timestamptz,now()));
    END IF;
   END IF;
  END IF;
 END IF;
 RETURN NEW;
END $$;
DO $$ DECLARE relation TEXT;
BEGIN
 FOREACH relation IN ARRAY ARRAY['records','chunks','user_terms','todo_registry','growth_axes','growth_entries','user_settings','agent_runs','assistant_actions'] LOOP
  EXECUTE format('DROP TRIGGER IF EXISTS achievement_progress_changed ON %I',relation);
  EXECUTE format('CREATE TRIGGER achievement_progress_changed AFTER INSERT OR UPDATE ON %I FOR EACH ROW EXECUTE FUNCTION achievement_progress_change()',relation);
 END LOOP;
END $$;

-- Existing successful runs prove references; historical viewing/editing is not inferred.
INSERT INTO user_achievement_activity(user_id,kind,subject_id,related_id,occurred_at,day_key)
 SELECT user_id,'growth.scored',id::text,dimension_id,created_at,(created_at AT TIME ZONE 'Asia/Shanghai')::date
 FROM growth_entries WHERE points>0 ON CONFLICT DO NOTHING;
INSERT INTO user_achievement_activity(user_id,kind,subject_id,related_id,context_id,value,occurred_at,day_key)
 SELECT a.user_id,'chat.reply_completed',a.assistant_message_id::text,a.session_id::text,
 coalesce(a.achievement_model_profile_id::text,''),a.run_id::text,coalesce(a.finished_at,a.started_at),
 (coalesce(a.finished_at,a.started_at) AT TIME ZONE 'Asia/Shanghai')::date
 FROM agent_runs a JOIN conversation_history h ON h.id=a.assistant_message_id AND h.user_id=a.user_id
 WHERE a.mode='live' AND a.status='completed' AND h.role='assistant' AND NOT h.is_fallback AND btrim(h.content)<>''
 ON CONFLICT DO NOTHING;
INSERT INTO user_achievement_activity(user_id,kind,subject_id,related_id,context_id,value,occurred_at,day_key)
 SELECT a.user_id,'chat.memory_completed',a.assistant_message_id::text,a.session_id::text,
 coalesce(a.achievement_model_profile_id::text,''),a.run_id::text,coalesce(a.finished_at,a.started_at),
 (coalesce(a.finished_at,a.started_at) AT TIME ZONE 'Asia/Shanghai')::date
 FROM agent_runs a JOIN conversation_history h ON h.id=a.assistant_message_id AND h.user_id=a.user_id
 WHERE a.mode='live' AND a.status='completed' AND h.role='assistant' AND NOT h.is_fallback AND btrim(h.content)<>''
 AND EXISTS(SELECT 1 FROM jsonb_array_elements(CASE WHEN jsonb_typeof(h.sources)='array' THEN h.sources ELSE '[]'::jsonb END) s
  JOIN records rec ON rec.id::text=coalesce(s->>'record_id',s->>'recordId') AND rec.user_id=a.user_id
   AND rec.source='user' AND rec.deleted_at IS NULL) ON CONFLICT DO NOTHING;
INSERT INTO achievement_event(user_id,event_key,kind)
 SELECT id,'v17:bootstrap:'||id,'catalog.reconcile' FROM users ON CONFLICT DO NOTHING;
COMMENT ON TABLE user_achievement_activity IS 'Validated structured observations; IDs, categories, timestamps only; no diary body, prompts or credentials';
-- END GENERATED ACHIEVEMENTS V17


-- migration-v19-ledger.sql
-- Ledger writes belong to Java. Agents read confirmed monetary facts from the view.
CREATE TABLE IF NOT EXISTS ledger_categories (
    id VARCHAR(36) PRIMARY KEY,
    user_id UUID REFERENCES users(id) ON DELETE CASCADE,
    name VARCHAR(60) NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_ledger_category_owner_name
    ON ledger_categories (user_id, lower(name)) WHERE user_id IS NOT NULL;
INSERT INTO ledger_categories(id, name) VALUES
    ('food','餐饮'), ('transport','交通'), ('study','学习'), ('work','工作'),
    ('life','生活'), ('home','居住'), ('health','健康'), ('fun','娱乐'),
    ('salary','工资'), ('other','其他')
ON CONFLICT (id) DO NOTHING;

CREATE TABLE IF NOT EXISTS ledger_records (
    id UUID PRIMARY KEY,
    source_id BIGSERIAL UNIQUE,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(1000) NOT NULL DEFAULT '',
    record_date DATE NOT NULL,
    diary_action_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE(id, user_id)
);
CREATE INDEX IF NOT EXISTS idx_ledger_records_owner_day ON ledger_records(user_id, record_date DESC);

CREATE TABLE IF NOT EXISTS ledger_flows (
    id UUID PRIMARY KEY,
    record_id UUID NOT NULL,
    user_id UUID NOT NULL,
    kind VARCHAR(12) NOT NULL CHECK (kind IN ('EXPENSE','INCOME','RECOVERY')),
    amount NUMERIC(13,2) NOT NULL CHECK (amount > 0),
    category_id VARCHAR(36) NOT NULL REFERENCES ledger_categories(id),
    occurred_on DATE NOT NULL,
    note VARCHAR(500) NOT NULL DEFAULT '',
    related_expense_id UUID,
    evidence_id BIGINT REFERENCES vault_items(id) ON DELETE SET NULL,
    position INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE(id, user_id),
    FOREIGN KEY(record_id, user_id) REFERENCES ledger_records(id, user_id) ON DELETE CASCADE,
    FOREIGN KEY(related_expense_id, user_id) REFERENCES ledger_flows(id, user_id),
    CHECK (related_expense_id IS NULL OR (kind = 'RECOVERY' AND related_expense_id <> id))
);
CREATE INDEX IF NOT EXISTS idx_ledger_flows_owner_day ON ledger_flows(user_id, occurred_on DESC);
CREATE INDEX IF NOT EXISTS idx_ledger_flows_group ON ledger_flows(record_id, user_id);

CREATE TABLE IF NOT EXISTS ledger_write_receipts (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    request_id UUID NOT NULL,
    record_id UUID NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    PRIMARY KEY(user_id, request_id)
);

CREATE TABLE IF NOT EXISTS ledger_diary_links (
    record_id UUID NOT NULL,
    user_id UUID NOT NULL,
    diary_id BIGINT NOT NULL REFERENCES records(id) ON DELETE CASCADE,
    source VARCHAR(12) NOT NULL DEFAULT 'MANUAL' CHECK (source IN ('MANUAL','TEMPLATE','AI')),
    PRIMARY KEY(record_id, diary_id),
    FOREIGN KEY(record_id,user_id) REFERENCES ledger_records(id,user_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_ledger_diary_owner ON ledger_diary_links(user_id, diary_id);

CREATE SCHEMA IF NOT EXISTS mirror_ai;
CREATE OR REPLACE VIEW mirror_ai.ledger_cashflows WITH (security_barrier = true) AS
SELECT f.user_id, r.id AS record_id, r.title, r.description,
       f.id AS flow_id, f.kind, f.amount, f.occurred_on,
       COALESCE(original.occurred_on, f.occurred_on) AS budget_day,
       COALESCE(original.category_id, f.category_id) AS category_id,
       c.name AS category_name, f.note,
       ARRAY(SELECT l.diary_id FROM ledger_diary_links l
             JOIN records d ON d.id=l.diary_id AND d.user_id=l.user_id
             WHERE l.record_id=r.id AND l.user_id=r.user_id AND d.deleted_at IS NULL
             ORDER BY l.diary_id) AS diary_ids
FROM ledger_flows f
JOIN ledger_records r ON r.id = f.record_id AND r.user_id = f.user_id
LEFT JOIN ledger_flows original ON original.id = f.related_expense_id AND original.user_id = f.user_id
JOIN ledger_categories c ON c.id = COALESCE(original.category_id, f.category_id);


-- migration-v20-ledger-planning.sql
CREATE TABLE IF NOT EXISTS ledger_recurring_rules (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title VARCHAR(120) NOT NULL,
    amount NUMERIC(13, 2) NOT NULL CHECK (amount > 0),
    category_id VARCHAR(64) NOT NULL,
    start_on DATE NOT NULL,
    interval_unit VARCHAR(8) NOT NULL CHECK (interval_unit IN ('DAY', 'WEEK', 'MONTH')),
    interval_count INTEGER NOT NULL CHECK (interval_count BETWEEN 1 AND 366),
    note VARCHAR(500) NOT NULL DEFAULT '',
    next_index BIGINT NOT NULL DEFAULT 0 CHECK (next_index >= 0),
    next_due_on DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMPTZ,
    UNIQUE (user_id, id)
);

CREATE INDEX IF NOT EXISTS idx_ledger_recurring_schedule
    ON ledger_recurring_rules (next_due_on, user_id) WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS ledger_recurring_occurrences (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    rule_id UUID NOT NULL,
    due_on DATE NOT NULL,
    amount NUMERIC(13, 2) NOT NULL CHECK (amount > 0),
    state VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'CONFIRMED', 'SKIPPED')),
    record_id UUID,
    decided_at TIMESTAMPTZ,
    FOREIGN KEY (user_id, rule_id) REFERENCES ledger_recurring_rules(user_id, id) ON DELETE CASCADE,
    UNIQUE (user_id, rule_id, due_on),
    CHECK ((state = 'CONFIRMED') = (record_id IS NOT NULL))
);

CREATE INDEX IF NOT EXISTS idx_ledger_recurring_pending
    ON ledger_recurring_occurrences (user_id, due_on, id) WHERE state = 'PENDING';

CREATE TABLE IF NOT EXISTS ledger_wishes (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title VARCHAR(120) NOT NULL,
    link VARCHAR(2048),
    evidence_id BIGINT,
    price NUMERIC(13, 2) CHECK (price > 0),
    kind VARCHAR(12) NOT NULL CHECK (kind IN ('ONCE', 'RECURRING')),
    metric VARCHAR(12) NOT NULL CHECK (metric IN ('SAVINGS', 'INCOME', 'BALANCE')),
    start_on DATE NOT NULL,
    window_days INTEGER NOT NULL CHECK (window_days BETWEEN 7 AND 3660),
    window_mode VARCHAR(12) NOT NULL CHECK (window_mode IN ('FIXED', 'ROLLING')),
    target_amount NUMERIC(13, 2) NOT NULL CHECK (target_amount > 0),
    budget NUMERIC(13, 2) CHECK (budget >= 0),
    category_budgets JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(category_budgets) = 'object'),
    evaluated_through DATE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at TIMESTAMPTZ,
    UNIQUE (user_id, id),
    CHECK (kind <> 'RECURRING' OR window_mode = 'FIXED'),
    CHECK ((metric = 'SAVINGS' AND ((budget IS NOT NULL) <> (category_budgets <> '{}'::jsonb)))
        OR (metric <> 'SAVINGS' AND budget IS NULL AND category_budgets = '{}'::jsonb))
);

CREATE INDEX IF NOT EXISTS idx_ledger_wishes_owner
    ON ledger_wishes (user_id, created_at, id) WHERE deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS ledger_wish_achievements (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    wish_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL,
    period_start DATE NOT NULL,
    period_end DATE NOT NULL,
    achieved_on DATE NOT NULL,
    amount NUMERIC NOT NULL,
    target_amount NUMERIC(13, 2) NOT NULL,
    budget NUMERIC,
    category_budgets JSONB NOT NULL,
    record_ids UUID[] NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    FOREIGN KEY (user_id, wish_id) REFERENCES ledger_wishes(user_id, id) ON DELETE CASCADE,
    UNIQUE (user_id, wish_id, period_start),
    CHECK (period_start <= period_end),
    CHECK (achieved_on BETWEEN period_start AND period_end)
);

CREATE INDEX IF NOT EXISTS idx_ledger_wish_achievements_calendar
    ON ledger_wish_achievements (user_id, achieved_on, id);

-- BEGIN AI USAGE V21
-- V21: durable, owner-bound usage receipts; no model content or credentials.
CREATE TABLE IF NOT EXISTS ai_usage_tasks (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    scene VARCHAR(64) NOT NULL,
    sealed BOOLEAN NOT NULL DEFAULT TRUE,
    started_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (id,user_id)
);
CREATE INDEX IF NOT EXISTS idx_ai_usage_tasks_owner_updated ON ai_usage_tasks(user_id,updated_at DESC,id DESC);
CREATE TABLE IF NOT EXISTS ai_usage_invocations (
    id UUID PRIMARY KEY,
    task_id UUID NOT NULL,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    scene VARCHAR(64) NOT NULL,
    provider VARCHAR(128) NOT NULL,
    model VARCHAR(256) NOT NULL,
    profile_id UUID,
    channel_key VARCHAR(64) NOT NULL,
    channel_name VARCHAR(256) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','success','error','cancelled')),
    coverage VARCHAR(16) NOT NULL DEFAULT 'pending' CHECK(coverage IN ('pending','complete','incomplete')),
    started_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    FOREIGN KEY(task_id,user_id) REFERENCES ai_usage_tasks(id,user_id) ON DELETE CASCADE,
    UNIQUE(id,user_id)
);
CREATE INDEX IF NOT EXISTS idx_ai_usage_invocations_task ON ai_usage_invocations(task_id);
CREATE INDEX IF NOT EXISTS idx_ai_usage_invocations_owner_time ON ai_usage_invocations(user_id,started_at);
CREATE INDEX IF NOT EXISTS idx_ai_usage_invocations_pending ON ai_usage_invocations(started_at) WHERE status='pending';
CREATE TABLE IF NOT EXISTS ai_usage_attempts (
    invocation_id UUID NOT NULL,
    id UUID NOT NULL,
    user_id UUID NOT NULL,
    ordinal INTEGER NOT NULL CHECK(ordinal BETWEEN 0 AND 99),
    status VARCHAR(16) NOT NULL CHECK(status IN ('success','error','cancelled')),
    provider VARCHAR(128) NOT NULL,
    model VARCHAR(256) NOT NULL,
    input_tokens BIGINT CHECK(input_tokens>=0),
    output_tokens BIGINT CHECK(output_tokens>=0),
    total_tokens BIGINT CHECK(total_tokens>=0),
    credits NUMERIC(38,12) CHECK(credits>=0),
    credit_unit VARCHAR(32),
    usage_state VARCHAR(16) NOT NULL CHECK(usage_state IN ('complete','partial','unknown')),
    latency_ms BIGINT CHECK(latency_ms>=0),
    http_status INTEGER CHECK(http_status BETWEEN 100 AND 599),
    cache_read_tokens BIGINT CHECK(cache_read_tokens>=0),
    cache_creation_tokens BIGINT CHECK(cache_creation_tokens>=0),
    reasoning_tokens BIGINT CHECK(reasoning_tokens>=0),
    PRIMARY KEY(invocation_id,id),
    FOREIGN KEY(invocation_id,user_id) REFERENCES ai_usage_invocations(id,user_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_ai_usage_attempts_owner ON ai_usage_attempts(user_id);

-- END AI USAGE V21

-- Begin migration-v22-personal-statements.sql
-- Personal statement history. Pending revisions use assistant_actions.
ALTER TABLE user_terms
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS origin TEXT NOT NULL DEFAULT 'legacy_unknown',
    ADD COLUMN IF NOT EXISTS source_content_version BIGINT;
UPDATE user_terms t
SET origin = 'diary', source_content_version = c.content_version
FROM chunks c
WHERE t.origin = 'legacy_unknown' AND c.id=t.source_chunk_id AND c.record_id=t.source_record_id
  AND c.user_id=t.user_id AND c.content_version=1;

CREATE TABLE IF NOT EXISTS user_term_versions (
    term_id BIGINT NOT NULL REFERENCES user_terms(id) ON DELETE CASCADE,
    version BIGINT NOT NULL,
    user_id UUID NOT NULL,
    term TEXT NOT NULL,
    aliases JSONB NOT NULL,
    description TEXT NOT NULL,
    origin TEXT NOT NULL,
    source_chunk_id BIGINT,
    source_record_id BIGINT,
    source_content_version BIGINT,
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    PRIMARY KEY (term_id, version)
);
CREATE INDEX IF NOT EXISTS idx_user_term_versions_owner_time
    ON user_term_versions(user_id, valid_from, valid_until);
INSERT INTO user_term_versions
    (term_id, version, user_id, term, aliases, description, origin, source_chunk_id, source_record_id, source_content_version, valid_from)
SELECT id, version, user_id, term, COALESCE(aliases, '[]'::jsonb), description, origin,
       source_chunk_id, source_record_id, source_content_version, now()
FROM user_terms WHERE status = 'confirmed'
ON CONFLICT DO NOTHING;

CREATE OR REPLACE FUNCTION track_user_term_version() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    changed_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF ROW(OLD.term, OLD.aliases, OLD.description, OLD.status, OLD.origin, OLD.source_content_version)
           IS NOT DISTINCT FROM ROW(NEW.term, NEW.aliases, NEW.description, NEW.status, NEW.origin, NEW.source_content_version) THEN
            RETURN NEW;
        END IF;
        IF OLD.status = 'confirmed' AND
           current_setting('mirror.glossary_user_write', true) IS DISTINCT FROM 'on' THEN
            RAISE EXCEPTION 'confirmed glossary term requires user authorization';
        END IF;
        NEW.version := OLD.version + 1;
        UPDATE user_term_versions SET valid_until = changed_at
        WHERE term_id = OLD.id AND version = OLD.version AND valid_until IS NULL;
    END IF;
    IF NEW.status = 'confirmed' THEN
        INSERT INTO user_term_versions
            (term_id, version, user_id, term, aliases, description, origin, source_chunk_id, source_record_id, source_content_version, valid_from)
        VALUES (NEW.id, NEW.version, NEW.user_id, NEW.term, COALESCE(NEW.aliases, '[]'::jsonb), NEW.description,
                NEW.origin, NEW.source_chunk_id, NEW.source_record_id, NEW.source_content_version, changed_at);
    END IF;
    RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS track_user_term_version ON user_terms;
-- The row must exist before recording the initial version (foreign key).
CREATE TRIGGER track_user_term_version AFTER INSERT ON user_terms
    FOR EACH ROW EXECUTE FUNCTION track_user_term_version();
DROP TRIGGER IF EXISTS track_user_term_update ON user_terms;
CREATE TRIGGER track_user_term_update BEFORE UPDATE ON user_terms
    FOR EACH ROW EXECUTE FUNCTION track_user_term_version();

CREATE OR REPLACE VIEW mirror_ai.glossary_terms WITH (security_barrier = true) AS
SELECT t.id, t.user_id, t.term, t.aliases, t.description, t.query_hit_count, t.last_confirmed_at
FROM user_terms t
WHERE t.status = 'confirmed' AND (
    t.origin = 'manual' OR (
        t.origin = 'diary' AND EXISTS (
            SELECT 1 FROM mirror_ai.record_chunks c
            JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
            WHERE c.user_id = t.user_id AND c.record_id = t.source_record_id AND c.chunk_id = t.source_chunk_id
              AND src.content_version=t.source_content_version
        )
    )
);

CREATE OR REPLACE VIEW mirror_ai.glossary_term_history WITH (security_barrier = true) AS
SELECT v.term_id AS id, v.user_id, v.term, v.aliases, v.description, 0 AS query_hit_count,
       v.valid_from AS last_confirmed_at, v.valid_from, v.valid_until
FROM user_term_versions v
WHERE v.origin = 'manual' OR (
    v.origin = 'diary' AND EXISTS (
        SELECT 1 FROM mirror_ai.record_chunks c
        JOIN chunks src ON src.id=c.chunk_id AND src.user_id=c.user_id
        WHERE c.user_id = v.user_id AND c.record_id = v.source_record_id AND c.chunk_id = v.source_chunk_id
          AND src.content_version=v.source_content_version
    )
);

CREATE TABLE IF NOT EXISTS chat_memory_versions (
    memory_id UUID NOT NULL REFERENCES chat_memories(id) ON DELETE CASCADE,
    version BIGINT NOT NULL,
    content TEXT NOT NULL,
    kind VARCHAR(30) NOT NULL,
    event_date DATE,
    expires_at TIMESTAMPTZ,
    valid_from TIMESTAMPTZ NOT NULL,
    valid_until TIMESTAMPTZ,
    PRIMARY KEY (memory_id, version)
);
INSERT INTO chat_memory_versions(memory_id, version, content, kind, event_date, expires_at, valid_from)
SELECT id, version, content, kind, event_date, expires_at, now()
FROM chat_memories WHERE state = 'ACTIVE'
ON CONFLICT DO NOTHING;

CREATE OR REPLACE FUNCTION track_chat_memory_version() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    changed_at TIMESTAMPTZ := clock_timestamp();
BEGIN
    IF NEW.state = 'FORGOTTEN' THEN
        DELETE FROM chat_memory_versions WHERE memory_id = NEW.id;
    ELSIF TG_OP = 'INSERT' OR NEW.version IS DISTINCT FROM OLD.version THEN
        UPDATE chat_memory_versions SET valid_until = changed_at
        WHERE memory_id = NEW.id AND valid_until IS NULL;
        INSERT INTO chat_memory_versions(memory_id, version, content, kind, event_date, expires_at, valid_from)
        VALUES(NEW.id, NEW.version, NEW.content, NEW.kind, NEW.event_date, NEW.expires_at, changed_at);
    END IF;
    RETURN NEW;
END $$;
DROP TRIGGER IF EXISTS track_chat_memory_version ON chat_memories;
CREATE TRIGGER track_chat_memory_version AFTER INSERT OR UPDATE OF version, state ON chat_memories
    FOR EACH ROW EXECUTE FUNCTION track_chat_memory_version();

CREATE OR REPLACE VIEW mirror_ai.chat_memory_history WITH (security_barrier = true) AS
SELECT cm.id, cm.user_id, v.content, v.kind, cm.source_date, v.event_date, v.expires_at,
       v.valid_from, v.valid_until
FROM chat_memory_versions v JOIN chat_memories cm ON cm.id=v.memory_id
WHERE cm.state='ACTIVE'
  AND jsonb_typeof(cm.source_message_ids)='array'
  AND jsonb_array_length(cm.source_message_ids)>0
  AND NOT EXISTS (
    SELECT 1 FROM jsonb_array_elements_text(cm.source_message_ids) refs(value)
    WHERE NOT EXISTS (
      SELECT 1 FROM mirror_ai.chat_history h
      WHERE h.user_id=cm.user_id AND h.session_id=cm.source_session_id
        AND h.role='user' AND h.id::text=refs.value
    )
  );

-- Match the reader grants already in use for the current glossary view.
DO $$
DECLARE
    reader RECORD;
BEGIN
    FOR reader IN SELECT DISTINCT grantee FROM information_schema.role_table_grants
                  WHERE table_schema = 'mirror_ai' AND table_name = 'glossary_terms'
                    AND privilege_type = 'SELECT' AND grantee <> CURRENT_USER
    LOOP
        EXECUTE format('GRANT SELECT ON mirror_ai.glossary_term_history TO %I', reader.grantee);
        EXECUTE format('GRANT SELECT ON mirror_ai.chat_memory_history TO %I', reader.grantee);
    END LOOP;
END $$;
-- End migration-v22-personal-statements.sql

-- Begin migration-v23-diary-report-lineage.sql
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
-- End migration-v23-diary-report-lineage.sql

-- V25: Daily checklist definitions and immutable business-date snapshots.

CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE IF NOT EXISTS discipline_daily_versions (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    task_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL CHECK (length(btrim(title)) > 0),
    valid_from DATE NOT NULL,
    valid_until DATE,
    archived_through DATE,
    PRIMARY KEY (user_id, task_id, valid_from),
    CHECK (valid_until IS NULL OR valid_until > valid_from),
    CHECK (archived_through IS NULL OR (archived_through >= valid_from
        AND (valid_until IS NULL OR archived_through < valid_until))),
    EXCLUDE USING gist (user_id WITH =, task_id WITH =, daterange(valid_from, valid_until) WITH &&)
);

CREATE INDEX IF NOT EXISTS discipline_daily_versions_dates_idx ON discipline_daily_versions
    USING gist (user_id, daterange(valid_from, valid_until));
CREATE INDEX IF NOT EXISTS discipline_daily_versions_archive_idx ON discipline_daily_versions
    ((coalesce(archived_through + 1, valid_from)), user_id);

CREATE TABLE IF NOT EXISTS discipline_day_items (
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    business_date DATE NOT NULL,
    task_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL CHECK (length(btrim(title)) > 0),
    source VARCHAR(5) NOT NULL CHECK (source IN ('DAILY', 'ONCE')),
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    completed_at TIMESTAMPTZ,
    skipped BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 1 CHECK (version > 0),
    PRIMARY KEY (user_id, business_date, task_id),
    CHECK (completed = (completed_at IS NOT NULL)),
    CHECK (NOT skipped OR NOT completed)
);

-- V27: personal diary images stay outside the AI vault. Keep this in sync with schema.sql.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = 'vault_items'::regclass AND attname = 'diary_record_id' AND NOT attisdropped
    ) THEN
        -- Older clients could submit arbitrary category strings. Preserve such files as ordinary assets.
        UPDATE vault_items SET category = 'note' WHERE category = 'diary';
    END IF;
END
$$;

ALTER TABLE vault_items
    ADD COLUMN IF NOT EXISTS diary_record_id BIGINT REFERENCES records(id) ON DELETE SET NULL,
    ADD COLUMN IF NOT EXISTS diary_proposal_id UUID REFERENCES assistant_actions(id) ON DELETE SET NULL
        DEFERRABLE INITIALLY DEFERRED,
    ADD COLUMN IF NOT EXISTS diary_saved_at TIMESTAMPTZ;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'vault_items'::regclass AND conname = 'ck_vault_diary_attachment'
    ) THEN
        ALTER TABLE vault_items ADD CONSTRAINT ck_vault_diary_attachment CHECK (
            (category IS DISTINCT FROM 'diary' AND diary_record_id IS NULL
                AND diary_proposal_id IS NULL AND diary_saved_at IS NULL)
            OR (category IS NOT DISTINCT FROM 'diary' AND digest_status = 'skipped'
                AND NOT payment_receipt AND source_chunk_id IS NULL AND mime IN ('image/png', 'image/webp')
                AND (diary_record_id IS NULL OR diary_saved_at IS NOT NULL)
                AND (diary_proposal_id IS NULL OR diary_saved_at IS NULL))
        );
    END IF;
END
$$;

CREATE INDEX IF NOT EXISTS idx_vault_diary_record
    ON vault_items(diary_record_id, user_id) WHERE diary_record_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_vault_diary_proposal
    ON vault_items(diary_proposal_id, user_id) WHERE diary_proposal_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_vault_diary_expiration
    ON vault_items(created_at, id)
    WHERE category = 'diary' AND diary_saved_at IS NULL AND deleted_at IS NULL;

-- Keep the foreign key restrictive so legacy hard-delete code cannot remove a live diary image.
CREATE TABLE IF NOT EXISTS vault_thumbnails (
    vault_item_id BIGINT PRIMARY KEY REFERENCES vault_items(id),
    data BYTEA NOT NULL CHECK (octet_length(data) BETWEEN 1 AND 307200)
);

CREATE OR REPLACE VIEW mirror_ai.vault_metadata WITH (security_barrier = true) AS
SELECT id, user_id, original_name, mime, size_bytes, category, description, digest_status, created_at
FROM vault_items
WHERE deleted_at IS NULL AND category IS DISTINCT FROM 'diary';
