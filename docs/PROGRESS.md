# Mu-mirror-B 当前现状（唯一维护文档）

> **最近更新于 2026-12-06**（日记 Markdown 与图片）

> 核对方式：逐项对照 `src/main/java`、`src/main/resources`、`src/test/java` 与当前工作树，**不沿用旧进度文档的结论**。
> 维护约定：项目只维护这一份"当前真相"。其他文档要么是专题说明，要么是历史决策记录；与代码冲突时，以代码为准，并回来更新本文件。
> 旧进度文档与 `docs/archive/HANDOVER-2026-09-06.md`不再作为进度依据。

---

## 日记 Markdown 与图片（V27，2026-12-06）

日记原始输入支持 Markdown 和私有图片。写作页面可压缩上传，并将原图和缩略图保存在记忆资产。仅保存的日记可继续编辑，AI 审核确认后正文和图片锁定。图片出现在原始输入与资产页，AI 分段、日报、画像和检索均按文字处理。资产列表会为日记图片带上来源日记的 ID、标题和北京时间日期；标题取第一行非空文字，忽略图片标记和常用 Markdown 块前缀。尚未随日记保存的草稿图片不出现在资产列表，避免编辑中的图片提前混入资产页。删除已保存日记会让其索引失效并解除图片关联，图片可继续从资产页访问。接口及迁移见 [参考](REFERENCE.md)，界面见 [记录流程](../../Mu-mirror-F/docs/record-workflow.md)。

2026-12-06 已在本机新建的 V27 库上完成三端全链路验收：浏览器压缩上传、仅保存、AI 整理、审核确认、详情 Markdown、资产缩略图与回源、移动端列表、删除日记后解绑及图片清理均通过。同日晚间先备份生产库并克隆演练，重复执行 V27 验证幂等，再以单事务应用到生产；随后部署后端、AI 和前端 release `20261206-213333`。线上探活正常，`mirror_ai.vault_metadata` 继续排除日记图片。

## 今日自律（2026-12-02）

V25 增加每天任务的生效版本与当日快照。日历提供完整清单，记录写作区、镜子和每日总结提供摘要。北京时间跨日立即只读。过去缺失的每天项由版本补齐，保留已勾选或跳过的数据。聊天可查单日清单和准备当天勾选操作卡，确认时检查日期、任务版本和账号归属。接口与初始化见 [参考](REFERENCE.md)，实施步骤见 [归档](archive/plans/2026-12-02-daily-discipline-implementation.md)。

隔离 PostgreSQL 已验证新库初始化、V24 升级、V25 重放，以及应用启动补齐两天未打开的清单。可控时间用例覆盖零点切换、跨日确认拒绝、并发标记、快照标题、归档重放及账号隔离。Java Maven 606 项、AI pytest 804 项、前端 162 项全部通过。前端生产构建、两仓 proto 对比、AI 部署副本同步和发布脚本语法检查通过。

本机 Chromium 用 1440 和 390 像素窗口验证了新增、跨会话读取、刷新、两种标题范围、当天跳过、真实 409 提示、迟到日期响应、历史只读、三处摘要跳转和聊天卡确认。Java、Python、PostgreSQL 均使用隔离实例。意图识别使用本地固定响应模型，观察到真实 Graph 工具读取、同名澄清、确认、取消、重放和撤销勾选。真实模型措辞与实体移动设备仍待人工复验。

## 日记固定分段重新分析（2026-12-06）

待审核日记支持合并相邻片段和编辑正文后按固定分段重新分析。Java 在同一候选上升版，Python 检查分析结果与输入片段一一对应。失败时保留编辑后的候选供重试，分析完成后由用户确认。交互见 [前端记录流程](../../Mu-mirror-F/docs/record-workflow.md)。

确认保存的日记沿用候选创建时间作为记录时间，隔天确认仍归到写完的那天。记录提交后异步重生成写作日的每日总结；今天写的日记不触发，避免提前生成未完成的日报。重生成在事务提交后执行，串行线程池 `diarySummaryExecutor`，失败只记日志。

对话加入快捷入口标记 `quick_action`（record/ledger/discipline）。勾选自律由 AI 读取当天清单后直接调用 `apply_discipline_completion` 批量写入，不再走正则标题匹配或待确认卡；Java 校验标题、日期和版本，整批事务提交。写成功的 AI 回复携带今日清单卡标记，前端显示可交互的当天清单，跨零点隐藏；今天全部完成时不出卡，成就暂不统计自律。

一轮仍只准备一张确认卡。用户一句话里还有第二个明确动作时，意图生成一句 `follow_up` 追问并附在当前回复后；下一轮用户同意或补充信息时，意图按历史执行第二件事。追问文案不持久化，隔多轮可能失效。

用户明确说“记住…”时，意图现在会准备 `memory.accept` 卡；确认后聊天记忆立即生效并出现在聊天记忆面板。普通闲聊不自动生成记忆。

登录 Token 改为滑动续签：有效期仍为 24 小时，但带 Token 的请求在剩余不足 12 小时时通过响应头下发新 Token，前端替换本地值。只要持续使用就不会过期，连续 24 小时无请求才需重新登录。

## 日记回忆、整理与移动界面（2026-11-28 至 12-03）

V24 将五维的明确启用与默认预览分开。进入镜子时，未设置账号可选预设、自定义或稍后再说。读取与跳过不激活五维。日记和手动入账由后端核对启用状态。未设置时正文可整理、保存，旧草稿不会偷偷入账。已有自定义或历史贡献的账号保留成长定义及账本。隔离库验证 V24 重放，浏览器验证设置前无五维建议、设置后有五项待采纳建议，确认才入账。

写作弹窗可按账号恢复此浏览器的未提交草稿。模型缺失时保留原文，用户可改选仅保存，或从模型中心返回续写。新日记的两种保存方式复用操作卡提交标识。隔离浏览器在桌面和 390px 手机入口验证了刷新恢复、账号隔离、配置往返、请求回执丢失后沿用原标识，以及成功提交和显式放弃后清理。前端 158 项通过、生产构建通过。

新增 11 组日记作者验收样例，覆盖整理、日报、词典、聊天承接、引用和撤权。支持按同一份资料进行 A/B 盲评，使用独立身份表，未采集结果单独标记。隔离库验收了固定日期资料可重复写入，以及仅保存记录不进入 AI 授权视图。真实模型试跑 organize-turn，17.3 秒生成正文候选，原始输入完整保留，但午饭吃晚与多出时间练琴被分成两个片段，未通过因果需同段的硬条件。作者评分仍待本人填写。入口见 [日记作者验收](../../Mu-mirror-AI/eval/diary_author/README.md)。

