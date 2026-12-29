## Purpose

定义报告对四类当前有效分析的选择、依赖准入与风险语义、固定源码及证据，以及使用触发者个人 Agent 和模型进行逐项 AI 复核的完整成功标准。第五类 AI_MIGRATION_RESULT 按 migration-report-loop 纳入迁移事实与追溯，不重复制造扫描缺陷。

## Requirements

### Requirement: 报告输入必须来自四类当前有效成功分析
后端 SHALL 统一选择当前项目、已确认基线及实际依赖 Context 下的知识库、依赖、浮点、内存序结果；四类扫描中的合法完整发布产出（包含专项 PARTIAL）或符合 migration-report-loop 的第五类 AI_MIGRATION_RESULT 可提供报告来源，生成仍须基线 READY。MUST NOT 以旧 reference 确认状态或 Finding 数量代替生成资格，迁移摘要不得冒充新扫描缺陷。

#### Scenario: 一类成功且零发现
- **WHEN** 唯一有效分析成功完成但零发现
- **THEN** SHALL 允许普通报告及显式空清单确认，记录运行 ID 和零计数；其余来源标为未运行或不可用。

#### Scenario: 没有合格成功运行
- **WHEN** 无已确认基线或基线门禁未满足，或者四类分析均无当前合法发布产出且没有有效的第五类迁移来源
- **THEN** SHALL 拒绝创建并返回双语原因和恢复事实；历史仍可读，不投递任务。

#### Scenario: 四类状态与上下文
- **WHEN** 查询最新有效结果
- **THEN** KB/依赖 SHALL 要求 SUCCEEDED；专项 SHALL 要求 COMPLETE/COMPLETE_WITH_RISK/PARTIAL 且协议合法、必要制品完整发布；分别校验源码、实际环境/构建/artifact-set 及结果版本，不跨上下文回退。

#### Scenario: 新运行尚未成功
- **WHEN** 同一有效 Context 的新运行排队、失败或取消
- **THEN** SHALL 保留仍有效旧合法发布运行作为可选事实；Context 变化时不得回退旧结果，新有效成功发布后旧运行不再作为当前输入。

#### Scenario: 仅有合法部分产出
- **WHEN** 唯一有效来源是合法发布的 PARTIAL，候选可为零
- **THEN** SHALL 允许生成并固定覆盖、解析假设和缺失证据；不得表达全项目安全，不能用更早 COMPLETE 掩盖最新合法 PARTIAL。

#### Scenario: 无关环境变化
- **WHEN** SOURCE_DISCOVERY 结果未消费的远程环境或构建发生变化
- **THEN** SHALL 不因此使该来源失效；增强产物后来可用只提示增强机会，worker 不重新绑定。

### Requirement: 依赖候选必须仅包含未解决的中以上或未知项
后端 SHALL 使用结构化策略判断 unresolved && (MEDIUM/HIGH/CRITICAL 或 unknown)，MUST NOT 按建议文本、人工排除或旧修复任务状态推断已解决。

#### Scenario: 排除已解决及明确低风险
- **WHEN** 当前依赖已满足无剩余问题，或未解决但风险 LOW/INFO/COMMENT 且非未知
- **THEN** SHALL 不进入报告问题或 AI 输入；原始分析保留，成功运行仍满足生成资格。

#### Scenario: 未知独立于风险枚举
- **WHEN** 状态缺失/非法、MANUAL_CONFIRM_REQUIRED 或影响是否满足的证据缺失/冲突
- **THEN** SHALL 作为未知未解决项纳入并返回结构化原因；不得归一成 INFO 后丢失或标为确定风险。

#### Scenario: 可安装不等于已解决
- **WHEN** 结果为 REPO_AVAILABLE、PROVIDES_MATCH 或需源码构建等待处理事实
- **THEN** SHALL 按设计的状态/风险表判断，不因可找到包就直接排除中以上未解决项。

### Requirement: 候选与 AI 输入必须分别固定并保留风险语义
后端 SHALL 创建时固定源码指纹、四类分析运行及实际选中的第五类迁移结果身份/版本、逐项原始证据和输入策略版本；KB 低风险但未被明确排除的候选、内存序待核实候选 SHALL 可进入，正常依赖和 DISCHARGED 证据不伪造问题。迁移结果的适用关系与投影版本遵守 migration-report-loop，不额外生成 AI 复核缺陷项。

