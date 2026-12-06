# Mu-mirror-B 参考：API、配置与测试

## 日记 Markdown 与图片（V27）

日记原始输入保留 Markdown。正式记录只接受当前账号的日记图片，正文以 `![说明](vault:ID)` 引用，每篇最多 6 张且不能重复；同一图片只能保存到一篇日记。AI 整理、重新分析、日报、画像和回忆只读取文字。仅保存的原文可编辑。AI 审核确认后锁定正文和图片。

| 方法与路径 | 参数与结果 |
| --- | --- |
| `POST /vault/upload` | multipart 中携带 `category=diary`、`file`、`thumbnail`。大图接受 PNG 或 WebP，长边最多 2048，最多 2 MiB；缩略图接受 WebP，长边最多 400，最多 300 KiB。两份字节计入资产配额。结果为 `digestStatus=skipped`，不进入 AI 资产检索。 |
| `GET /vault?category=diary`、`GET /vault/{id}` | 使用当前登录身份。日记资产含缩略图状态，已绑定时返回日记 ID、标题和北京时间日期。 |
| `GET /vault/{id}/preview`、`GET /vault/{id}/thumbnail` | 登录后读取原图和缩略图。非本人和已删文件返回 404。 |
| `PATCH /assistant/actions/{id}` | 在待审核且版本匹配时，使用 `payload.diaryImageContent` 更新原始输入里的图片。文字通过现有分段编辑入口提交。 |
| `DELETE /vault/{id}` | 在审核候选或已保存记录中使用的图片返回 409。取消候选、审核中移除本次新添加的图片，均软删资产并释放两份图片字节。 |

只有从未随记录保存、上传满 24 小时且没有有效候选持有的图片会自动清理。尚未随日记保存的草稿图片不出现在资产列表，只能由写作或审核页面按编号读取；保存或解除关联后才作为「日记图片」出现在资产页。已保存日记移图或整篇删除后保留资产，解除它与日记的关联。存储到数据库的日记原文仍保留编辑时的 Markdown 写法。

已有库先确认 V26，备份后在隔离副本单事务试跑 `migration-v27-diary-images.sql`。新库由 `schema.sql` 初始化，AI reader 继续只读取授权视图。旧前端可显示原文 token。带图文数据的旧后端缺少 V27 生命周期保护，回退前应确认停写或使用支持该保护的后端版本。

## 支付凭证与资产检索（V26）

资产上传可带 multipart 字段 `paymentReceipt=true`，图片也可在 `PUT /vault/{id}` 或 `POST /vault/{id}/confirm` 中修改该布尔标记。资产响应返回 `paymentReceipt`，前端据此分组。标记与原文件、日记分类及确认状态独立。已有库先执行 V26，脚本只在首次加列时回填有明确来源的历史凭证。确认接口返回的 `digestStatus` 决定可检索性，`extracted` 表示文件已保管且确认仍可重试。

## 今日自律（V25）

以下路径使用 `/api` 前缀和当前登录身份。业务日期为北京时间。

登录 Token 默认 24 小时。任何带 Token 的请求如果剩余有效期不足 12 小时，后端在响应头 `X-Mirror-Token` 和 `X-Mirror-Token-Expires-In` 返回续签 Token；前端写入本地并在后续请求和流式对话中使用。因此只要持续使用，会话会滑动延长；连续 24 小时没有任何请求才需要重新登录。窗口由 `jwt.renew-before-ms`（默认 `43200000`）控制。