日记审核使用两个独立阶段，模型沿用渠道的思考设置。正文生成后立即可编辑和确认。待办和成长建议按已有配置、待办候选生成，建议失败不影响正文。迟到任务只可更新同版本的待确认草稿，不能覆盖已编辑、确认或取消的版本。正文失败保留原文，可重试或仅保存。确认结果未知、正文或建议失败时均显示对应 toast。

12 月 2 日在本机通过 7863 对合成日记实测，提交 12.4 秒后正文可审、54.3 秒后五项建议返回，保留了“因太重没有买”的事实。Chrome 使用故障夹具通过先保存后丢弃迟到建议、建议失败可继续审核、确认失败保留草稿、正文失败转仅保存，以及重试继续请求 AI 等检查。实测时长为单篇样本。

早期对照中，日记整理的单段与拆分请求显式关闭扩展思考，保留完整 JSON 输出额度和原先的 120 秒分类超时。隔离环境通过 7863 使用同一个 DeepSeek Flash 模型和合成日记对照，默认非流式为 91.4 秒，低推理档为 95.9 秒，关闭扩展思考为 6.7 秒，关闭后两段原文均可对齐。另从前端接口提交两条合成日记，9.6 秒和 6.6 秒后就绪，均保留原始输入并返回五项成长建议。用 Chrome 实点写日记，5.4 秒后列表出现可审核卡片。测试候选已撤销。AI 全套 794 项通过，含 PostgreSQL 集成用例。以上为本机短日记样本。

Graph 增加日记细节取证策略，唯一候选可自动读已授权正文。细节回答在发布前校验逐字引文，支持定位后半段，当前授权变化时停止复用该段。Java 恢复、重放与会话历史会重新检查日记出处。启用开发配置后可凭 run ID 核对候选、实际页与最终引用。默认回忆策略仍为 baseline。

新账号只配置聊天模型时，缺少 Embedding 模型的 Graph 请求会继续走已授权的日期和关键词检索。隔离环境通过了真实模型聊天和后半段原句回链。

12 月 1 日联调修正了回忆引用的行内显示与跳转。会话回放统一按消息 ID 排序。Graph 将单纯回应上一轮的消息作为普通对话，明确补查细节时继续读取授权正文。用隔离账号和真实模型跑通试相机、确认买牛奶地点、追问相机品牌三轮，验证了来源跳转与刷新回放。

12 月 3 日恢复手机底栏「新建」的写日记和记账选择。Graph 支持明确提出记日记并附正文，也支持在询问要记录什么后直接补正文。两条路径都保留原文段落并生成待确认卡。回忆诊断保留历史回复的运行编号，未触发检索的轮次也可查处理结果。使用本机现有日记库的测试账号和真实模型验证了上述两种候选、原文保留及历史诊断接口，测试候选已撤销。手机底栏两个入口和刷新后的诊断显示通过 Chromium 验证。

手机记录页采用紧凑的日期分组列表和底部筛选面板。日历首屏可查看所选日期内容，镜子首页可直接进入近期状态、历史和成长。审核台显示整理失败或仅保存的原文和后续操作，记录确认或仅保存后列表立即同步。交互及浏览器验证见 [前端界面说明](../../Mu-mirror-F/docs/ui-redesign.md) 和 [记录流程](../../Mu-mirror-F/docs/record-workflow.md)。

12 月 3 日修复聊天谈到占卜运气时漏取当天已抽牌的情况。情绪表达也可带上当天最近的一张牌，模型先回应感受，贴合时可顺带一句。明确问日牌或问题牌时按类型取牌，主动提及每会话每天最多一次。Java 用现有日记库验证了原对话措辞可读取当天实际牌面以及情绪回合的次数限制，验证事务已回滚。Python 测试确认牌面只进入回复上下文。

本次合并验收中，Java 616 项、AI 796 项、前端 162 项通过，前端生产构建通过。AI 有 18 项需另行配置测试依赖，当前跳过。8 份共享 gRPC 定义的消息和服务描述一致。Java 数据库用例在现有容器的隔离库中运行，常用日记库保留原有数据及 V25 结构。

日记列表优先显示已确认文字。审核草稿只接受保留原字词和标点的分段建议，用户可以对照采纳。设置页的「个人词典」管理词条，「镜子的记忆」提供聊天记忆管理入口。V22 将词义修订存入待确认操作卡，保留用户确认过的版本及生效区间。修订和历史查询都检查当前日记授权及正文版本。来源无法核实的旧词条留给本人重新确认。

V23 把日报绑定到实际读取的片段及正文版本。来源撤权、正文更正或来源不可核实时，日报读取与会话复用按当前授权筛除受影响内容。单条短记录直接采用确认稿，其余调用专用日报提示，含追问的生成结果不会覆盖已有日报。日报停产向量，画像 prompt 使用当期已授权材料和实时业务状态。空库和 V21 升级库均跑过来源、版本及撤权断言，V22/V23 已在临时库重复执行。

合并前在同一 PostgreSQL 实例的两个隔离库验证了 V25 新库、V21 升至 V25，以及 V22–V25 再次重放。两条路径的表、列、约束、索引、触发器及函数签名一致，来源与撤权夹具通过。测试 reader 可读 11 个允许的视图，基础表可读数为 0。只读检查确认本机手工联调库已有 V22–V25 结构。另一台机器和生产以各自实查的迁移状态为准。

12 月 1 日用 `cn:deepseek-v4.1-flash` 在同一隔离账号下对照四种合成题型，每个策略每题各跑三次。基线通过 8/12，候选通过 12/12。基线三次都说对了后半段的原因，三张引用卡均未定位实际原句。候选在后半段引用、正文无原因、同名歧义及指定日无记录四类均为 3/3。细节读策略使用用户明确指定的筛选条件，工具定位到候选后由程序补读正文。候选完整耗时中位数 8.6 秒，基线 24.4 秒，两轮并发安排有差异。

B 594 项、AI 788 项、F 149 项通过，F 构建通过。浏览器连真实三端验证了轻整理采纳与保留原文、聊天引用打开和刷新撤权、手机词义确认及迟到修订失效。短日报逐字等于确认稿，长日报经真实模型复测生成两段具体事实。两次撤权后，日报接口和记录详情均隐藏旧派生内容。隔离环境也核对了数据库只读角色及拒绝回退到不兼容 V23 的产物。作者盲评、其它机器升级与线上放量待验收。