#### Scenario: 任务排队期间新扫描发布
- **WHEN** 当前分析输入改变
- **THEN** SHALL 使用原 manifest，不能 worker 执行时重新读取 latest；发布时重新判断当前有效性。

#### Scenario: 人工排除继承
- **WHEN** 旧人工排除可在同版本可靠匹配且证据位置未实质变化
- **THEN** SHALL 保留来源快照与排除审计但从本次 AI 输入跳过；发生实质变化则重新提交 AI 并按本次结论初始化。

#### Scenario: 内存序候选被建议保留
- **WHEN** AI 或用户建议处理 SOURCE_CANDIDATE/INCONCLUSIVE
- **THEN** SHALL 保留原类别，不能升级 FINDING 或计入已证明正式风险。

#### Scenario: 来源重复
- **WHEN** 多个来源看似描述同一问题
- **THEN** SHALL 第一版仅分组展示并保留逐来源身份、证据、处置与计数，不按标题近似丢弃记录。

#### Scenario: 源码候选和大量发现
- **WHEN** 工具提供真实低置信候选、多个 occurrence 或大量发现
- **THEN** SHALL 保留原始身份、全部位置和证据；不因缺少构建、BC 或数量多而静默丢弃，不扩展既有依赖中以上或未知且未解决的筛选范围。

#### Scenario: AI 判断与原始证据独立
- **WHEN** AI 确认源码候选存在问题
- **THEN** SHALL 保留原始 evidenceLevel、解析假设、coverage、missingEvidence 和正式风险计数，不将其改写为已编译、已运行验证或完整分析；仅对选定条目复核，不扩展全源码主动审计。
#### Scenario: KB 自动候选与原始快照分离
- **WHEN** KB 来源有明确 inactive、纯提示和不确定项
- **THEN** SHALL 按 kb-candidate-v1 自动只将候选纳入评估/AI，原始来源快照保留全部事实；不得要求 KB 人工先判定。

#### Scenario: 旧人工决定不能复活新的确定排除
- **WHEN** 同版本新扫描已证明某扫描项不适用，而旧报告曾手动 TO_FIX
- **THEN** SHALL 不将该项重新注入新候选，保留旧人工审计；仍合格候选的可靠人工决定继承优先，独立 MANUAL 条目沿用原有片段校验。

#### Scenario: AI 不确定不是已确认误报
- **WHEN** AI 返回 SUSPECTED_FALSE_POSITIVE 或 INSUFFICIENT_EVIDENCE
- **THEN** SHALL 在无有效继承决定时初始化 PENDING_REVIEW，不自动视为 scanner 已证明排除；CONFIRMED_ISSUE 初始化 TO_FIX，最终清单仍手动提交。

### Requirement: AI 必须使用触发者个人配置并完整成功
后端 SHALL 使用 REPORT_AI_REVIEW 个人阶段绑定，复用既有持久身份/租约/恢复机制；AI 结论用于初始化未获人工处置的草稿条目，人工决定优先，最终确认须手动提交。配置资格和 Worker 执行能力 SHALL 独立表达，不以历史测试结果代替当前配置。Agent SHALL 通过固定文件索引及按需分段读取逐项复核，原始证据总大小 MUST NOT 直接等同模型单次上下文预算。

#### Scenario: 配置与模式
- **WHEN** 当前触发者无有效个人绑定
- **THEN** SHALL 默认建议 STANDARD，禁止 AI 创建但不阻止普通报告；有绑定且来源有效、没有已知必要执行能力或资源阻塞时建议 AI_ENHANCED，读取不调用模型。

#### Scenario: 当前配置与历史测试分离
- **WHEN** 页面查询当前用户的报告 AI 配置状态
- **THEN** SHALL 根据 REPORT_AI_REVIEW 的个人绑定、profile/runtime 启用状态和必填配置判定 aiConfigurationReady，不要求 probe 成功，不调用模型；配置成功不承诺实际运行成功。
- **AND** SHALL 可复用 GET /api/me/model-stage-assignments 展示当前绑定摘要，不用旧测试成功状态代替当前配置状态；报告 aiBlockers 通过 CONFIGURATION/EXECUTION 分类区分配置与执行阻塞，canGenerateAi 同时考虑来源资格及实际必要的执行能力和已知资源限制。

