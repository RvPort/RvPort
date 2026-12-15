## Context

本设计以 backend 为根。KB Scanner v2、前端及根 Compose 是外部调用方。当前 KbScanRuntimeService 在大小检查后反序列化全部 finding，sanitizeResultArtifact 构造树后再次解析，saveArtifact 全文件读入计算摘要。KbScanRepository.replaceFindings 逐行 execute，listFindingViews 选全列，FindingResponse 同时返回完整 evidence 和拆出的数组。前端 ScanResults 当前每页 10 条，findingColumns 使用文件、风险、行号、说明、建议和状态，详情仍展示完整原始证据。

ReportInputSelectionPolicy.current 读取四类分析明细和第五类迁移来源。ReportReviewGenerationService 在预览及生成阶段构造 selection、items 和 displayEvidence，ReviewWorkspaceRepository.createRun 把它们合为一个 JSONB。ReportReviewPublication 又在 input_snapshot 和 sourceDetail 复制正文，确认时还会把全部展示证据作为一个参数。ReportAiBatchPlan 的摘要、查询投影修复、下载和迁移回滚都依赖上述字段。仅把循环改为 JDBC batch 不能消除单值过大和重复读取。

外部反馈的 295 MB 响应、报告 500 和具体数据库限制均未现场复验。区分 Scanner 文件、脱敏逻辑内容、对象存储字节、数据库字段和 HTTP 解码后响应。以受控夹具分别验证，禁止把 256 MiB 当作所有 JSONB 的通用阈值。

## Goals / Non-Goals

- 一条发现只保留一份可查询的不可变证据。报告通过版本引用还原事实。导入、生成、恢复、下载只持有受限窗口，允许磁盘暂存及按批提交。
- 列表只取摘要。按需访问位置和证据，保留完整性、权限、既有候选判断、历史版本和确认清单语义。
- 保持 dev。仅涉及后端及其文档和测试。保持 Scanner 命令、输入身份、排除、规则、扫描算法、进程内存和超时策略。保持前端、其他工具、根部署文件、AI 迁移业务筛选和验证流程。无新增服务。

## Decisions

### 1. 以固定版本为读取边界

建议以下逻辑关系。可复用等价表，新增 Liquibase changeset，不改已执行文件。业务 ID、扫描器 ID、fingerprint、证据摘要用途不同，不能互作唯一键。

| 关系 | 核心字段与约束 |
|---|---|
| kb_result_versions | project、revision、scan、attempt、version、格式、状态、各类数量、摘要、制品引用。每个 scan 至多一个已发布版本 |
| findings | 只保留 id、归属、列表/筛选标量、版本、原序号、scannerFindingId、主位置、数量、准入分类及证据哈希。唯一键为版本与原序号，旧 evidence 列仅历史可读，新版本 CHECK 强制为 SQL NULL |
| finding_occurrences | 归属、finding、原序号、原 occurrenceId、相对路径、行列、角色和可选扩展引用。按 finding 与原序号唯一，位置相同也不合并 |
| finding_facts / finding_conclusions | 按 finding 一对一的类型、匹配文本引用、主位置引用及判断、置信度、actionable、blocking、架构可达性、状态、原因和双语建议。列表仅存必要投影 |
| finding_chains / steps / edges / breaks | 链头含根、状态及预算。节点、边、断点各自逐行存储原 ID、原序号、类型和引用，边两端约束在同一发现。主路径、影响步骤和断点候选按角色及次序逐行关联 |
| finding_locations / context_lines / highlights | 位置、上下文行和高亮各自分行。fact、occurrence、step 可引用同一固定位置，保留缺失原因和相对路径 |
| finding_provenance / reason_codes / knowledge / extensions | 来源、原因码、知识命中和扩展按所属事实、位置、结论或节点分行。以类型化外键或独立关联表校验归属，保留顺序与空值区别 |
| report_review_runs | 保留业务主键。新 manifest 只含格式、身份、版本、策略、计数、分段摘要和引用，禁止内嵌明细集合 |
| report_snapshot_sources / files / items | 固定来源运行和选择版本、文件与内容摘要、条目 ID、来源 ID、原顺序、候选资格、身份与证据哈希、展示版本、继承依据、冻结决定和证据引用 |
| report_review_items / report_inputs / report_fix_list_items | 保存各自所需的标量、版本和引用。确认另存当时决定、人工说明、AI 结果和迁移状态版本。可变迁移投影与不可变原始证据分离 |

同项目、同源码、同运行或同报告的复合外键与唯一约束阻止串用，报告来源关系允许跨报告复用同项目同版本的事实。文件索引保留零发现文件。为版本、分类、稳定风险排序与 id、位置次序、证据节点、来源身份和快照引用建立索引；用 EXPLAIN 验证高频组合。可变的报告纳入状态单独对当前页批查。策略变更时以轻量事实生成带策略版本的派生列，完成后切换，原始统计保持不变。