## 生产 H5 与 Android 内测发布（2026-11-20）

H5 通过 IP 的 HTTPS 端口 10000 提供，原 HTTP 入口重定向。证书由 `mirror-ip-certificate.timer` 检查续期，Certbot 模拟续期通过。生产库升级前完成快照备份及副本演练，按顺序在单事务应用 V15–V21，Agent 只读角色继续可访问视图。线上 Java 对话使用 `graph_v2`，用户范围为 `*`，Agent 保持实际的内部端口 10005。

演示账号含 48 条合成记录、待办、账本、愿望、镜子快照和示例对话，账号的模型和密钥留空。Android 内测包使用同一 Vue 源码与真实生产 API，WebView 来源及对外站点来源的配置见 [REFERENCE](REFERENCE.md)。

同日补录塔罗 V14。旧库已有塔罗表，但缺少每日抽牌和问题牌的正逆位字段。生产补迁前按相同备份流程演练，并保留历史牌及日期。新版 Jenkins 发布脚本重放 V14 和 V21，旧服务器脚本需核实目标库的迁移状态。

## 对话统一使用 Graph（2026-11-26）

新 `/mirror/chat` 请求固定走 `graph_v2/live`，清除 Legacy 对话编排与影子调度。历史 run 和会话保留。AI 整理默认支持整篇日记多段拆分，用户确认前可按片段选择是否索引，确认后的内容沿用只读规则。生产发布须先启用 Graph gRPC 与只读视图，见 [发布与回滚](agent-v2-rollout.md)。

隔离 PostgreSQL 联调以测试模型完成 Graph 流式回答及日记操作卡全流程。两段正文入库，按手工勾选只生成一条索引任务，确认后编辑请求被拒绝。后端全量验证覆盖 591 项，修正 Graph 成功事件断言后 57 项相关回归全部通过；AI 773 项、前端 138 项测试及构建通过。真实模型质量和目标环境容量仍需部署验收。

前端审核支持逐段切换、直接切换联想索引、同一行调整成长分数与填写依据，以及从固定顶栏放弃候选。1440px 桌面、390px 手机及 481×461 矮屏已用本地测试模型联调；验证分段编辑、索引选择、成长入账和放弃确认。界面与操作详见 [前端记录流程](../../Mu-mirror-F/docs/record-workflow.md)。

## AI 用量从弹窗拆为速览与独立页面（2026-11-14）

按用户验收反馈移除原用量大白弹窗：桌宠「用量」改为 300px 深蓝非模态速览，不遮罩、不模糊、不锁页面焦点。展示上海今日 Token/积分、已确认请求、最近三次调用与未知/不完整提示；点击外部、Escape 或换页关闭。完整累计统计、周期/功能/厂商/模型筛选、分页和请求回执放在 `/ai-usage` 独立页面。桌面双列、手机纵向报表，模型中心两端均有入口；手机仍不挂载桌宠。

气泡和记录进入 `?task={id}` 明细路由，支持刷新、历史前进/后退、返回和失败重试。保留服务器合计、积分十进制精度、账号与查询失效门禁；草稿拒绝导航时仍保留速览。没有后端/AI 业务代码或数据库变化。前端 138 项测试、构建、新用量页面与既有用量/触边/抓取/聊天隔离浏览器回归通过；隔离账号只读复验真实汇总、明细和手机界面通过，新增模型调用 0。先在旧弹窗观察到遮罩断言失败，再完成改版。说明与截图见 F `docs/ai-usage-pet-ui.md`、`.verify/usage-page/`；真实积分仍未提供，以契约夹具验证。

## 桌宠抓取、恢复与真实触边弹射（2026-11-14）

单击回看当前账号最近一次用量任务，气泡可进明细；1.6 秒内连点改为八角色各自的性格台词。按用户最新验收反馈去除立绘焦点框；原地按住 220ms 后持续压扁、橡皮音渐进升调/加速，不会自行发射，只有松手才弹射。最新修复按可见立绘的 Alpha 轮廓接触真实窗口边缘后反射，碰撞间保持方向；缓动只改变速度，终点自然落在反射轨迹的可停留区域，不再空中随机转弯/最后跳到独立目标。每次强制渲染贴边帧以避免 RAF 跳帧掠过，飞行保持稳定朝向和尺寸，保存本账号位置。移动超过 6px 转拖动，Escape、失焦、隐藏、弹窗、窗口变化、切账号和卸载取消彩蛋与声音；减少动态效果时省略全屏飞行。详细规则见 F `docs/ui-redesign.md`。

新增飞行中按下即接住、可保持按住拖走、松手只放下并保存位置；旧 RAF 带 generation 门禁，捕获后不能继续推进。撞墙确认贴边后再作短暂法向挤压和两颗小星星，按真实速度调整力度/实际音量。按压有八角色三级抗议；落地先晕倒、再晃头/揉脸恢复，高红温 Grok/Gemini 可短暂闹脾气，点击优先安抚。旧恢复计时器会被新动作、弹窗、隐藏、切账号、Escape 或卸载作废。真实新用量气泡加接小票过渡，手动回看不重放；系统减少动态效果时省略装饰动画。本轮复用既有素材，不新增图集。

通过内置 imagegen 对原有八角色各新增 2×2 透明反应图集，共 32 帧：不满、生气、红温、晕倒。按压逐级红温，飞行及落地短暂晕倒后恢复。原八帧图集保留，新增素材、提示词及尺寸/哈希清单在 F `public/pets/`，约定见 F `docs/pet-assets.md`。

功能只涉及前端与文档，无接口或数据库变化。137 项前端测试及生产构建通过，完整用量浏览器回归通过；玩法浏览器验证超过旧自动发射时间仍持续蓄力/发声，松手后真实反射飞行、多次可见贴边接触（误差小于 0.02px）、落点保存、落地无额外旋转、各类中断和账号隔离。八套图的加载/透明背景/切帧及真实音频节点的持续升调、离线波形通过，页面错误 0。隔离测试账号真实页面复验最近用量、台词、按住不自发射、松手反射落地通过，新增模型调用 0。新增回归已观察到旧曲线实现的中途转向/非真实边界错误，再修正通过；八角色轮廓与窗口接触逐帧检查见 F `AGENTS.md` 的门禁。最新证据在 F `.verify/pet-play/` 与 `.verify/usage-pet/wall-*.log`，真实贴边帧为 `exact-wall-contact.png`。