| 方法与路径 | 参数与结果 |
| --- | --- |
| `GET /discipline/days/{date}` | `today` 或 ISO 日历日期。返回 `date`、当前日 `today`、`editable`、`completed`、`total` 和 `items`。超过当前日返回 400。无任务返回空清单。 |
| `GET /discipline/brief` | 查询 `start` 和 `end`（缺省为最近 30 天），返回范围内每天的 `date`、`completed`、`total`（仅含 `total > 0` 的日期，上限裁齐至北京时间今天，未来区间返回空列表）。 |
| `POST /discipline/items` | `title` 为单行，最多 120 字，`repeat` 为 `DAILY` 或 `ONCE`。页面同时传入选中日 `date` 以防跨日提交。省略日期时使用写入锁后的当前日。 |
| `PATCH /discipline/days/{date}/items/{itemId}` | `scope` 为 `TODAY` 或 `FUTURE`，`operation` 为 `RENAME` 或 `REMOVE`。传 `expectedVersion`，更名时传 `title`。已勾选的当天任务改名须传 `confirmReset: true`。 |
| `PUT /discipline/days/{date}/items/{itemId}/completion` | 传 `completed` 和 `expectedVersion`。已处于请求目标状态时，重复提交可返回当前结果。版本冲突和跨日操作返回 409，账号无权访问的任务返回 404。 |

明细含稳定任务 `id`、当日标题、重复类型、状态、完成时间和版本。今天跳过的项从分母移除。每天项的未来调整从次日生效，保留当日状态。历史清单随北京时间换日立即只读，即使归档尚未运行，也能从当时生效的版本读取。

对话里的自律入口走 `apply_discipline_completion` 工具：AI 先读取当天清单，按用户描述选中一个或多个标题，Java 核对标题、重复类型和版本后在一个事务里批量写入，不生成待确认卡。工具只接受当天清单里的标题，上限 50 项，跨零点或版本冲突整批拒绝。写成功的回复带 `disciplineCard` 标记（日期、变更项），前端据此显示可交互的今日清单卡；卡片只在当天渲染，其他页面修改靠当天清单接口和自律 revision 同步。

新库执行 `schema.sql`。V24 库先确认 PostgreSQL 提供 `btree_gist`，用迁移账号在事务中执行 `migration-v25-daily-discipline.sql`。发布脚本将 V25 接在 V24 后。应用启动和现有北京时间 01:00 触发后，归档在独立线程按批补齐历史，保留已有勾选及跳过明细。失败批可在下次启动或夜间补跑。验证仅使用可丢弃 PostgreSQL 库，与旧浏览器联调库分离。

Graph 通过短期签名授权调用 `GET /internal/agent/commands/discipline-day/{date}?runId=…`。Java 核对当前运行、账号、会话和命令范围，返回单日状态和标题。Java 需配置 `MIRROR_AGENT_COMMAND_HMAC_KEY`（至少 32 字节），AI 需配置指向该 Java 实例的 `MIRROR_AGENT_COMMAND_BASE_URL`。聊天提议 `discipline.set_completion` 复用现有操作卡确认与取消接口。提议时按用户本轮原文定位当天任务，确认时校验卡片日期和任务版本。

## 日记回忆和个人说明（V22、V23）

- 今日会话和历史详情的 `messages` 按持久化消息 ID 升序返回。消息时间用于展示，即使时间相同或数据库时间与写入顺序不一致也按消息序号回放。
- `MIRROR_DIARY_RECALL_POLICY=baseline|evidence` 在 AI 端切换 Graph 读策略，默认 `baseline`。Java 的授权复核及写入确认继续生效。诊断配置及 REST 路径见「日记回忆开发诊断」。
- `GET /glossary/revisions` 返回当前用户尚有效、来源仍可读且版本仍匹配的待审操作卡。确认和忽略复用 `/assistant/actions/{id}/confirm` 和 `/assistant/actions/{id}/cancel`。卡片有效七天。确认时重新核对词条版本、来源及其正文版本。旧词条来源无法核实时留在管理页，用户可手动编辑确认。版本历史从迁移或创建时开始，沿用当前来源权限。
- 日报使用具备当前授权的确认稿，保存实际采用的片段 ID 和正文版本。只有一个片段且不超过 160 个 Unicode 码点时直接保留该片段。其余通过日报专用提示生成，模型输出含追问时保留原有日报。依赖失效后隐藏日报，可用有效来源重新生成。有依据的日记出处在重放时按当前授权复核。确认保存记录后，若记录归属早于今天，异步重生成那天的日报；今天归属的记录交给次日 01:00 的定时任务。
- V21 库按顺序执行 `migration-v22-personal-statements.sql`、`migration-v23-diary-report-lineage.sql`，新库执行 `schema.sql`。发布脚本在首次升级时停止旧服务并在一个事务中应用 V22/V23。新产物探活失败时，只能自动回到兼容 V23 的产物。回退读策略使用 AI 开关并保留数据库迁移。测试库可以执行 `src/test/resources/db/diary-memory-rollout.sql` 核验版本门禁、编辑重授权、资料撤权与历史遗忘。