#### Scenario: 完整输出
- **WHEN** N 个实际 AI 输入执行结束
- **THEN** SHALL 恰有 N 个有效唯一结果，校验枚举、双语依据、证据归属和范围；漏项、重复、未知 ID、非法结构/位置、非零退出或超时均不能发布成功增强报告。

#### Scenario: 依据不足与失败
- **WHEN** 输出合法 INSUFFICIENT_EVIDENCE 或执行发生技术失败
- **THEN** SHALL 分别记录合法建议与任务失败，不能用依据不足掩盖漏项/技术失败，不自动切换普通模式。

#### Scenario: 没有实际 AI 输入
- **WHEN** AI 模式全部跳过或零问题
- **THEN** SHALL 校验个人配置但不调用模型，记录 NOT_REQUIRED 和原因；执行能力以 executionRequired=false 表达，缺沙箱不单独阻塞，不能伪造已复核结果。

#### Scenario: 重试恢复
- **WHEN** 可重试执行故障自动恢复或另一用户手动重新生成
- **THEN** SHALL 前者保持原主体与固定引用，后者建立新执行使用新操作者；每次领取校验账号、项目及配置归属，确定性输入/配额错误不自动重试。

#### Scenario: 多批复核与恢复
- **WHEN** 候选超过单批条数或摘要索引页预算，或者单条证据需要多次读取
- **THEN** SHALL 固定全部 AI 输入 ID、批次、证据/源码摘要、协议版本及配置快照，原文通过独立引用分段读取；不得只因单项原始证据超过256KiB或累计超过16MiB而拒绝。
- **AND** SHALL 逐批持久化已验证结果，恢复复用同计划同配置批次，全部应复核 ID 恰好覆盖且制品完整才发布成功。

#### Scenario: 超限与无效输出
- **WHEN** 真实物化空间、条数、输出或累计执行预算超限，或批次漏项、重复/未知 ID、非法证据
- **THEN** SHALL 返回明确失败类型、适用的实际用量/限制/单位、阶段及已验证进度，不截断候选、自动排除未复核项或发布不完整增强报告；配置/协议/计划改变不得混用旧批次。
- **AND** 证据分页尚未读完 MUST NOT 被描述为原始证据不存在，技术失败不能伪装为 INSUFFICIENT_EVIDENCE。

#### Scenario: 默认处置与人工优先
- **WHEN** 合法逐项复核完成
- **THEN** SHALL 将 CONFIRMED_ISSUE 默认映射 TO_FIX，将 SUSPECTED_FALSE_POSITIVE/INSUFFICIENT_EVIDENCE 默认映射 PENDING_REVIEW；可靠继承的人工决定优先，最终清单须用户手动提交，尚有待复核时拒绝提交。

#### Scenario: 已知沙箱不可用
- **WHEN** 有实际 AI 输入，个人配置满足，但所有有资格 Worker 的当前观测均明确不支持所需沙箱
- **THEN** SHALL readiness 返回 canGenerateAi=false、双语执行 aiBlockers 与 Worker 环境恢复动作；创建时复查并返回 409 REPORT_AI_SANDBOX_UNAVAILABLE，无任务副作用，STANDARD 与历史读取不受影响。

#### Scenario: 未知能力与执行时变化
- **WHEN** Worker 无在线观测、过期或能力混合，或创建后能力改变
- **THEN** SHALL 未知时返回 warning 而不假装已验证或禁止正常排队；执行时仍验证真实隔离能力，失败明确终止，不绕过沙箱、不自动转普通模式。

### Requirement: 源码与 Agent 输入必须固定且受控
后端 SHALL 以版本 manifest、内容哈希和制品固化源码。报告 AI 增强 SHALL 分别判断快照能否供浏览及能否供 Agent 读取原始字节，校验固定来源并只读交付，专用 output 可写。MUST NOT 使用当前工作副本替代历史源码或把源码文本、路径与元数据当平台指令。

#### Scenario: 源码不可读
- **WHEN** 文件缺失、二进制、超限、编码非法或路径不安全
- **THEN** SHALL 保留问题与稳定原因，普通报告可继续。原不可浏览文件的搜索、上下文和人工框选限制保持不变，AI MUST NOT 编造位置或以源码缺失作为自动排除依据。
- **AND** 快照已明确不可浏览且未生成制品时 SHALL NOT 下载空 ID。无法浏览本身不得使整个增强任务失败。声明可用的制品丢失仍须显式失败。