本轮新增完整抓取浏览器验收：先观察飞行不可抓取失败，再实现通过，并发现/修复通用按钮 active 缩放造成的抓取偏移。实际抓取/拖放、放下不再发射、三级抗议、真实音频包络随速度变轻、晕倒/恢复/闹脾气/安抚、旧恢复/账号/Escape 中止和接小票均通过；原用量完整流程、真实触边回归、聊天账号隔离复验通过。另以真实隔离账号复验捕获放置与自然恢复，模型调用 0、页面错误 0。最新证据在 F `.verify/pet-catching/` 和 `.verify/usage-pet/catch-*.log`。

## 桌宠快捷入口收敛（2026-11-14）

按用户验收反馈移除立绘上方的大白色菜单，改为悬停/键盘聚焦显示的五个 28px 侧边图标按钮：用量、换角色、账本、模型设置、收起，靠左时换到右侧。气泡贴近立绘，顶边位置为按钮让出间隔。128 项前端测试、生产构建和桌宠全流程浏览器夹具通过，包含按钮几何、气泡关闭、路由草稿保护和移动端隐藏；本轮没有模型调用、后端代码或数据库变更。行为与实际效果见 F `docs/ui-redesign.md` 和 `.verify/usage-pet/compact-toolbar-detail.png`。

## 对话账号切换残留修复（2026-11-14）

用户复现从桌宠测试账号切换另一账号后仍显示旧对话，点历史才更新。根因为前端 Pinia 对话状态跨路由保留，退出未清空，`hasLocalChatActivity` / 旧消息使新账号自动恢复跳过；没有发现本次会话接口越权返回，真实双账号请求确认他人会话被拒绝。

前端现在在账号/凭证变化时同步清空消息、草稿、会话列表、当日摘要、恢复与重试状态，并中止旧流；所有对话异步返回按登录轮次作废，会话存档键按用户隔离。旧页面等待发送失败后也不能把旧草稿重新写回新登录。同一登录内离页再回来仍保留草稿。操作卡历史兼容加载使用相同有效性门禁。

本轮前端 128 项单测、生产构建通过；九项账号回归覆盖同步清空、迟到历史/列表/当日响应、发送前账号变化、流式迟到、同账号保留、凭证移除、存档键和自动恢复并发。真实浏览器在同一 SPA 完成测试账号 A→退出→B→退出→A，自动清空/恢复、后端会话归属校验和延迟响应草稿门禁通过，页面错误 0；延迟边界由单个当日会话夹具控制，其余登录/历史为真实接口。本次未调用模型、未变更数据库结构。行为与复验入口见 F `docs/model-center-mobile-chat.md`。

## AI 用量与桌宠（2026-11-14，本机第一版验收完成）

V21 新增 `ai_usage_tasks` / `ai_usage_invocations` / `ai_usage_attempts`，同步新库 schema。三个 gRPC 客户端的全部非 Embedding 入口绑定可信 owner、场景、模型/渠道快照；legacy 聊天规划与回答共用 run UUID，graph_v2 和 shadow 分开归集，后台和模型连接测试也统计。回执独立事务、幂等保存，缺失 trailer 不伪造物理请求；过期 pending 显式转统计不完整。当前用户汇总、游标分页任务和安全明细 API 已实现，积分按渠道/单位用 NUMERIC 精确累加，周期按上海日期。

审查修正已补齐：记录确认的多个片段补分类共用一个任务，业务回滚仍保留两次实际回执；崩溃后所有 RPC 已结束的未收口任务在空闲 20 分钟后按最后 RPC 完成时间收口，不改写已知覆盖率。保存档案的草稿连接测试先核对归属，再显式绑定该档案；未保存草稿保持无档案。部分回执缺少 total 时，汇总计入已知 input/output 下界，原始 total 保持 null，缓存和思考细项不重复加总。任务 complete 只表示用量已归集，不宣称业务操作成功。

隔离验证库为 `codex_assistant_growth_test_usage_20261114`，V21 连续执行两次通过；`codex_assistant_growth_test_usage_fresh_20261114` 从完整 schema 新建通过。根任务另行备份并升级本机 `mu_mirror_debug_20261114`，原 `mu_mirror` 未改。匹配三端已启动并完成真实模型/API/浏览器验收；这不代表另一机器或生产已升级。

八角色半身透明图集各含八种表情；桌面端自动跟随厂商或手动固定，未知回退 DeepSeek。桌宠支持本地互动、拖拽、用量面板及账本/模型设置快捷路由。移动及宽触屏不挂载桌宠。临时弹窗关闭后恢复未读提醒，真正离线仍重建通知基线；账号切换及旧轮询有 generation 门禁。

最终验证：AI 全量 878 通过、无跳过，根任务复核 61 项用量专项；前端 119 项通过、构建及浏览器夹具通过。根任务使用用户授权的本机模型完成同步探针与流式聊天，首轮 3 次请求/2 项任务/8428 Token 的唯一回执与汇总一致；真实浏览器追加调用后累计 13593 Token、5 次请求、4 项任务，未知与不完整均为 0。账号隔离、本地互动零新增调用、八角色、厂商筛选、路由与手机隐藏通过，页面错误 0。真实积分平台未提供，积分分支使用契约夹具验证。证据在三仓外 `own/backups/usage-pet-v1-20261114/verification/`，失败轮次与最终通过均保留；运维见 `ai-usage-pet-operations.md`。

后端全量 `mvnw.cmd -q test` 最新退出 0：674 项全部通过，0 失败/错误/跳过；根任务准备独立 `mirror_ledger_planning_test` 后，此前跳过的 3 项账本用例也已执行通过。用量专项 21 项全部通过，包含真实 PostgreSQL、本地 gRPC、全部非 Embedding 客户端入口、相同配置不同档案的并发归属、记录多片段归集与回滚、崩溃收口、部分 Token 下界及共享模型名夹具，以及 `/tasks` 与 summary 相同的上海周期/日期筛选、范围内分页、非法参数和归属隔离。任务列表未传 period 仍缺省 all，供最近任务轮询。Windows 发布前提测试优先使用已安装的 Git Bash，避免误调系统 WSL 启动器。最新证据在 `.verify/ai-usage/usage-reviewed-full-suite.log`；测试用数据库与应用上下文均显式指向上述安全库。

## 1. 项目定位与系统边界

「AI 日记镜子」：用户随手写记录，AI 拆分、分类、打标签；用户审核确认后，片段进入 pgvector 检索与画像；对话时由 Agent 按需调用只读工具，再用有证据的材料回答。