## AI 用量（V21）

三个只读接口均返回当前认证用户的 `R.data`，拒绝客户端写入用量。后端 JSON 使用 camelCase，前端公共请求层转换为 snake_case。

| 接口 | 参数与返回 |
|---|---|
| `GET /ai-usage/summary` | `period=today/month/all`（缺省 today），可用成对 `from/to=YYYY-MM-DD` 覆盖周期；可选 `scene/provider/model` 精确筛选。返回 `inputTokens/outputTokens/totalTokens/requestCount/taskCount/unknownCount/incompleteCount/activeCount/credits/since/timezone` |
| `GET /ai-usage/tasks` | `limit` 缺省 30、上限 100；`before` 是不透明游标；`period=today/month/all` 缺省 all，保留最近任务轮询；成对 `from/to` 覆盖 period，上海日/月边界及非法参数校验与 summary 一致；支持 `scene/provider/model`。返回 `{items,nextCursor}`，按 updatedAt/id 倒序稳定分页 |
| `GET /ai-usage/tasks/{id}` | 任务聚合与安全 `attempts`、`invocations` 明细；非本人或不存在返回 code 404，无归属信息 |

任务字段：`id,scene,label,provider,model,status,startedAt,completedAt,updatedAt,inputTokens,outputTokens,totalTokens,requestCount,unknownCount,incompleteCount,activeCount,credits`。status 为 running/complete/partial/error/cancelled，描述用量归集状态，不宣称业务写入成功。已确认 attempt 用量不足时计入 unknownCount；未完整报告的 invocation 计入 incompleteCount；pending 计入 activeCount，三者不伪装成物理请求数。实际请求数只来自 attempt。Token 累计是已知下界：每个 attempt 优先使用已返回 total；total 缺失时只加已知 input/output，原始 attempt.totalTokens 仍保持 null，unknownCount 不被清除。缓存/思考细项不重复加入总量；只有接口明确提供的零才是已知零。

credits 为 `{channelKey,channelName,unit,amount}` 数组，amount 始终是十进制字符串，不混合渠道或单位，不换算人民币。渠道 key 由调用时模型档案标识和规范化入口摘要组成，显示名只含当时档案名/入口 host；不会保存 URL 用户信息、query、密钥或原文。档案标识与配置在同一次设置读取时绑定，通过弱身份引用传递至 RPC，即使两个档案配置值相同也不会串档。已保存档案的草稿连接测试先验证归属，再显式绑定该档案 ID；未保存草稿保持无档案，普通连接测试保留当时生效档案。历史快照不依赖后续模型档案是否被修改或删除。日期按 invocation 开始时间和 Asia/Shanghai 日/月边界筛选；`since` 为该用户最早用量凭据时间，未记录返回 null。model/provider 匹配请求快照或实际返回名称。

持久表为 `ai_usage_tasks`、`ai_usage_invocations`、`ai_usage_attempts`，升级执行 `migration-v21-ai-usage.sql`，新库基线已同步。回执独立事务、单次本地补录，写入失败不改变 AI 业务响应；20 分钟过期 pending 显式转 incomplete。崩溃后未收口的任务若所有 RPC 已结束、且空闲超过 20 分钟，则按最后已观察 RPC 完成时间收口，保持已有回执和 coverage，不伪造未知消费。一次记录确认内多个片段补分类共用一个 record_analysis 任务，分类阶段 finally 收口；已有父作用域则沿用并由父任务收口，业务回滚不撤销回执。协议与边界见 [shared-protocol](shared-protocol.md)。