证据不分大小都按关系写入，不设小 finding 内联特例。未知扩展按命名空间、父节点、属性名或数组序号、类型和标量值分条，保留空对象、空数组、null 与缺省区别。超长标量按 UTF-8 边界分块，每块至多 64 KiB 并记录次序、长度、摘要。禁止以 JSONB、压缩二进制或整段 JSON 文本转移证据大字段。禁止为每个节点再复制整条 finding。压缩整库 JSON 会使随机访问依赖全量解压，故只压缩下载制品。

### 2. 从工具输出到可见结果

1. 统一 RVPORT_KB_SCAN_MAX_OUTPUT_BYTES。后端与根 Compose 的 API/Worker 默认值为 0。缺省或显式 0 仅关闭整文件大小预检与读取限额，解析、校验、单成员大小、深度及批次保护继续生效。正整数按未压缩 scan-result.json 字节计量，先检查文件再用计数流校验，等于上限允许。负数或无法绑定为 Long 的值在启动时拒绝。部署显式设置的 104857600 继续限制为 100 MiB。取消总量上限会增加磁盘、WAL 和执行时长风险，可按部署容量单独配置。编译数据库、日志、AI 和 Scanner 内存预算独立，解除 maxOutputBytes 对无关输入的意外联动，保留原有效安全上限。
2. Jackson 流式读取，按字段语义脱敏并生成紧凑 UTF-8 JSON。支持元数据在数组之后、单个 finding 巨大、空数组、重复 fingerprint 及跨缓冲区字符。先以导入序号暂存子行，校验后绑定主位置和节点关系。限制嵌套、单 token、临时空间并记录实际触发的维度，不把合法大数组当成大 token。避免完整 readTree、readAllBytes 和逐项重复解析文件。HTML、日志和诊断也必须流式或按既有上限处理，保留源码字面量与路径脱敏边界。
3. 每个 SQL 批次按物理行数和实测编码后的绑定值字节双限，初始 500 行、4 MiB，任一将超即冲刷，末批同样提交。采用 jOOQ/JDBC 预编译批处理，限制所有并存缓冲总量。超过单批的扩展先拆块，无法安全处理则明确失败。按版本暂存、逐批提交并校验更新数，避免长事务占住项目锁。
4. 每批验证任务、attempt、租约、取消和输入身份。新 attempt 从头创建独立版本，旧版本不可接管。制品、统计和派生索引同版本暂存，对直接 ID、历史、latest、报告、下载和归档候选同样隐藏。完整校验 schema、EOF、主从归属、计数、摘要和必要对象后，短事务复检围栏、调用现有 context.publish 切换版本并写扫描成功、工具结果和来源事实。归档候选在提交后可幂等登记，辅助失败仅告警。发布后重投读取已有成功事实。
5. 文件超限沿用 KB_SCAN_RESULT_TOO_LARGE，错误中区分实际值和已读下界。非法内容沿用 KB_SCAN_RESULT_INVALID，落库失败沿用 KB_SCAN_RESULT_IMPORT_FAILED。诊断带 phase、dimension、actual、limit、unit、attempt、批号、双语说明，禁止原文、路径及密钥。沿用现有分类与次数上限，确定性超限不重试，临时数据库或对象故障有界重试，取消和失租不反写新版本。

### 3. 对象存储和按需查询

新 SCAN_RESULT_JSON 在脱敏流上计算逻辑 SHA-256 和大小，Gzip 后再计算物理 SHA-256 和大小。stored_artifacts 校验实际对象字节，KB 下载、归档包中的 JSON 和逻辑元数据保持原文件名、application/json 及逻辑字节。以显式编码版本区分旧 identity 对象，避免二次解压。可先校验到限额内私有临时文件再传输，损坏、中断或膨胀超限均不能返回成功空内容。读取依据保存时逻辑长度及安全解压上界，不因新建任务限额降低而使历史失效。上传使用版本独占 key，禁止暴露 bucket、凭据和服务器路径。对象存储和数据库之间采用先上传校验、后切换引用和补偿清理，不假设跨系统事务。