#### Scenario: 工作区隔离
- **WHEN** 执行 Agent 或下载源码上下文
- **THEN** SHALL 校验项目、文件和版本，限制路径与符号链接，验证输入完整性，拒绝真实源码修改和跨用户工作区读取。输出不得泄漏凭据或内部路径。
- **AND** 报告执行器 SHALL 在容器挂载层限制 source、input、baseline 和提示文件只读，允许写入 output。报告用途不得改变迁移修复写入源码的能力，也不得给独立增强任务增加必需输入。

#### Scenario: 使用已有快照重新生成
- **WHEN** 历史快照没有保存不可浏览文件的内容，且项目当前源码已经变化
- **THEN** 后端 SHALL 仅从所属项目与报告固定 revision 恢复清单内需要判型的文件，核验 Git 提交及树或归档摘要和已有文件摘要。每个 attempt 最多恢复一次固定来源，不要求重新上传、重扫或改写历史快照。
- **AND** 缺少可验证的可选来源时 SHALL 记录证据缺口并保留原发现。身份矛盾或内容校验失败 SHALL 终止准备，不得改用 HEAD 或同名文件。

#### Scenario: 普通报告或无复核目标
- **WHEN** 请求 STANDARD 或已确认没有可投影的 KB 发现
- **THEN** SHALL 保持普通报告或 NOT_REQUIRED 的现有流程，不因 AI 读取需求额外恢复源码或启动执行器。

### Requirement: Agent 复核文件必须按需可读且保留完整证据
后端 SHALL 提供有版本的批次索引、完整条目证据引用、一次存储的公共分析信息及固定源码分段读取能力。分页/拆分 MUST 保留原路径、顺序、长度和hash，原报告快照不改写；不改变依赖筛选范围、不扩展为全源码主动审计。

#### Scenario: 单项大证据和公共信息
- **WHEN** 一个条目包含超长证据或多个条目引用同一次分析运行
- **THEN** SHALL 将正文分为可无损重组的有界块，公共事实保存一次并按run及内容身份引用，不在每条重复展开；coverage/assumptions/missingEvidence/limitations仍可读取。

#### Scenario: 读取边界与安全
- **WHEN** Agent 请求证据下一页或源码行区间
- **THEN** SHALL 在单次返回字节预算内提供内容、后续游标和完整性信息，拒绝跨任务/条目引用、任意路径和不匹配hash；提示词引导先索引后按需读取，不一次输出全部文件。

#### Scenario: 大数据资源准备
- **WHEN** 后端准备多批复核的固定输入
- **THEN** SHALL 流式物化并增量计量，避免重复序列化大manifest、整文件无界读入内存及逐批复制全部源码；重用的输入只读且不能被输出写入污染。

### Requirement: 复核计划与检查点必须绑定文件协议和资源身份
计划 SHALL 固定候选ID、批次顺序、引用内容、源码及配置摘要、协议/读取器版本和资源策略；资源使用及累计执行预算 SHALL 跨attempt连续计量，MUST NOT 因重试归零。

#### Scenario: 已验证批次恢复
- **WHEN** 临时执行故障后重试且固定身份未变
- **THEN** SHALL 先读取检查点，重新验证已存结果的ID和证据引用，仅执行未完成批次；重建丢失文件只能使用原固定制品。

#### Scenario: Worker 失联后的持久恢复
- **WHEN** REPORT_GENERATE 正在执行且 Worker 被确认失联，任务尚未取消且重试预算未耗尽
- **THEN** SHALL 先围栏旧 attempt，再将同一任务转为持久 PENDING，由既有投递修复器恢复；保留操作者、固定输入、批次检查点和累计预算，投递失败不得丢失恢复事实，重复消息不得重置重试次数。预算耗尽时 SHALL 进入明确失败终态，不扩展其他任务的自动恢复规则。

#### Scenario: 协议升级或配置改变
- **WHEN** v1检查点遇到v2计划，或配置/资源策略/内容摘要已变
- **THEN** SHALL 隔离旧检查点，不拼接为完成结果；旧在途任务仅可在原固定输入可用时构造明确的新计划，保留历史审计和触发者，不取latest源码替代。

### Requirement: Agent 大数据量复核必须通过本地验收
后端 SHALL 在独立Docker资源对超过旧限额的合法证据完成文件协议、分批和检查点回归，并对真实资源超限验证明确终态。相关自有实现及读取器 SHALL 纳入整体和受影响模块至少90%行/分支单元覆盖率。