`UsageReportTest` 覆盖类型、版本、截断、未知与精确小数；`UsageDatabaseTest` 使用真实 PostgreSQL 和本地 gRPC 覆盖业务回滚、幂等、用户隔离、上海日界、游标、聊天归集及三客户端/后台入口。数据库需 `MIRROR_TEST_DB_URL/USERNAME/PASSWORD`，库名必须以 `codex_assistant_growth_test_` 开头；每次使用随机 usage_fixture schema，结束只清理该 schema。未设置数据库变量会跳过数据库测试，不能当作通过。

完整测试同时需要在该安全库预装 `schema.sql`，并令 `SPRING_DATASOURCE_URL/USERNAME/PASSWORD` 指向同库，给应用上下文提供测试 `JWT_SECRET` 和毫秒单位的 `JWT_EXPIRATION`。用量定向命令为 `mvnw.cmd "-Dtest=UsageReportTest,UsageDatabaseTest,UsageGrpcDatabaseTest" test`；`UsageGrpcDatabaseTest` 通过真实本地 gRPC 校验 metadata、模型档案弱身份绑定、流结束落库及 Embedding 排除。现有发布前提测试在 Windows 优先查找 D 盘或 Program Files 下的 Git Bash，避免 System32 的 WSL 启动器改变命令语义。

`UsagePeriodsDatabaseTest` 用真实回执库和 MockMvc 同时验证 tasks/summary 的 today、month、all、自定义范围覆盖、范围内游标分页和非法周期拒绝；最近轮询未传 period 的行为保持 all。全量账本计划测试还需 `MIRROR_LEDGER_PLANNING_TEST_DB_URL/USERNAME/PASSWORD`，其中 URL 必须指向独立的 `mirror_ledger_planning_test`；不要将它指向业务库。

`UsageRecordReviewDatabaseTest` 使用当前 records/chunks DDL、真实 MyBatis/gRPC 和事务验证两片段一任务、业务回滚仍保留回执；`UsageModelProfilesDatabaseTest` 使用真实档案归属查询和 gRPC 验证同入口不同档案、未保存草稿和普通探针快照。`src/test/resources/usage/ai-usage-name-contract.json` 是 AI 同步的无密钥夹具，解析测试接受方括号/未知模型名，两个 attempt 精确累计 100 Token，测试不依赖另一仓 checkout。



## 1. REST API

统一响应 `R<T>`：`{code, message, data, timestamp}`，`code == 200` 为成功。以下只列路径与用途，详细 DTO 以 Controller 注解和 `/api/doc.html` 为准。