```
Vue 3 前端（Mu-mirror-F）
        │ HTTP /api，JWT
        ▼
本仓 Mu-mirror-B（Spring Boot，端口 9050）
        │ SQL
        ├──────────────► PostgreSQL + pgvector
        │ gRPC
        ├── 10003 ────► Mu-mirror-AI 业务推理（分类/Embedding/Chat/画像）
        └── 10004 ────► Mu-mirror-AI Graph 对话 Agent（部署时启用）
```

**分工原则**：Java 管数据、权限、业务状态与工具执行；Python 管纯推理，不连业务库。用户自己的 LLM / Embedding 配置存在 `user_settings`，随每次 gRPC 请求下发。

---

## 2. 技术栈与运行

| 层 | 事实 |
|---|---|
| Java | **17**（`pom.xml`） |
| 框架 | Spring Boot **3.5.16**、Spring Security、Spring Web |
| 持久层 | MyBatis-Plus **3.5.5**（注解式 Mapper，无 XML 业务 SQL）、Druid 1.2.25 |
| 数据库 | PostgreSQL + pgvector 0.1.6（向量 1024 维，HNSW cosine） |
| gRPC | 1.68.0（netty-shaded）、protobuf 3.25.5 |
| 认证 | JWT（jjwt 0.12.3），24 小时 |
| 文档 | springdoc-openapi 2.9.0 + Knife4j 4.4.0，`/api/doc.html` |
| 文件解析 | PDFBox 2.0.29、POI 4.1.2 |
| Redis | **未使用**，旧配置里的 Redis 段落是历史残留 |

**运行事实**

- 端口 `9050`，上下文路径 `/api`。
- 默认 profile 是 `prod`；仓库没有完整的 `application-prod.yml`，本地必须用：
  `mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=dev`
- dev 数据源：`jdbc:postgresql://localhost:5432/mu_mirror`，时区 `Asia/Shanghai`。
- 旧 AI 服务默认 `127.0.0.1:10003`；Agent v2 默认 `localhost:10004`。
- 新库执行 `src/main/resources/db/schema.sql`，基线到 V27。
- 已有库按尚未执行的编号升级至 V27。连接、迁移与回退见 [本地环境](LOCAL-ENV.md) 和 [参考](REFERENCE.md)。

**测试**

```powershell
.\mvnw.cmd test                       # 大多数是 Mockito 单测
.\mvnw.cmd -DskipTests compile        # 只编译
```

需要真实 PostgreSQL 的测试会读 `MIRROR_TEST_DB_URL` / `MIRROR_TEST_DB_USERNAME` / `MIRROR_TEST_DB_PASSWORD`。未配置时部分测试会跳过；**跳过不能当作通过**。成就测试还要求库名匹配 `codex_assistant_growth_test_*` 并在随机 schema 中执行。

---

## 记账恢复（2026-11-13）

在三端最新 ai 基线上恢复 11 月 8 日记账提交，保留成就和选择性索引。账本、凭证、操作卡、随记关联、镜子事实输入、周期账单和愿望模块已接回。模板随记默认已授权且跳过向量，手写正文走现有审核。迁移使用 v19/v20，旧 v16/v17 成就迁移继续保留。恢复前分支为 backup/pre-ledger-recovery-20261113，原记账提交保存在 backup/ledger-20261108 及 own/backups/2026-11-11 的 bundle。

验证使用独立容器 mirror-ledger-recovery-20261113。v18 基线连续两次升级 v19/v20，保留成就定义与索引策略；已有周期数据库与日期测试 5 项通过，日记策略回归 1 项通过，记录审核/生命周期/镜子/操作卡 56 项通过。真实 HTTP 验证当天写入、历史拒绝、去重、随记同步、操作卡确认、周期确认、愿望规则、CSV 和用户隔离。Agent reader 的 9 个视图授权与模板随记无向量读取通过。F 的 99 项单测、构建和 Chrome 双尺寸演示流程通过。AI 799 项通过、18 项环境依赖测试跳过，真实外部模型识图质量需另行实测。数据库迁移验证仅针对隔离库。

## 3. 模块状态（以代码为准）

| 模块 | 状态 | 代码入口 / 说明 |
|---|---|---|
| 认证 | ✅ | `AuthController`，注册/登录/JWT/`me` |
| 记录与片段 Chunk | ✅ | `RecordController`；事件管道 `pipeline/`；审核、拆分、重试、日历、片段编辑；version 1 独立记录授权与逐片段向量索引，未选索引的授权正文仍可读、可结构化查询 |
| 用户设置 | ✅ | `SettingsController`；`user_settings`；API Key AES-256-GCM 加密、脱敏；`test-ai` / `test-embedding` / `test-db` |
| 模型连接档案 | ✅ | `ModelProfileController`（同 `/settings` 前缀）；`user_model_profiles`；保存与"应用"分离 |
| 镜子 / 画像 | ✅ | `MirrorController`、`MirrorServiceImpl`；累计画像、月度快照、漂移、来源 lineage、归档分页 |
| 对话 / Agent | ✅ | `/mirror/chat` 新请求统一走 `graph_v2`；旧 run 仍可读取和恢复 |
| 会话与每日总结 | ✅ | `chat_sessions`、`chat_day_summaries`；按日会话、结束日总结、失败重试 |
| 聊天记忆与遗忘 | ✅ | `chat_memories`、`chat_source_exclusions`；最多注入 5 条相关记忆；遗忘通过操作卡执行，历史原文仍可查但不再进入后续上下文 |
| 操作卡 / 助手动作 | ✅ | `AssistantActionController`；`assistant_actions`；准备→编辑→确认/取消，幂等与版本冲突 |
| 每日总结 | ✅ | `SummaryController`；01:00 Asia/Shanghai 定时，分页、缺失、回填、重生成 |
| 写作灵感 | ✅ | `InspirationController` |
| 日历导航 | ✅ | `GET /records/calendar`，按上海时区统计 |
| 数据导出 | ✅ | `ExportController`；JSON / Markdown，只导出不导入，排除向量 |
| 资产 Vault | ✅ | `VaultController`、`VaultService`、`DigestService`；PG BYTEA、magic bytes 白名单、配额、五态机、确认后才进入检索 |
| 个人词典 | ✅ | `GlossaryController`；候选/确认/忽略/抽取；仅 confirmed 词条注入 |
| 待办 Todo | ✅ | `TodoController`；registry 物化索引 + chunk.metadata 真源双写；建议需用户确认 |
| 五维成长 | ✅ | `GrowthController`；成长账本、维度锁定、手动贡献、来源追溯 |
| 塔罗 | ✅ | `TarotController`；78 张牌 v2 目录、每日抽牌、问题牌、分析版本、收藏、偏好 |
| 成就 | ✅ 四批实现与数据库验收完成 | 96 枚普通章、24 项隐藏镀层；V17、结构化可验证行为、独立通知和账号展架；升级见 `achievements-operations.md` |
| 前端 | 独立仓 | `Mu-mirror-F`（Vue 3） |
| 部署 | ✅ | `Jenkinsfile`、`deploy/backend-release.sh`、systemd、nginx 配置 |