| HTTP（/api 前缀） | 约定 |
|---|---|
| GET /projects/{projectId}/kb-scans、/latest、GET /kb-scans/{scanId} | 保留现有结果选择、scope、输入身份和统计。诊断、知识来源等大集合给总数、截断标记、受控预览及完整制品入口 |
| GET /kb-scans/{scanId}/findings | 保留 view、过滤与排序，默认第 1 页 20 条，最大 200。只取列表标量、受限 fact/conclusion 与 evidence 摘要、occurrenceCount、primaryOccurrenceId 和纳入状态，不返回完整 occurrence、链和 evidence.finding。长展示字段截断显式标记 truncatedFields |
| GET /findings/{findingId} | 无参数保留旧完整详情，按有序游标流式兼容输出。新增 detail=SUMMARY 仅返回基本事实、结论、主位置、数量和证据链头。code-context 保持原规则 |
| GET /findings/{findingId}/occurrences | page、pageSize，返回原 ID、序号、文件、范围、配置和状态摘要，主位置可不在本页 |
| GET /findings/{findingId}/evidence | section 取 STEPS、EDGES、BREAKS、PATHS、PROVENANCE、REASONS、CONTEXT、EXTENSIONS、TEXT，默认 STEPS。可按 ownerType、ownerId 成对限定所属节点或位置。返回原序、ID、关系和明细或分块，含 owner、字段、序号、末块标识 |

新分页接口沿用 PageResponse 和统一响应信封，默认 1/20、最大 200，非法分页、section、detail 或缺半个 owner 参数返回 400 FINDING_QUERY_INVALID 和双语说明。无权、跨版本关联或不存在与现有 404 一致，空集合正常返回。禁止按客户端传入的路径查文件。先按归属与筛选对父项排序分页，以 id 破同序，再关联一对一或按页 ID 集合批查。多个一对多关系独立分页，避免位置数乘节点数及逐项 N+1。明细以版本、父 ID、原序号索引读取，无需解压制品。旧完整详情仍可能产生大响应，文档明确建议客户端改用 SUMMARY 和分区分页。

### 4. 报告冻结、确认和消费

- 仅检查身份采用 policy.identity。readiness 需要准确的候选数、人工排除继承及 AI 预算，使用预计算身份、证据摘要和固定文件信息批查，不能仅数原始发现。KB、依赖、浮点、内存序沿用各自有效性，AI 迁移结果作为第五类来源保留出处，不新增候选。未知、部分证据、缺失位置和零结果保留原语义。
- 请求时冻结来源版本、文件、选择策略、配置用户、草稿 revision、迁移投影版本和 generationSequence，按稳定顺序生成快照。已发布的不可变关系直接引用，未来可能变更或缺失的来源在同一一致性视图中分批固化所需事实。不允许 Worker 以 latest 重选。冻结时只在短事务中校验和固定引用，长批次准备放到后台，冻结未完成不得执行 AI。固定引用前后校验并发变更与幂等键。保持旧 identityHash/evidenceHash 语义，不因物理拆表丢失同源人工决定，歧义、证据变化或跨源码仍需核对。
- 报告发布沿用项目锁、任务围栏与版本检查。草稿或迁移版本冲突和被更新请求取代按原协议拒绝，上下文已过期仅按原规则发布历史。复核草稿、查询投影和制品全部完成后才切换。确认按固定草稿版本逐项冻结，保留空清单和审计，不再将全部 displayEvidence 绑定为单个参数。分页搜索及下载按固定版本读取，既有报告工作区字段、搜索语义与计数保持一致，正文按页流式输出。
- AI 计划显式区分旧版和新格式。新摘要覆盖稳定条目顺序、各分片内容哈希、来源、用户配置身份、读取协议和预算。沿用每批至多 32 项、累计资源上限与检查点，按页写 Agent 输入。恢复时只复用身份和摘要一致的已验证批次。缺项、重复、证据损坏或预算耗尽不能发布。确认问题默认待修复，疑似误报及证据不足待复核，人工决定优先。
- AI 迁移仍从既有报告选择规则投影，适配 AiMigrationReportItems、AiMigrationProjector、MigrationStatusWriter 及回滚查询。保持 scannerFindingId、报告条目 ID、标记、迁移版本、历史无报告运行读取和 input/scan_result.json 格式。按条写文件。状态更新只改独立迁移投影，后续再生成按旧规则继承，旧运行回滚不能覆盖较新运行。与 add-ai-migration-verification 共用文件契约，不变更验证资格和执行流程。

## Risks / Trade-offs

- 关系行与索引会增加写入和迁移成本。控制批次事务、并行度与临时空间，用执行计划和写入量决定索引，避免对任意扩展全面建索引。
- 旧完整详情、旧 JSONB 单值解码仍有成本。单独度量旧读，正文不走列表。历史迁移用有界输出流提取旧 JSONB（例如数据库 COPY TO STDOUT 配合转义解码），不能把 JDBC fetchSize 当成单字段分片。损坏记录不以空事实代替。
- 兼容期存在双份物理数据。优先历史正确性，记录占用和待清理引用。旧列清退需单独评审，不在本次自动执行。

## Migration Plan