| 控制器 | 基础路径 | 端点 |
|---|---|---|
| `AuthController` | `/auth` | `GET /status`、`POST /register`、`POST /login`、`GET /me` |
| `RecordController` | `/records` | `POST /`、`POST /{id}/organize`、`PUT /{id}/content`、`GET /`、`GET /{id}`、`PUT /{id}/confirm`、`GET /{id}/suggestions`、`POST /{id}/retry`、`DELETE /{id}`、`GET /calendar`、`POST /{id}/chunks` |
| `ChunkController` | `/chunks` | `PUT /{id}`、`POST /{id}/embedding/retry`、`DELETE /{id}` |
| `MirrorController` | `/mirror` | `GET /`、`POST /generate`、`POST /generate-monthly`、`GET /stats`、`GET /snapshots`、`GET /snapshot-months`、`GET /snapshots/{id}`、**`POST /chat`（SSE）**、`GET /sessions`、`GET /sessions/today`、`POST /sessions/today`、`POST /sessions/{id}/summary/retry`、`GET /sessions/{id}`、`DELETE /sessions/{id}` |
| `AgentRunController` | `/mirror/runs` | `GET /{runId}`（断线重连/幂等恢复读取） |
| `SettingsController` | `/settings` | `GET /`、`PUT /`、`POST /test-ai`、`POST /test-embedding`、`POST /test-db` |
| `ModelProfileController` | `/settings` | `GET/POST /model-profiles`、`PUT/DELETE /model-profiles/{id}`、`POST /model-profiles/{id}/activate`、`POST /test-ai/draft` |
| `SummaryController` | `/summaries` | `GET /`、`GET /missing`、`POST /backfill`、`POST /regenerate` |
| `InspirationController` | `/inspiration` | `POST /` |
| `ExportController` | `/export` | `GET /json`、`GET /markdown` |
| `VaultController` | `/vault` | `POST /upload`、`GET /`、`GET /{id}/download`、`GET /{id}/preview`、`DELETE /{id}`、`POST /{id}/confirm`、`PUT /{id}`、`GET /search` |
| `VaultReviewController` | `/vault` | `GET /{id}/chunks`，本人文件提取片段，排除内部 keyChunk |
| `GlossaryController` | `/glossary` | `GET /`、`POST /`、`PUT /{id}`、`DELETE /{id}`、`POST /{id}/confirm`、`POST /{id}/dismiss`、`POST /extract` |
| `TodoController` | `/todos` | `POST /`、`PATCH /{id}`、`GET /pending-suggestions`、`POST /suggestions/{id}/resolve`、`GET /`、`GET /open-chain`、`DELETE /{id}` |
| `AssistantActionController` | `/assistant/actions` | `POST /prepare`、`PATCH /{id}`、`POST /{id}/confirm`、`POST /{id}/cancel`、`GET /{id}`、`GET /?sessionId=`、`GET /records` |
| `ChatMemoryController` | `/chat-memories` | `GET /`、`GET /{id}`（遗忘不直连 HTTP，走操作卡） |
| `GrowthController` | `/growth` | `GET /`、`GET /axes`、`PUT /axes`、`GET /entries`、`POST /manual` |
| `TarotController` | `/tarot` | `GET /cards`、`GET /history`、`GET /daily`、`POST /daily/draw`、`GET /daily/requests/{id}`、`POST /readings`、`GET /readings/latest`、`GET /readings/{id}`、`POST /readings/{id}/analyses`、`GET /analyses/{id}`、`GET /readings/{id}/analyses`、`GET /collection`、`GET/PUT /preferences` |
| `AchievementController` | `/achievements` | `GET /`、`GET /pending`、`POST /acknowledge`、`GET/PUT /showcase`、`POST /activity` |
| `AgentCommandController` | `/internal/agent/commands` | `POST /create-record`、`GET /receipts/{callId}`（内部服务令牌 + HMAC，不是普通 JWT 接口） |

待审核的 AI 日记通过 `PATCH /assistant/actions/{id}` 提交 `expectedVersion` 和 `payload.reanalyzeSegments`，按当前顺序包含每个片段的 `text`、`memoryEnabled` 和 `embeddingEnabled`。同一候选升版并进入 `RUNNING`，编辑后的片段保存在候选里。分析完成后进入 `READY`。失败进入 `FAILED`，仍处于待确认状态，可以用最新版本重新提交。后台结果按版本写入，确认保存仍走原确认接口。部署时 Java、Python 和前端需要配套更新。

聊天明确谈到塔罗或表达情绪时，可附带当前账号上海自然日内最近抽取的每日牌或问题牌。明确点名每日牌或问题牌时，仅查找对应类型。闲聊中同一会话每天最多提供一次牌面，可要求停止或恢复主动提及。聊天上下文只带牌名、正逆位、目录牌义及抽牌标识和时间，问题与解读正文仍通过塔罗接口读取。

---

## 2. 关键配置开关