#### Scenario: 超过旧阈值仍可完整复核
- **WHEN** 合法单条证据超过256KiB且全任务原始证据超过16MiB，实际资源在新配额内
- **THEN** SHALL 可通过分块/分批完成全部预期ID，保留证据摘要与缺口，不以假数据量或早退代替大数据执行。

#### Scenario: 真实超限和语义保护
- **WHEN** 隔离夹具触发真实空间/条数/输出/时间配额或固定输入非法
- **THEN** SHALL 记录可核对的诊断并禁止确定性失败自动重试，不发布残缺增强报告；STANDARD、STALE和当前修复清单判定不被放宽。

### Requirement: 报告 AI 执行失败必须保留真实尝试及批次诊断
报告运行时 SHALL 将一般非零退出、超时、启动异常和资源守护包装的执行异常转换为可追溯安全诊断，绑定实际 task、report、Worker attempt、固定输入与失败批次，不丢弃可用执行事实。公共说明 SHALL 提供中文和英文。

#### Scenario: 中间批次非零退出
- **WHEN** 前序批次已验证成功，后续批次收到非零退出
- **THEN** SHALL 保留失败批次的零基索引/一基序号、总批次、已验证条目/批次、Agent 类型/版本来源、路由、退出码来源、耗时、截断及安全原因分类
- **AND** SHALL 不保存该失败批次为成功检查点、不发布残缺增强报告，不用 INSUFFICIENT_EVIDENCE 填充未完成结果。

#### Scenario: 没有批次或进程事实
- **WHEN** 失败发生在分批前、启动前，或无法确定 CLI 版本
- **THEN** SHALL 将不适用字段表达为 null/UNKNOWN，仍保留实际 task/attempt 和已知阶段；不能从 35% 或可执行文件名推断批次、根因或版本。

#### Scenario: 真实 attempt 与发布标识
- **WHEN** Worker 重试或报告服务生成发布 nonce
- **THEN** diagnostics.attemptId SHALL 等于执行上下文真实 attempt，不等于局部随机发布 ID；所有诊断和领域写入受现有 attempt 围栏保护。

#### Scenario: 收尾错误不能遮蔽原始故障
- **WHEN** 批次失败后预算结算、日志或清理又失败
- **THEN** SHALL 保留主要安全分类并单独记录有界次要失败；取消或失去 attempt 时继续原控制流，不绕过围栏写入报告。

### Requirement: 报告失败摘要必须通过既有授权接口可读且保留历史
后端 SHALL 通过既有报告 summary/复核摘要和任务日志接口提供版本化安全诊断，不新增诊断专用接口、不要求前端同步修改。当前状态与历史尝试事实 SHALL 分离。

#### Scenario: 失败后重试成功
- **WHEN** 同一任务某次失败后最终完整生成报告
- **THEN** 当前报告 SHALL 为成功且不继续展示旧失败为当前错误；任务追加日志 SHALL 可按真实 attempt 查询先前失败与重试决定。

#### Scenario: 历史或未授权读取
- **WHEN** 历史报告没有诊断，或调用者无权访问项目/任务
- **THEN** 历史缺失字段 SHALL 合法为空且不伪造回填；未授权调用 SHALL 继续受既有项目访问控制，不能通过日志、SSE 或下载旁路读取。

#### Scenario: 脱敏诊断跨出口一致
- **WHEN** 用户读取报告详情、任务日志增量/内容/下载或订阅 SSE
- **THEN** SHALL 只观察到已经安全化的诊断，同一诊断身份可关联，原始密钥、完整输出、源码、路径和堆栈不得在任何一个出口出现。

### Requirement: DSH 多批报告故障必须有独立本地证据验收
本 change SHALL 在独立本地 Docker 使用锁定版本真实 DSH、固定 AVX 同类源码及至少 800 个有效扫描候选、本地可控模型接口验证成功和失败恢复；验收 MUST 区分诊断缺陷、受控故障和外部原始故障，不以模拟 Adapter 成功替代真实 CLI 执行。

#### Scenario: 完整报告生成
- **WHEN** 真实 DSH 按固定输入逐批读取证据与源码并写结果
- **THEN** SHALL 覆盖至少 25 批、全部预期唯一 ID、有效证据和合法双语结论，完整校验和制品发布后才成功；记录真实条目数、计划、版本及资源数据。