**历史验收（2026-11-13，Graph 切换前）**：`ai` 分支已实施记录选择性索引的 AI、后端与前端适配。`legacy` 继续保留且没有自动切换对话引擎。完整后端测试、AI 全量测试、前端全量测试/构建、隔离浏览器流程、合成样例上的真实模型分类复核及 legacy/graph_v2 各 8 问真实聊天矩阵均已完成；目标运行环境配置与生产迁移仍未验证。部署目标必须按顺序应用 V18，不能把隔离测试库迁移当作生产已升级。

---

## 4. 对话功能：真实链路（重点）

### 4.1 入口与请求

`POST /api/mirror/chat`，`SseEmitter`，超时取 `mirror.sse-timeout-ms`（默认 600000 ms）。

请求体 `ChatRequestDTO`：

- `question`：必填，非空。
- `sessionId`：可空；为空时解析/创建**当天**会话。
- `requestId`：客户端幂等 ID；重连/重试必须复用，用户重新提问要生成新值。

响应不是一次性 JSON，而是 SSE 事件流。**Graph 转发以下事件**：

| 事件 | 用途 |
|---|---|
| `meta` | 会话、run、request、engine、route、累积 `tools_used`、`sourceMessageId` |
| `thinking` | 规划器/模型的思考增量（解决"黑屏等待"） |
| `delta` | 回答正文增量 |
| `sources` | 引用的日记来源 |
| `vault_refs` | 引用的资产文件卡 |
| `action_proposal` / `action_status` | 操作卡准备/状态变化 |
| `done` | 结束：sessionId、runId、requestId、engine、status、outcome、route、fallback、created_records、stop_reason、error_code |
| `error` | 失败：code、partial、message |

### 4.2 请求接纳

`AgentRunService.startOrFindRun()` 在一个事务里完成：

1. 用 `requestId` + `requestHash(question, sessionId)` 做幂等；同 ID 不同问题返回冲突。
2. `DailyChatSessionResolver` 解析或创建当天会话（`chat_sessions.user_id + day_key` 唯一）。
3. 插入 `agent_runs`（status=`running`，engine=`graph_v2`，lease 默认 30 秒）。
4. 插入**一条 user 消息**到 `conversation_history`，并回填 `agent_runs.user_message_id`。
5. 构建 Java 侧可信 `AssistantContext`（角色语气、当前日期/时区、操作卡状态摘要、最多 5 条相关聊天记忆；塔罗上下文按需附加）。

随后 `dispatch()` 异步执行。控制器在 SSE 关闭/超时/报错时会请求取消，避免孤儿 run。断线后可用 `GET /mirror/runs/{runId}` 读取已落库状态。

### 4.3 对话路由

新收到的请求以 `graph_v2/live` 创建 run，再交给 Graph。历史运行状态、会话和消息继续使用同一套查询和恢复入口。Graph 服务和只读视图需先部署就绪，详见 [发布说明](agent-v2-rollout.md)。

### 4.4 graph_v2 引擎

```
Java AgentRunService
 → AgentGrpcClient.buildRequest()
     question、session、run、userMessageId、
     AssistantContext、用户 LLM/Embedding 配置、
     referenceDate、timezone、maxPlanRounds=4、
     totalBudgetMs=480000、loopBudgetMs=180000、halfLife=30
 → gRPC 10004，Python Agent 流式返回 AgentEvent
 → AgentEventAdapter 校验：
     run_id 必须一致；seq 必须连续；同一 call_id 不得重复；
     终态后不得再收事件
 → thinking / delta / meta 直接转发 SSE
 → tool_finished：若 Python 没审计，Java 补写 tool_calls
 → prepare_action：Java 执行 prepare_* 工具，生成操作卡
 → completed / failed：生成 ChatFinalResult
 → AgentRunService.finish() 统一落库并发 done
```

信任边界：

- Python 通过**只读** `mirror_ai` 视图读业务数据；不直连业务表，也不直接写业务状态。
- 写操作必须回到 Java 的 `prepare_*` 工具，生成待用户确认的操作卡。
- 内部命令入口 `/internal/agent/commands/*` 需要内部令牌 + HMAC 授权，不是普通用户接口。
- Graph 失败时，本轮按失败或已有的部分结果收尾。

### 4.5 Graph 工具

`ToolRegistry` 自动收集所有 `ToolExecutor` Bean，启动时校验名称唯一、effect 声明一致。

**Python 只读工具（13）**：`search_records`、`read_record`、`get_stats`、`get_profile`、`get_glossary`、`compare_snapshots`、`find_item`、`recall_item`、`get_coverage`、`list_todos`、`save_item`、`ledger_summary`、`list_ledger_flows`。

**准备写（5）**：`prepare_record`、`prepare_todo`、`prepare_memory_change`、`prepare_growth_adjustment`、`prepare_ledger_record`。

Java 向 Graph 下发 `PREPARE_WRITE` 工具。Graph 使用 Python 的只读工具访问授权视图。

### 4.6 会话、每日总结与记忆

- **按日会话**：`chat_sessions.day_key` + `timezone`，同一用户同一天唯一。`GET /mirror/sessions/today` 只读；`POST` 幂等创建。`today()` 建的标题是"今日对话"占位，首条真实问题到达后替换一次。
- **每日总结**：`chat_day_summaries` 按结束日生成；失败可 `POST /mirror/sessions/{id}/summary/retry`。总结不阻塞当天聊天。
- **聊天记忆**：`chat_memories` 从对话中抽取（`ACTIVE`、可过期、有版本、记录来源 message ids）。注入时按问题词相关性排序，最多 5 条；只有授权来源可进入上下文。
- **遗忘**：不提供直接删除 HTTP 端点；由 `MemoryActionHandler` 执行操作卡，写入 `chat_source_exclusions` 墓碑。被遗忘消息的**原始历史仍可查看**，但不会进入后续模型上下文；墓碑只存来源 ID，不复制正文。
- **来源 lineage**：assistant 消息保存 `context_source_message_ids`；镜像快照有 `chat_lineage_known`，迁移来的旧快照在未重建前视为 lineage 不完整。