| 配置 | 默认 | 作用 |
|---|---|---|
| `agent.grpc-address` | `localhost:10004` | 所有新对话共用的 Graph 入口 |
| `chat.create-record-enabled` | `false` | graph_v2 是否可创建记录 |
| `agent.grpc-address` | `localhost:10004` | Agent v2 gRPC |
| `agent.internal-token` / `command-hmac-key` | 空 | 内部命令鉴权，生产必须注入 |
| `agent.total-budget-ms` | `480000` | graph 单轮总预算 |
| `agent.loop-budget-ms` | `180000` | graph 循环预算 |
| `agent.max-plan-rounds` | `4` | graph 规划轮数 |
| `agent.lease-seconds` / `heartbeat-seconds` | `30` / `10` | run 租约与心跳 |
| `vault.plan-tools-timeout-ms` | `120000` | 单步规划超时，必须小于 SSE 超时 |
| `vault.plan-history-rounds` | `6` | 规划器历史窗口 |
| `mirror.sse-timeout-ms` | `600000` | SSE 连接超时 |
| `mirror.rag-max-cosine-distance` | `0.35` | 语义检索阈值（有意保守） |
| `mirror.lookback-*` / `per-chunk-max-chars` | 600 / 150000 / 2000 | 镜子四道防洪闸 |
| `review.auto-enabled` | `false` | 自动审核模式 |
| `record-memory.selective-index-enabled` | `true` | 环境变量`MIRROR_RECORD_SELECTIVE_INDEX_ENABLED`；只选择未来候选的索引策略版本，不改变已持久化版本1的可读规则 |
| `mirror.achievements.worker-delay-ms` | `2000` | 成就事件消费间隔 |

---

## 3. 测试地图

| 范围 | 代表测试 |
|---|---|
| 对话主链路 | `ChatRetrievalTest`、`ChatLoopTest`、`ChatSessionDeletionTest`、`ChatInvocationTest` |
| Agent v2 | `AgentRunServiceTest`、`AgentEventAdapterTest`、`AgentCommandAuthTest`、`AgentCommandServiceTest`、`AgentLifecycleTest`、`AgentGrpcClientContextTest` |
| 工具 | `ToolOrchestratorTest`、`ToolsTest`、`PrepareWriteToolRegistryTest`、`PreparedActionReplyTest`、`SearchRecordsToolRoutingTest` |
| 会话/记忆 | `DailyChatSessionTest`、`DailyChatSessionDatabaseTest`、`ChatMemoryServiceTest`、`ChatMemoryForgetTest`、`MemoryCandidateCapTest` |
| 画像/归档 | `MirrorStatsTest`、`MirrorLineageReplayDatabaseTest`、`MirrorArchiveControllerTest` |
| 记录/审核 | `ConfirmReviewTest`、`RecordAuthorizationGateTest`、`RecordAiAuthorizationDatabaseTest`、`ChunkEditInvalidationTest` |
| 选择性索引数据库 | `RecordSelectiveIndexingDatabaseTest`：默认值/返回字段常规运行；v18重放、可读门槛、fresh/升级和reader边界须隔离PostgreSQL |
| 资产/词典 | `VaultServiceTest`、`DigestServiceTest`、`VaultRefsParseTest`、`GlossaryServiceTest` |
| 成长/塔罗/成就 | `GrowthServiceTest`、`GrowthLedgerDatabaseTest`、`Tarot*DatabaseTest`、`Achievement*Test`、`AchievementBusinessIntegrationTest`、`AgentRunAchievementContextTest` |
| 模型配置 | `ModelProfileServiceTest`、`ModelProfileDatabaseTest`、`SettingsServiceImplTest` |

---

## 成就与来源接口补充

完整目录 96 枚普通章，24 项镀层。字段、普通/镀层通知精确确认、结构化活动上下文、V17升级与补发见 [成就运维](achievements-operations.md)。SSE done新增assistantMessageId，恢复接口assistant.id；总结stats.sourceRecordIds列出实际输入的原始记录（stats含metadata，前端兼容camel/snake）。记录列表新增mood/contentType真实片段过滤，可与tags和日期叠加。

## 4. 选择性索引数据库迁移与兼容回退

记录候选新增服务器生成的`indexPolicyVersion`（0/1），片段新增`embeddingEnabled`（缺失按true）、`embeddingReason`（最多200字符）；`memoryEnabled`继续独立表示AI使用授权，显式false优先。版本与当前准备策略冲突返回409并保留原稿，要求重新准备；兼容策略候选不接受跳过索引选择。开启后一次拆分分类调用返回全部片段及索引建议，不为每段追加判断请求。分类整体失败仍返回待确认的仅保存候选。