1. **先扩表**。Liquibase 新增关系、索引、格式字段、迁移账本和约束。现有行标记为 LEGACY，保留原 evidence、manifest、快照和旧制品。新格式写入不得复用旧大字段，NOT NULL 的旧快照列只保留有界引用或按格式调整约束。先部署双读能力和版本检查，待 API 与 Worker 均支持新布局再开新写，禁止旧 Worker 消费新格式。升级前在途任务沿用原计划和摘要，完成、失败或取消后重扫资格。
2. **后自动搬迁**。API 在确认 schema 就绪后启动低并发后台回填，Worker 不执行 DDL。协调 ReportQueryProjectionStartup，避免先读全库旧 manifest 或让多个实例重复搬迁。旧查询投影可用时继续读，缺失时按既有一致性规则修复，同一报告的投影与回填串行。空库无操作。按项目和主键分段发现旧版本，定期补扫跳过、刚完成和失败恢复的记录，不依赖随机 UUID 的单向高水位。
3. **按依赖迁移**。先将已完成扫描的 evidence.finding、扁平字段、统计与原 ID 拆出，保留历史缺省值。再处理当前和历史报告的 manifest 来源、文件、条目、展示证据、report_inputs、草稿与人工条目、AI 结果关联、确认项及迁移状态。事件、检查点、对象、下载版本和已存在的业务 ID 原样保留。仅在项目、源码、来源和逻辑证据摘要均相同时复用扫描证据。来源已清理或当时内容有差异时从该历史快照独立拆出固定证据。没有旧复核数据的报告保持原只读能力。旧数据不具备恢复所需内容时隔离并报告，禁止从最新源码重算。
4. **进度与切换**。按 (实体类型, ID, 目标格式, 来源版本) 记录待处理、租约、游标、阶段、批次、数量、重试及安全原因，行锁领取并以租约代次防旧写。批结果与游标同事务，重启可重放当前单元并以原 ID 和序号去重。超大单值重开流时校验源版本并跳过已提交前缀。支持暂停、续跑、按失败实体重试及进度查询。短事务复查 project、revision、草稿和迁移版本、确认集合与摘要，校验发现/位置/链关联、条目/状态/AI/确认数量、顺序、原始与展示事实等价，原子切换单一扫描或报告的读版本。校验不符不切换，旧读可用，记录失败并继续其他实体。版本变化丢弃该暂存代次重排。迁移不产生新业务事件、改写时间或触发 AI。
5. **回退和清理**。切换前可停回填并继续旧读。切换后旧源未变且可证明等价的记录可退回旧布局。已有新写或后续复核时必须保留双读版本并向前修复，不把流量交给只能读旧列的程序。失败临时对象、分块及未发布版本在租约过期、宽限期结束并复查无运行、历史报告、清单、归档和下载引用后幂等回收。迁移成功不触发历史列删除、对象重压缩或旧记录清库。

## 验收设计

- 仅在独立本地 Docker，以同一输入、索引统计和资源比较变更前后，固定样本种子、摘要、机器及容器配额。建议 API 与 Worker 各 2 CPU、4 GiB，JVM 堆上限 2 GiB。旧版失败记录最早失败点，禁止将失败耗时当加速比。
- 100 条基线、1361 条偏斜分布、10000 条发现与 100 万位置、单条至少 10000 位置、独立 300 和 500 MiB 未压缩合法 v2 文件（允许向上偏差 1 MiB），逻辑报告输入超过 256 MiB。用真实结构、可区分的正文和关联填充，不以空白凑体积。测默认放行、显式限额拒绝、配置上限前后各一字节、已放行的大文件成功及单项跨批。校验全量逻辑摘要、数量与抽样明细。
- HTTP 以响应读完为止，记录首请求、预热 1 次后 10 次 p50/p95、字节、SQL 次数、EXPLAIN ANALYZE BUFFERS、峰值堆/RSS、暂存空间、压缩率与批次数。新格式列表 10 条解码后至多 256 KiB，首屏和标准明细页 p95 ≤2 秒，代表性过滤和深页 ≤3 秒。固定页大小不得因总位置增多扩大返回正文或产生逐项 SQL。复跑既有报告工作区 38/53 MB 性能门禁，保留其原始基准和更严要求。
- 大样本普通生成、历史下载、确认、可控 AI 中批失败恢复和迁移输入对照。对超 AI 预算另测预期拒绝。在隔离旧库执行升级、断点、并发、故障和回退演练。单元测试、覆盖率、完整 Compose、业务及清理详见 tasks.md。记录命令、结果、脱敏报告位置和未复现边界。

## Open Questions

默认按上述方案执行。批大小、索引和迁移速率以隔离数据校准。旧完整详情退役、旧物理列删除以及实际部署是否提高默认限额留待独立决策。