#### Scenario: 中途故障恢复
- **WHEN** 可控上游在多个成功批次之后导致一次真实 Agent 非零退出，然后恢复
- **THEN** SHALL 记录失败批次与可信原因，在同一任务按预算恢复，仅补执行未完成批次，已验证结果不重复执行，累计预算和触发者保持不变。

#### Scenario: 永久失败或预算耗尽
- **WHEN** 已证实认证/配置等确定性失败，或临时故障持续至预算/attempt 耗尽
- **THEN** SHALL 明确结束且不发布残缺报告，重复投递不得复活终态；STANDARD、历史报告及原有效清单语义不被放宽。

#### Scenario: 原始故障无法复现
- **WHEN** 同类本地输入不能重现外部 DSH 错误
- **THEN** SHALL 交付已确认的诊断修复、本地成功及故障恢复证据，并列明模型、部署、输入差异和缺少的退出证据；不得声称已修复该外部根因或以此跳过必需质量验收。

#### Scenario: 独立单测与全量验收
- **WHEN** 实施交付
- **THEN** SHALL 在默认未启用数据库条件测试的入口完成 Java/自有脚本单测和整体及受影响完整模块至少 90% 行/分支覆盖率，包含未加载源码及新增夹具脚本；数据库测试仅为补充
- **AND** SHALL 核验当前 JaCoCo 实际采集、报告完整性及缺失门禁，从仓库根完整构建默认 Compose 服务并一次 up --wait，使用独立网络/卷/账号，不修改前端、工具源码或远程环境。

### Requirement: 报告必须明确终止确定性桥接准入失败
REPORT_GENERATE SHALL 将可信 guard 拒绝映射为 REPORT_AI_BRIDGE_REQUEST_INVALID，通过既有任务及报告授权接口提供真实 attempt/批次诊断并结束自动重试；不放宽固定输入、检查点和完整发布标准。

#### Scenario: 首批或中间批次准入拒绝
- **WHEN** 任一批次收到有效的确定性 guard 拒绝事件
- **THEN** SHALL 保留 task/report/attempt、batchIndex/batchNumber/totalBatches、已验证数量、reasonCode 和 retryable=false，任务进入明确失败终态
- **AND** SHALL 不自动重投、不记为成功检查点、不发布残缺增强报告、不将未完成项填为 INSUFFICIENT_EVIDENCE

#### Scenario: 临时错误继续有界恢复
- **WHEN** 故障可重试或无法确认根因且现有策略允许恢复
- **THEN** SHALL 保持原触发者、固定计划/配置、已验证检查点、累计预算与真实 attempt，仅补执行未完成批次
- **AND** SHALL 预算耗尽明确终止，重复投递不复活终态，不以本次新错误分类覆盖未知上游故障

#### Scenario: 历史与现有用户数据
- **WHEN** 读取本次修复前的失败或成功报告，或新增强任务失败
- **THEN** SHALL 不推断回填旧失败原因，不修改已发布成功报告、人工决定和确认清单；STANDARD 和既有权限继续成立
- **AND** 当前 summary、追加任务日志和项目 SSE SHALL 表达一致的安全原因和重试决定，不要求新增前端操作

### Requirement: Codex 推理工具闭环必须由完整本地报告验收
本修复 SHALL 使用锁定真实 Codex 0.165.0/OpenCodex 2.94.0、固定源码与扫描输入及本地可控 CHAT 模型完成工具闭环、完整报告与失败恢复验证；简单文本 OK 或模拟 Adapter 结果不得代替。

#### Scenario: 单批真实工具读取与结果生成
- **WHEN** 独立验收项目包含至少 22 个 AVX 同类有效扫描项
- **THEN** SHALL 经真实 CLI 读取固定源码及证据，至少两轮工具回传携带受支持 reasoning，写出完整结果且全部唯一 ID、引用、双语说明通过后发布
- **AND** SHALL 保留上游轮次、工具实际执行、源文件完整性、版本、计划、资源及发布证据；推理正文不落公共诊断

#### Scenario: 多批次成功与故障
- **WHEN** 至少 65 项且多于两批的独立输入触发完整成功、中途瞬时失败后恢复、确定性拒绝或预算耗尽
- **THEN** SHALL 分别验证完整发布、检查点复用、确定性错误一次终止和残缺结果禁止发布，累计预算及身份不重置