版本1有授权片段的确认事务立即设置DONE/READY/已审核，成长与待办按确认规则入账；操作卡立即完成，jobIds只表示后台索引，不延长卡片执行状态。只有授权、选择索引且非空的片段排任务；跳过段保存为not_requested，retry拒绝。后台索引失败只影响对应片段状态，不撤销授权、重置审核或清成长；版本0继续旧PENDING与失败降级行为。已审核的版本1正文即使没有记忆授权也只读。删除/撤回覆盖无向量授权片段，取消任务、递增正文版本、清向量并失效派生来源；worker读取和原子回写检查归属、授权、索引选择、删除、正文hash与任务版本。

两台开发机都使用同一份 `src/main/resources/db/migration-v18-record-selective-index.sql`；连接差异放本机配置。全新空库使用 `schema.sql`；已有 v17 库在备份后以 `psql --single-transaction -v ON_ERROR_STOP=1 -f src/main/resources/db/migration-v18-record-selective-index.sql` 升级。v18 可重放，不修改历史正文、授权、向量和状态；旧记录默认 `index_policy_version=0`，旧片段默认 `embedding_enabled=true`。已有库不要以重放全量 schema 代替迁移。

低于 v17 的已有库须先按编号顺序完成尚未执行的历史迁移：v3授权 → v4归档依赖 → v5持久向量队列 → v6操作卡 → v7待办直接操作 → v8记忆状态 → v9成长 → v10每日记忆 → v11 Agent视图 → v12塔罗 → v13计划改待办 → v14塔罗v2 → v15模型配置 → v16成就 → v17成就进阶，再执行 v18；更早结构先按 `migration-v2.sql` 的入口说明处理。`backend-release.sh` 保留 v2/v13 原有入口，在备份后、切换代码前执行 v18；其发布前提检查覆盖记录/片段字段、v17新增表的全部列、v17新增或替换函数、索引与启用触发器，以及v11原有8个视图的列面和security_barrier；缺失时停止，不自动补跑历史迁移。仓库当前没有迁移版本台账，这些检查只证明当前具体结构满足发布要求，不能证明历史脚本执行顺序或回填已完成；历史升级仍须核对各机迁移执行记录。v18 后不要重放 v11 的旧视图定义，它会尝试删除已追加的视图列。

`record_memory_is_complete` 保持原规则；新增 `record_ai_is_readable` 对版本0委托旧规则，对版本1检查用户来源、未删除、DONE、已审核、处理授权、READY及至少一条同用户授权非空片段，不等待向量。`mirror_ai.record_chunks` 内联相同权限分支，保留 `security_barrier`、用户归属连接和旧7列的顺序，末尾追加 `embedding_enabled`、`embedding_status`、`index_policy_version`。reader继续只读原有8个视图；迁移不扩展基础表授权。

普通日记查询、词典统计、日报、画像、塔罗与镜子材料使用可读门槛并逐段核对用户及授权；关键词只搜索片段和标题，不搜索整篇原文。结构化及关键词检索按记录时间、记录 ID、片段 ID 倒序稳定分页；向量检索另要求该片段启用索引、状态 ready 且有向量。镜子回看先选窗口内最近片段，按原顺序发送并执行条数、单段和总字符预算，快照记录实际保留片段及记录的来源。`GenerateProfileRequest.records=16` 的字段存在性及旧端兼容见 [gRPC 契约变更登记](shared-protocol.md)。离线重建仅重建可读且启用索引的 ready 向量，不重新排队或处理主动跳过的片段。

目标库先应用 V18，再部署默认启用 `record-memory.selective-index-enabled` 的版本。回退使用本次兼容代码关闭开关，关闭只影响未来候选；已持久化版本1仍按新规则可读。不能直接回退到不认识版本1的旧二进制，也不删除原始日记、授权或历史向量作为回退步骤。发布脚本自动切回上一产物前，须确保该上一产物也已支持版本1。