### 4.7 统一落库出口

无论哪个引擎，assistant 消息、来源、工具轨迹、文件引用、创建记录、run 终态、会话更新时间都由 `AgentRunService.finish()` 在一个事务里提交。这样"模型输出"和"持久化事实"不会各写一套。

---

## 5. 数据模型

`schema.sql` 当前有 **56 张业务表和 11 个 `mirror_ai` 只读视图**。主要表按用途分组。

| 组 | 表 |
|---|---|
| 账号与配置 | `users`、`user_settings`、`user_model_profiles` |
| AI 用量 | `ai_usage_tasks`、`ai_usage_invocations`、`ai_usage_attempts` |
| 记录与片段 | `records`、`chunks`、`chunk_embedding_jobs` |
| 画像 | `profile_snapshots`、`snapshot_inputs` |
| 对话与 Agent | `chat_sessions`、`conversation_history`、`agent_runs`、`agent_command_receipts`、`tool_calls` |
| 记忆与总结 | `chat_day_summaries`、`chat_memories`、`chat_memory_versions`、`chat_source_exclusions` |
| 词典 | `user_terms`、`user_term_versions` |
| 资产 | `vault_items`、`vault_blobs` |
| 待办与操作卡 | `todo_registry`、`todo_registry_links`、`todo_suggestions`、`assistant_actions` |
| 成长 | `growth_axes`、`growth_entries`、`growth_axis_history`、`growth_entry_history` |
| 今日自律 | `discipline_daily_versions`、`discipline_day_items` |
| 塔罗 | `tarot_daily_draw`、`tarot_daily_request`、`tarot_collection`、`tarot_preferences`、`tarot_reading`、`tarot_analysis`、`tarot_chat_state` |
| 成就 | `achievement_definition`、`achievement_event`、`user_activity_fact`、`user_achievement_activity`、`user_achievement`、`user_achievement_showcase` |

Python Agent 通过带 `security_barrier` 的 11 个 `mirror_ai` 视图读取数据。基础视图为 `record_chunks`、`glossary_terms`、`chat_history`、`profiles`、`vault_metadata`、`vault_content`、`vault_keys`、`todos`。V19 增加 `ledger_cashflows`，V22 增加 `glossary_term_history` 和 `chat_memory_history`。今日自律的读取走 Java 具名接口。

**迁移顺序**（已有库）：`v2` → `v3`（记录 AI 授权）→ `v4`（镜像归档/lineage）→ `v5`（异步片段向量化）→ `v6`（assistant actions）→ `v7`（待办直接操作）→ `v8`（记录记忆状态）→ `v9`（成长）→ `v10`（每日记忆）→ `v11`（Agent v2 视图/run/receipt）→ `v12`（塔罗）→ `v13`（plan→todo）→ `v14`（塔罗 v2）→ `v15`（模型连接档案）→ `v16`（成就基础）→ `v17`（成就行为与镀层）→ `v18`（选择性索引与只读 Agent 视图）。

V18 之后依次执行 V19 账本、V20 周期和愿望、V21 AI 用量、V22 个人说明版本、V23 日报与聊天来源、V24 五维首次设置、V25 今日自律、V26 支付凭证、V27 日记图片。新库从 `schema.sql` 初始化到 V27，包含 `vector` 和 `btree_gist`。`chunks.sql` 是早期建表脚本，已由 `schema.sql` 覆盖。

---

## 6. 文档索引

当前文档、模块运维说明、归档与维护规则见 [docs/README.md](README.md)。本文件只保留当前状态，历史设计与一次性记录在 `docs/archive/`。

## 7. 已知风险与未验证项（2026-11-11）

1. **生产 Graph 容量仍需验证**：合并前验证覆盖隔离环境，上线需重新检查目标模型延迟、并发和工具权限。
2. **前端浏览器验收缺口**：助手成长改造验收报告把 R5 双端呈现标为"部分通过"，真实浏览器全流程未完成。
3. **文档入口已收口**：当前文档地图见 `docs/README.md`；历史设计与一次性记录在 `docs/archive/`，不再放入 `docs/` 根目录。
4. **测试依赖环境**：`MuMirrorBApplicationTests` 需要可达的 PostgreSQL；数据库测试未配置环境变量时会跳过，跳过不等于通过。
5. **发布前置条件**：成就目标环境须先执行 V17；选择性索引目标环境还须执行 V18。V18 只在本轮隔离 PostgreSQL 验证过，尚未应用到生产数据库。外部真实模型提供商连通性不属于数据库验收，仍需可用 Python 服务与用户配置。

---

## 8. 变更记录

| 日期 | 事项 |
|---|---|
| 2026-11-11 | 以代码为准重写本文件；取代 2026-08-13 版进度文档；补充 Agent v2、成就、塔罗、成长、模型档案、聊天记忆等缺失模块；加入接管路线与已知风险 |
| 2026-11-13 | 整理推送材料：选择性索引计划与模型验收摘要归档，修正文档索引；前端成就确认收口到现有批量路径；保留正式回归测试。用户决定停止 tidy 流程，三仓 20KB 大小检查改为提醒，文档同步门禁保留，新钩子 18 项隔离检查通过。原始证据在三仓外 `_mirror_verification_archive_20261113/`；批量删除曾被拒，后续改为逐项核对备份、逐项执行非递归删除，已清理 51 个临时文件和 8 个空目录，运行日志与验收证据保留 |

## 9. 成就最终验证（2026-11-12）

- 2026-11-13 追加批量通知适配：多个成就在同一限宽 640px 弹窗并列展示，桌面三列、手机两列，长列表内部纵向滚动、底部操作固定。真实隔离 HTTP/PostgreSQL 验收覆盖五项同批、新增第六项留待下一批、同编号普通/镀层独立展示，以及 480px 矮屏 50 项滚动与一次批量确认。前端全量 99/99、构建通过；证据在 F `.verify/achievement-batch/`。原账号和当前记忆系统手工测试账号的成就未被测试造数或确认。
- 后端全量：604 项通过、0 失败、0 跳过。
- 随后的标签规范化与成长首笔事实补丁：65 项专项通过、0 失败、0 跳过，package 成功。
- 前端：74 项通过、0 失败、0 跳过，构建成功。
- 目录同步检查及 Python 生成边界测试通过；V17 在隔离 PostgreSQL 可重复执行。
- 最终真实浏览器：1440px 桌面及 390px 手机均通过；真实 API 校验 96/24 目录、普通/镀层独立确认、8/10 展架保存刷新、真实情绪/类型筛选、总结来源、三类滚底事实，浏览器错误 0。截图和 proof.json 在前端 .verify/achievement-complete/。
- 完成计划已移至 docs/archive/plans/2026-11-12-achievement-implementation.md；规则、接口与发布步骤见成就专题，不再沿用旧的34/56枚状态。