#### Scenario: 真实 profile 复跑与证据边界
- **WHEN** 本地具备授权且可访问的同一真实模型配置
- **THEN** SHALL 在独立验收 stack 使用固定 22 条扫描及源码副本验证完整报告，凭据仅通过临时私密配置使用，不修改用户正在测试的 stack
- **AND** 外部服务不可用时 SHALL 明确记录该项未完成及缺少证据，不以可控上游结果宣称真实模型完整验收通过

#### Scenario: 单元覆盖率和全量本地交付
- **WHEN** 实施交付本修复
- **THEN** SHALL 在 Docker 执行默认独立 Java/自有 Python 单元测试，纳入未加载自有代码及新增可执行夹具，整体和完整受影响模块行/分支均至少 90%，验证 JaCoCo 实际采集和缺失报告门禁
- **AND** SHALL 在仓库根完成当前源码完整 Compose 构建及独立 stack 一次 up -d --wait，检查默认服务、Worker、沙箱、probe、动态 profile、DSH/OpenCode/原生路径及子进程清理，不新增常驻代理服务
- **AND** SHALL 记录命令、结果、覆盖率 covered/total、报告位置、镜像/源码/锁文件标识和真实/模拟测试边界；不修改前端、工具源码或远程环境，失败项不得勾选完成

### Requirement: 分条证据必须支持既有 AI 复核恢复
系统 SHALL 使用固定条目、文件、用户配置、策略、读取器和预算身份生成可复验计划。按页物化证据，保持既有预算、触发者、人工优先和完整成功要求。

#### Scenario: 中批失败重启
- **WHEN** 复核在中间批失败后重新领取任务
- **THEN** SHALL 延续累计预算，只复用原计划验证通过的批次。旧计划按旧格式恢复，摘要不符、缺项、重复或超限不得发布残缺报告。

#### Scenario: 生成方式与复核处置
- **WHEN** 同一固定输入生成普通或增强报告
- **THEN** 普通模式 SHALL 不调用 Agent。增强模式无人工优先决定时，确认问题默认待修复，疑似误报及证据不足待复核，最终清单仍须手动提交。

### Requirement: 增强评估必须按原始内容交付疑似文本
报告后端 SHALL 在受控工作目录中按固定版本提供普通文本和非 UTF-8 疑似源码的原始字节，区分可用制品、原文、跳过和真实错误，不统一转码或扩展分析范围。

#### Scenario: 同时包含正常文本、旧编码源码及二进制样本
- **WHEN** 清单含正常文本、带本地编码注释的源文件、错误归类为 INVALID_UTF8 的二进制及带 NUL 的合法宽字符文本
- **THEN** SHALL 对需要恢复的普通文件按有界内容特征判型，结合明确签名、字节序或宽字符结构与文本特征，禁止仅按后缀、NUL 或旧原因码判断。
- **AND** SHALL 原样交付可用及疑似文本，保留路径、换行、BOM 与摘要。明确二进制和无可靠文本迹象的输入 SHALL 跳过并区分原因，不将其输入 Agent 源码目录。

#### Scenario: 文件大小边界和软链接
- **WHEN** 文件大小恰好为 10 MiB、超过 10 MiB，或清单包含软链接和非普通对象
- **THEN** 大小等于上限的安全文本 SHALL 可供读取。超过上限、文件或目录软链接、内部断链、循环链接及不安全对象 SHALL 跳过，不递归、不跟随、不物化链接，不阻塞真实文件处理。
- **AND** 清单中的越界、路径冲突、伪造身份或企图经链接组件向外读写 SHALL 被安全拒绝。不得绕过原有路径防护。

#### Scenario: 最终 Agent 调用
- **WHEN** 报告执行器启动并读取最终提示
- **THEN** SHALL 提供只读 `/app/input/source-metadata.json` 与 `/app/source/`，用版本化元数据关联固定来源、文件键、路径、原始原因、处理动作、可用性、编码提示或未知值及已交付原文的大小和摘要。扫描输入协议保持不变。
- **AND** 最终生效的指令 SHALL 说明如何按需只读尝试解码，禁止修改、执行源码、联网获取文件或将乱码视为可靠证据。指令不得被共享运行时的后续写入覆盖。

### Requirement: 源码缺口必须限定到实际受影响的发现
增强评估 SHALL 保留原始发现及证据，按固定来源和发现身份关联缺口，保留人工处置优先级与最终手动提交。