隔离数据库测试需显式设置 `MIRROR_TEST_DB_URL`、`MIRROR_TEST_DB_USERNAME`、`MIRROR_TEST_DB_PASSWORD`，运行 `mvn "-Dtest=RecordSelectiveIndexingDatabaseTest" test`。数据库须预装pgvector；reader用例要求预置且可 `SET ROLE` 的 `mirror_ai_reader`，不创建或修改集群角色。测试仅在随机 `test_selective_*` / 对应视图schema建对象，读取 `deploy/agent-reader-role.sql` 的精确SELECT授权子句后映射到测试视图，检查完整夹具中每张基础表均无SELECT且全部可SELECT关系恰为该8视图；全部在事务结束回滚，不会改真实 `mirror_ai`。完整角色收紧脚本另在隔离部署验证中执行。未设置DSN时数据库用例跳过，不能视为迁移或权限验收通过。


## 记账与愿望接口（2026-11-13）

`/api/ledger/categories` 读取/创建分类；`records` 按 start/end/q/limit 查询并创建账目，`records/{id}` 查改删，`records/{id}/flows` 追加当天流水。流水性质为 EXPENSE、INCOME、RECOVERY，上海自然日校验，历史流水只读。RECOVERY 冲减原消费归属期，现金流仍按实际到账日展示。

`brief` 汇总已确认账目，`export?format=csv|json` 按发生日导出，`recognize` 接收 vaultItemId 返回可编辑候选。`diaries/{diaryId}/records` GET/PUT 双向关联。`wishes` 支持普通/周期愿望，金额可调、规则固定，`wish-events` 查询达成快照；`recurring` 创建周期规则，`recurring/due/{id}/confirm|skip` 决定本期候选，确认才入账。

AI 发起写入使用 `ledger.create` 操作卡，Graph 查询使用 `ledger_summary` 和 `list_ledger_flows`。截图协议为 `mirror.LedgerVision/Recognize`。Java 保留当日和用户归属校验，重复确认只落一份账目。模板随记明确采用 index_policy_version=1、READY、已授权及 embedding_enabled=false，直接可查询；含用户正文时沿用现有记录审核和独立索引选择。

迁移顺序现为 v18 → v19-ledger → v20-ledger-planning，schema.sql 同步最终结构。发布脚本先备份再原子重放迁移，reader 增加 ledger_cashflows 视图读取权限。当前选择性索引二进制兼容边界继续适用，回退时保留新增表。


提交信息含 `[skip deploy]` 时，发布脚本在创建发布目录、执行迁移、同步代码或重启服务之前退出。用于只推送代码的同步提交。需要发布该版本时，后续提交不带此标记再走正常发布流程。

## Android 客户端来源

Android Capacitor 客户端从 `https://localhost` 发起跨域 API 请求，使用现有 Bearer Token。Spring 的 CORS 路径相对于 `/api` 上下文，允许预检并向客户端暴露导出的 `Content-Disposition`。若网关终止 TLS，配置后端的 `MIRROR_WEB_ORIGIN` 为 H5 的公开来源，包含协议与非默认端口。

## 日记回忆开发诊断

B 开启 `MIRROR_DIARY_RECALL_DIAGNOSTICS_ENABLED=true`，AI 开启 `MIRROR_DIARY_RECALL_DIAGNOSTICS=true`。本人可读取 `GET /mirror/runs/{runId}/diary-recall-diagnostics`。返回类型、日期、候选及已读片段 ID 和结果，按当前授权裁剪。本人读取会话详情时，已关联运行的回复带 `runId`。没有回忆轨迹时，前端通过普通运行状态接口读取 `status`、`outcome`、`stopReason` 和 `errorCode`。F 仅在本地开发且设置 `VITE_DIARY_RECALL_DIAGNOSTICS=true` 时展示诊断入口。

### 五维首次设置

应用 V24 后，GET /growth/axes 返回 configured、version、locked、axes 和 config。configured=false 时 axes 是可供选择的预览，version 为 0。PUT /growth/axes 保存完整五维并启用；首次保存也可以使用未修改的经典预设。日记准备未设置时不给模型成长维度，不影响正文和待办建议。手动成长入账要求已启用。V24 保留旧自定义与成长账本，只有自动默认定义且无账本的账号需确认一次。