## 10. 选择性索引历史验收（2026-11-13，Graph 切换前）

- 推送前再次完整复核：后端 647/647、AI 807/807、前端 99/99，均 0 失败、0 跳过；前端构建、upload 同步、跨端 proto 业务声明及待提交文档 73 个链接检查通过。后端使用新建且符合命名保护的隔离库，AI 使用独立 reader 夹具，临时库/角色均已移除。证据在三仓外 `_mirror_verification_archive_20261113/publish/`；早期密码/测试库命名预检失败与最后完整通过日志一并保留。未重跑真实模型聊天矩阵或浏览器全流程，本次仍沿用下方已记录的验收边界。
- 最终补齐独立 PostgreSQL reader 夹具后，AI 完整套件 **807 通过、0 失败、0 跳过**，包含新超时预算回归及上一轮跳过的 18 项。临时视图只读角色已移除；手工验证库和运行服务未受影响。最终证据：`.verify/record-selective-index/ai-full-postgres-after-diary-fix.log`、`ai-full-postgres-after-diary-fix-grants.log`。下方 789/18 与 805/805 保留为此前轮次记录。
- 追加真实日记写入验收：用指定 DeepSeek 本地代理从书写页创建、审核确认并查询。全日常记录实际 3 段/0 向量，成长 care +1；混合记录实际 4 段/2 向量，care +1、expression +1，生成 1 条物业待办。结构化查询读回零向量日常，语义查询命中新餐馆偏好。隔离手工实例最初漏开新写入开关，已仅在本地 9050 实例显式开启；chat.engine 保持 legacy。证据：`.verify/record-selective-index/live-diary-acceptance.json`。
- 真实混合输入在修正前两次模型超时，验证了原文保留及用户确认后仅保存。AI Classify 现改为一次使用完整的 60 秒配置预算、关闭 SDK 内部重试，避免拆成两次 30 秒重复中断；总预算不增加。同输入后续复测成功，但有限样例不保证模型永不超时。新增慢响应回归先失败后通过；定向 31 通过，最新 AI 全量 789 通过、18 跳过（本次未配置独立的 `MIRROR_TEST_READ_DSN` 夹具），`upload/` 同步检查通过。下方 805/805 是此追加修正之前、配置完整数据库夹具时的首轮结果。
- 记录授权与向量索引选择已分离。全日常 version 1 记录可以 `done/READY` 且零向量；重要授权片段进入 embedding 队列并可语义检索；失败只改变索引任务/片段状态，不撤销记录授权、成长或待办。v0 存量记录继续使用原行为。
- legacy 工具保留 120 字 excerpt 的 `search_records` 兼容行为，并新增受用户授权、状态与 vault 边界过滤的全文分页 `read_record`。legacy 仍是现行路径之一；未删除、未自动切换。
- 后端全量 `mvn -B test`：647/647 通过、0 失败/错误/跳过（隔离 PostgreSQL），详见 `.verify/record-selective-index/backend-full-test-release-final.log`。最后排序变更及 legacy reader 定向组：54/54，详见 `.verify/record-selective-index/backend-order-and-task7-targeted.log`。开关关闭的 AI_ASSISTED 候选回归也通过，默认生成 version 0 并走旧 single 分类接口。
- 首轮 AI pytest 全量：805/805 通过、0 跳过；PostgreSQL 读权限集成包含在全量结果内。Anthropic thinking block 兼容修复有定向回归。固定 12 个合成分类样例（4 低信息、8 具体）使用用户指定的 `cn:deepseek-v4.1-flash` 本地 OpenAI-compatible 代理，12/12 符合预期。详见 `.verify/record-selective-index/ai-full-with-deepseek-and-postgres-final.log`、`real-model-12-case-deepseek.log`、`real-model-12-case-deepseek-results.json` 与 [AI 验收归档](../../Mu-mirror-AI/docs/archive/integration/2026-11-13-record-selective-index-real-model.md)。`sync_upload.py --check` 与两仓 proto 语义声明比对均通过。
- 前端 `npm test`：93/93；`npm run build` 成功。隔离 Edge 浏览器流程覆盖桌面全日常、390px 手机混合、刷新、编辑正文后重选、重要片段最终 `ready` 且有向量，以及受控索引失败后记录仍 `done/READY`。请求、结果和截图见 `.verify/record-selective-index/browser-e2e-final/`。
- V18 fresh schema/旧数据升级、reader 8 个视图授权及基础表拒读，在本地专用 PostgreSQL 验证；证据见 `.verify/record-selective-index/task2-postgres-test.log`、`actual-schema-setup.log`、`actual-reader-grant-script.log`。旧 migration history ledger 缺失，无法证明任何既有环境历史执行顺序或回填状态。
- 已用用户指定的本地代理与合成数据完成 legacy、graph_v2 各 8 问的真实聊天矩阵：当前复测汇总均为 7 项通过、1 项需人工判断（宽泛的“最近该关注什么”）；店名问题 legacy 首轮漏检、隔离会话复测命中，保留两次输出。疲惫、全日常零向量查询、未索引关键词、21 段跨页全文及空结果均覆盖。空结果和 graph_v2 的工具读取由原验收脚本漏判，修正后保留 raw/复核结果及规则。详情见 `.verify/record-selective-index/chat-matrix-real-model-results.json`、`chat-matrix-real-model-results-first-attempt-raw.json`、`chat-matrix-restaurant-name-retake.json`。
- 未检查目标环境有效 `chat.engine`/白名单/近期 `agent_runs`，也未执行真实部署或生产迁移。用户确认当前仍使用 legacy；本轮只为隔离验收临时启动双引擎实例，没有切换目标环境。旧数据/空开关/冲突路径由隔离数据库回归覆盖；未对业务库写入。迁移历史 ledger 缺失，不能证明现有环境的迁移顺序与回填状态。
