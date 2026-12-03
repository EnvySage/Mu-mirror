# Mu-mirror-B 文档索引

当前真相只维护 `PROGRESS.md`。其他文档分三类：当前参考、模块运维、历史归档。与代码冲突时，以代码为准并回来更新本索引和 `PROGRESS.md`。

## 当前文档

| 文档 | 用途 |
|---|---|
| [README](../README.md) | 快速开始、架构、部署 |
| [PROGRESS](PROGRESS.md) | 当前模块状态、对话链路、数据模型、已知风险 |
| [日记记忆系统整顿归档](archive/plans/2026-11-28-diary-memory.md) | 原文回忆、日记整理、词典修订与画像的原实施计划，附[验收与回退清单](archive/plans/2026-11-28-diary-memory-acceptance.md) |
| [REFERENCE](REFERENCE.md) | REST API、关键配置、测试地图 |
| [今日自律实施归档](archive/plans/2026-12-02-daily-discipline-implementation.md) | V25 数据、日历与聊天实施顺序 |
| [LOCAL-ENV](LOCAL-ENV.md) | 两台机器的端口、数据库、本地覆盖与同步流程 |
| [ONBOARDING](ONBOARDING.md) | 接手路线：从对话链路开始读懂系统 |
| [shared-protocol](shared-protocol.md) | gRPC 契约变更登记，改 proto 必须更新 |
| [agent-v2-rollout](agent-v2-rollout.md) | Graph 单链路发布、只读角色、验收及配套回滚 |
| [achievements-operations](achievements-operations.md) | 成就 V16/V17 升级、接口与维护 |
| [成就四批实施归档](archive/plans/2026-11-12-achievement-implementation.md) | 已完成四批的范围与历史验收 |
| [achievement-plating-rules](achievement-plating-rules.md) | 24 项隐藏镀层内部规则（不导入前端） |
| [decisions-achievements](decisions-achievements.md) | 成就方案裁决与维护约定 |
| [tarot-operations](tarot-operations.md) | 塔罗发布、迁移与回退 |
| [model-profiles](model-profiles.md) | 模型档案 V15 接口与行为 |
| [AI 用量与桌宠运维](ai-usage-pet-operations.md) | 用量口径、桌面入口、V21 升级与回退 |
| [AI 用量桌宠设计归档](archive/specs/2026-11-14-ai-usage-desktop-pet-design.md) | 第一版已完成的需求与交互设计 |
| [AI 用量桌宠实施归档](archive/plans/2026-11-14-ai-usage-desktop-pet.md) | 三端契约、阶段存档与验收；当前状态见 PROGRESS |
| [record-category-migration](record-category-migration.md) | plan→todo 分类迁移 |
| [record-memory-tiering-plan](record-memory-tiering-plan.md) | 选择性索引行为契约：已授权日常可查询但不建向量，索引状态与授权、成长、待办分离 |
| [选择性索引实施归档](archive/plans/2026-11-12-record-selective-indexing.md) | 已完成实施步骤与历史验收；当前状态见 PROGRESS |
| [HISTORY](HISTORY.md) | 已归档设计与一次性记录的一页摘要 |
| [archive/](archive/) | 历史设计、specs、reports、已完成计划与旧 sprint 文档 |

## 维护规则

1. **代码优先**：文档与实现冲突时，以当前代码为准。
2. **一处维护**：当前状态只写 `PROGRESS.md`；API/配置/测试写 `REFERENCE.md`；历史细节放 `HISTORY.md` 或 `archive/`。
3. **完成后归档**：一次性任务书、诊断、联调记录、完成态计划移入 `archive/`，不要留在 `docs/` 根目录。
4. **文件大小**：pre-commit 对超过约 20KB 的文本文件给出提醒，不阻止提交；按职责评估是否拆分，文档同步门禁继续生效。
5. **新克隆**：运行 `git config core.hooksPath .githooks` 启用钩子。
6. **文档门禁**：pre-commit 会拦截“高风险改动但没有文档改动”的提交；紧急情况用 `SKIP_DOC_CHECK=1`，并在提交说明里写明原因。

## 变更与文档对应

| 改动类型 | 同一提交必须更新 |
|---|---|
| Controller / API / SSE 事件 | `REFERENCE.md`；模块状态变化再更新 `PROGRESS.md` |
| `schema.sql` / 新 migration | `PROGRESS.md` 数据模型；相关 `*-operations.md` |
| `application*.yml` / 配置项 | `REFERENCE.md`；本机差异写 `LOCAL-ENV.md` |
| 模块完成、上线、回退 | `PROGRESS.md`；对应计划/运维文档 |
| 一次性任务、诊断、联调记录 | 完成后移入 `archive/`；长期结论写 `HISTORY.md` |