#### Scenario: 缺失的是无关样本
- **WHEN** 执行目录跳过了无关附件，或某项结论仍有足够的独立可核验证据
- **THEN** SHALL 继续复核并保留有效判断，不得因单个文件缺失将全部项目降级、删减候选或跳过整个增强流程。

#### Scenario: 有效复核但无法核实必要证据
- **WHEN** 某发现依赖的源码无法获取或无法可靠解码，且没有足够的其他证据
- **THEN** 已完成的复核 SHALL 表达 INSUFFICIENT_EVIDENCE 并说明缺口。没有人工决定时默认待复核，不输出 REMOVE 或自动排除，不以猜测编码生成新位置。
- **AND** 执行失败、输出不合法或缺少必需复核结果时 MUST NOT 用证据不足伪造完整成功，禁止发布残缺增强报告。

### Requirement: 源码准备必须提供可追踪诊断与分类重试
报告任务 SHALL 区分预期不可用、确定性准备错误和暂时性存储故障，并保留报告与任务两侧可核对的错误码和双语安全说明。

#### Scenario: 正常完成或部分跳过
- **WHEN** 完成源码准备或遇到可跳过的不可用文件
- **THEN** SHALL 记录文件总量、制品提供数、原文提供数、跳过数、分原因计数及耗时，提供有界脱敏摘要，禁止记录源码内容、绝对路径、完整文件清单或凭据。预期跳过不得触发任务重试。

#### Scenario: 声明可用的输入缺失或损坏
- **WHEN** 可浏览记录缺 ID、实际制品记录或对象确认缺失、路径违规、版本或摘要不匹配
- **THEN** SHALL 在启动 Agent 前终止并保留具体原因、SOURCE_PREPARE、真实任务、报告和 attempt 身份。没有批次与退出码时不伪造事实，不发布结果，不以 TASK_HANDLER_FAILED 覆盖原因，不自动重试确定性失败。

#### Scenario: 暂时性存储异常及终止
- **WHEN** 已识别存储超时或临时服务故障，或用户取消、尝试失去租约
- **THEN** 暂时性故障 SHALL 沿用已有有界重试，不能仅根据统一包装后的对象缺失码禁用重试。取消与失租 SHALL 遵守既有终止与发布围栏。所有出口均须回收本次临时工作区，不污染其他 attempt。

### Requirement: 报告复核必须支持配置分批和输出上限
后端 SHALL 对报告 AI 复核独立配置分批策略及结果文件大小限制，API 和 Worker 使用一致的配置。报告 readiness 的 `inputBudget.limits` SHALL 返回生效值。配置不得改变独立增强扫描、迁移修复或普通报告的行为。

#### Scenario: 分批复核与恢复
- **WHEN** `RVPORT_REPORT_AI_REVIEW_BATCHING_ENABLED` 为默认值 `true` 且存在可投影的 KB 发现
- **THEN** SHALL 按稳定顺序分批，`RVPORT_REPORT_AI_REVIEW_MAX_BATCH_ITEMS` 默认 32 条，范围 1 至 10000。输入软阈值 `RVPORT_REPORT_AI_REVIEW_MAX_BATCH_INPUT_BYTES` 默认 1048576 字节，设为 0 时只关闭该软阈值。增加下一项会超过任一生效阈值时另起一批，超过软阈值的单项在硬限制内单独成批。
- **AND** 同一任务重试时 SHALL 只恢复身份一致且校验通过的批次，全部批次完成并通过完整性校验后才发布。

#### Scenario: 关闭分批
- **WHEN** 分批关闭且存在可投影的 KB 发现
- **THEN** 每次尝试 SHALL 将全部可复核发现交给同一次执行器调用，忽略分批条数和输入软阈值，保留总条数、工作区与单批输出限制。超限时不得截断或自动拆批。

#### Scenario: 输出文件恰好达到或超过上限
- **WHEN** 执行器生成增强结果文件
- **THEN** 后端 SHALL 使用 `RVPORT_REPORT_AI_REVIEW_MAX_BATCH_OUTPUT_BYTES` 校验实际文件字节数，默认 268435456 字节（256 MiB），配置须大于 0 且小于工作区预算。等于上限时继续流式解析和完整性校验。
- **AND** 超出上限时 SHALL 以 `REPORT_AI_OUTPUT_LIMIT_EXCEEDED` 终止，记录 `VALIDATE_OUTPUT`、`BATCH_OUTPUT`、实际字节数和限制，不自动重试或发布残缺报告。
