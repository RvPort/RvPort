# ai-migration-runtime Specification

## Purpose

TBD - created by archiving change add-ai-migration-task. Update Purpose after archive.

## Requirements

### Requirement: 投影条目必须使用跨运行稳定身份并遵循过滤与映射规则

后端 SHALL 将当前有效报告的全部可投影 SCANNER 条目 投影为 `scan_result.json` 条目集合，条目 `id` SHALL 使用 `evidence.scannerFindingId`，`sourceFindingIds` SHALL 携带对应报告条目 ID；投影 MUST NOT 以每运行变化的 `fingerprint` 或数据库 UUID 作为跨运行身份。

#### Scenario: 过滤不可迁移条目
- **WHEN** 某 finding 的 `evidence.actionable` 为 false、`conclusionStatus` 为 inactive，或 severity 为 info 且非 actionable
- **THEN** SHALL 不产生投影条目，原始 finding 保留
- **AND** 相同 `scannerFindingId` 的重复 finding SHALL 只保留一条

#### Scenario: solver_type 映射
- **WHEN** 投影 `fact.kind`
- **THEN** `solver_type` SHALL 取 riscv-migrate 技能协议的整数枚举：intrinsic_call 与 vector_type SHALL 映射 1；macro_invocation、macro_replacement 与 header_include SHALL 映射 3；compiler_flag 与 build_argument SHALL 按构建文件类型映射 0（Makefile）或 10（CMake 等）；test_asset SHALL 跳过；未识别的 kind SHALL 兜底 3
- **AND** `architecture_probe` 一个 kind 涵盖汇编、宏、构建选择三种性质，SHALL 再按 `evidence.findingType` 与文件类型细分：汇编文件（`.S`/`.s`/`.asm`）归 5；汇编指令与内联汇编候选归 4；构建选择与测试选择类按构建文件类型归 0 或 10；其余（架构标识符候选、平台宏引用、目标属性候选）归 3
- **AND** 主分类 MUST 以 `evidence.factKind` 为准，MUST NOT 以 `findings.category`（即 `evidence.findingType`）替代——同一个 findingType 可对应多种 factKind，混用会把不同性质的事实并为一类；findingType 仅用于上述 kind 内部的细分
- **AND** 条目 SHALL 同时给出与整数一致的 `solver_name` 与 `solver_description`

> 修订记录（2026-11-24）：`solver_type` 原为平台自定义的字符串（intrinsics / macros / inline_asm / asm_file /
> build_makefile / build_cmake / headers），技能按协议的整数枚举分流，字符串值会全部失配；且旧规则把所有
> architecture_probe 归为内联汇编，构建文件条目因此被套上汇编的完整流程。现改为整数枚举并按 findingType 细分。

#### Scenario: 一对多展开
- **WHEN** 单个 finding 展开为多条目
- **THEN** 子条目 SHALL 共享同一 `sourceFindingIds`
#### Scenario: 报告为唯一输入
- **WHEN** 构造迁移投影
- **THEN** SHALL 按 migration-report-loop 读取冻结报告，不按复核状态筛选；MANUAL/缺稳定身份跳过，适配数、最终条数和过滤/去重原因分别记录
- **AND** MUST NOT 从 KB latest 回填或用 sourceRefId 替代报告项ID；既有 solver 映射不因项目基线功能改写

### Requirement: 条目文件必须遵循 riscv-migrate 技能协议结构

后端写出的 `input/scan_result.json` SHALL 采用 riscv-migrate 技能协议的结构：顶层为计数与两个条目数组，条目使用协议定义的字段集，`file_path` SHALL 是 agent 实际能打开的绝对路径（工作区里 `source/` 之下，容器模式为 `/app/source/<相对路径>`）。平台的知识库扫描不产出「缺失架构实现」类条目，`missing_class` SHALL 为空数组。

#### Scenario: 条目文件结构
- **WHEN** 后端写出 `input/scan_result.json`
- **THEN** 顶层 SHALL 为 `target`、`suggestion_class_count`、`missing_class_count`、`suggestion_class[]`、`missing_class[]`，且 `suggestion_class_count` SHALL 等于 `suggestion_class` 的长度
- **AND** 每个条目 SHALL 含 `class_type`、`file_name`、`file_path`、`solver_name`、`solver_type`、`solver_description`、`start_line`、`end_line`、`migration_suggestion`、`status`、`marking`
- **AND** 平台专有字段（`id`、`sourceFindingIds`、`symbol`、`matched_text`、`severity`、`blocking`、`uncertain`、`description`、`evidence`）SHALL 作为附加字段一并输出，`id` 供后端核对 agent 的结论
- **AND** `start_line` SHALL 不大于 `end_line`；行区间缺失或倒置时 SHALL 退化为单行
- **AND** 已由协议字段表达的信息（文件相对路径、行号、建议文本）MUST NOT 再以别的字段名重复出现

### Requirement: 任务创建必须满足资格条件并固定执行身份

后端 SHALL 仅在项目源码工作区 READY、存在真实当前有效报告且可执行投影大于零且触发者已绑定 `AI_MIGRATION` 阶段模型时允许创建；inputSnapshot SHALL 内嵌触发者模型选择，执行时 SHALL 复核归属与一致性。

#### Scenario: 无有效报告或零条目
- **WHEN** 当前报告缺失/失效、源码不满足门禁或最终投影条目为零
- **THEN** SHALL 拒绝创建并返回双语原因，不投递任务

#### Scenario: 阶段未绑定
- **WHEN** 触发者未绑定 `AI_MIGRATION` 阶段的模型 profile 或 agent runtime，或绑定已禁用
- **THEN** SHALL 返回明确业务错误
- **AND** 任务请求 MUST NOT 直接提交 base URL、API key 或模型参数

#### Scenario: 防换绑
- **WHEN** 执行时解析到的 taskId、profile 或 runtime 与持久化引用不一致
- **THEN** SHALL 以业务错误失败，不使用新绑定继续
#### Scenario: 冻结报告和源码
- **WHEN** 任务创建及执行复检
- **THEN** SHALL 校验持久报告 contextHash、投影版本/摘要、projectBaseCommit、sourceRevision 与个人选择，保存固定输入；不新增 KB 成功或确认清单前置

### Requirement: Agent 执行必须在隔离 workspace 内保持输入完整性

后端 SHALL 在独立 workspace 内组装 `input/scan_result.json`、`input/manifest.json`、从冻结项目提交物化的完整受支持 `source/` 和只读 `baseline/` 与 `.opencode/agent/` 技能；执行前后 SHALL 对输入文件做 hash 校验；workspace 在产物入库后 SHALL 仅清理可再生临时物，保留运行仓库与历史引用。
（容器模式的技能随执行器镜像内置、不释放到 workspace，见 `add-ai-migration-executor`；两种模式共用同一份条目文件，`file_path` 按各自模式下 agent 实际看到的 `source/` 位置定位。）

#### Scenario: 固定完整源码物化
- **WHEN** 组装 source 树
- **THEN** SHALL 物化固定提交的完整受支持源码树，投影定位缺失单独计入 manifest；不能用可变 workingCopyPath 或原压缩包代替已修复提交
- **AND** 物化路径 MUST 经服务端路径校验且不跟随符号链接逃逸

#### Scenario: 输入被篡改
- **WHEN** 执行后输入文件 hash 与执行前不一致
- **THEN** SHALL 以业务错误失败并保留日志证据

#### Scenario: stdout 合同
- **WHEN** agent 执行完成
- **THEN** 最终回复 SHALL 仅一行 `DONE` 或 `FAIL: <原因>`，全部结果 MUST 写入 `output/` 文件
#### Scenario: 重试保护现场
- **WHEN** 同 runId 重试且原租约被新 attempt 接管
- **THEN** SHALL 验证固定基线和输入 hash、保留运行 source/ 修改与 marker；不得重新物化覆盖现场，旧 attempt 不得发布

### Requirement: 迁移结果必须经过校验并作为产物入库

后端 SHALL 校验 `migration_result.json`：条目 id 必须属于投影集合、不得重复、缺失计数明确；条目状态仅允许 `DONE`、`NO_WORK_NEEDED`、`PENDING`；`migration-diff.patch` SHALL 与结果一同入库并登记归档候选。

#### Scenario: 结果含未知或重复条目
- **WHEN** 结果包含投影集合外的 id 或重复 id
- **THEN** SHALL 计入 unknown/duplicate 计数并在摘要中体现，不静默丢弃

#### Scenario: 校验完全失败
- **WHEN** 结果文件缺失、非法或全部条目缺失
- **THEN** 任务 SHALL FAILED，不产出成功产物

#### Scenario: 部分成功
- **WHEN** 部分条目完成而其余为 PENDING 或 NO_WORK_NEEDED
- **THEN** 任务 SHALL 允许成功并记录分类计数
#### Scenario: 校验后发布项目源码
- **WHEN** 结果合同及固定输入完整性校验成功
- **THEN** SHALL 调用受控发布适配器，保存运行 source 树与项目提交映射；合法部分成功保留逐项状态，无源码变化不建空提交
- **AND** 发布失败 SHALL 持久化可恢复 publicationState，不丢弃已验证结果重新调用模型，不宣称项目代码已更新

### Requirement: 失败语义必须区分基础设施错误与不可重试业务错误

后端 SHALL 将模型未配置、零条目、agent 输出非法定义为不可重试错误并直接 FAILED；超时 SHALL 由执行预算强制；取消 SHALL 响应协作取消检查。

#### Scenario: 不可重试错误
- **WHEN** 发生 `AI_MIGRATION_MODEL_NOT_CONFIGURED`、`AI_MIGRATION_NO_ENTRIES` 或 `AGENT_OUTPUT_INVALID`
- **THEN** 任务 SHALL 直接进入 FAILED，不进入重试队列

#### Scenario: 超时与取消
- **WHEN** 执行超出阶段模型配置的运行时限或收到取消
- **THEN** SHALL 终止执行并按超时/取消语义落终态，workspace 清理不阻塞终态写入

### Requirement: 迁移执行不得改变扫描域状态

`AI_MIGRATION` 执行 MUST NOT 修改 findings 状态、扫描运行记录或既有扫描产物；结果 SHALL 保存在运行产物、日志、受控项目发布映射及独立报告迁移投影中；这些新增事实 MUST NOT 改写原始扫描证据或伪造构建验证。

#### Scenario: 扫描数据只读
- **WHEN** 迁移任务执行完成
- **THEN** findings 表与扫描产物 SHALL 与执行前一致

### Requirement: 容器执行必须保持既有 workspace 完整性合同

后端 SHALL 在隔离 workspace 内组装 `input/scan_result.json`、`input/manifest.json`、从冻结项目提交物化的完整受支持 `source/` 和只读 `baseline/` 与技能装载，并在独立执行器容器内执行；执行前后 SHALL 对输入文件做 hash 校验；workspace 在产物入库后 SHALL 仅清理可再生临时物，保留运行仓库与历史引用。

#### Scenario: 固定完整源码物化
- **WHEN** 组装 source 树
- **THEN** SHALL 物化固定提交的完整受支持源码树，投影定位缺失单独计入 manifest；不能用可变 workingCopyPath 或原压缩包代替已修复提交
- **AND** 物化路径 MUST 经服务端路径校验且不跟随符号链接逃逸

#### Scenario: 输入被篡改
- **WHEN** 执行后输入文件 hash 与执行前不一致
- **THEN** SHALL 以业务错误失败并保留日志证据

#### Scenario: stdout 合同
- **WHEN** agent 执行完成
- **THEN** 最终回复 SHALL 仅一行 `DONE` 或 `FAIL: <原因>`，全部结果 MUST 写入 `output/` 文件
#### Scenario: 重试保护现场
- **WHEN** 同 runId 重试且原租约被新 attempt 接管
- **THEN** SHALL 验证固定基线和输入 hash、保留运行 source/ 修改与 marker；不得重新物化覆盖现场，旧 attempt 不得发布

### Requirement: 工作流迁移状态必须校验输入和发布适用性
overview SHALL 按项目、冻结源码 revision/项目基线提交、报告 ID/Context 和既有投影身份确定迁移运行是否适用于当前流程，使用匹配输入的最新运行，不得直接采用项目任意最近运行。当前有效活动运行 SHALL 提供迁移修复导航焦点，临时编辑占用与实际新提交 SHALL 分别判定。仅改变只读派生状态，MUST NOT 改变迁移条目选择、创建门禁、个人模型绑定或执行恢复规则。

#### Scenario: 当前运行与历史运行混排
- **WHEN** 项目最新历史记录属于其他源码或已替换报告，另有匹配当前输入的运行
- **THEN** SHALL 确定性选择当前输入的最近运行；同输入最新失败/重试不得被更早成功掩盖
- **AND** 无匹配运行时 SHALL 返回 PENDING 和可解释原因，canStart 由既有资格计算，不借用历史成功/失败/运行中状态

#### Scenario: 同源码替换报告
- **WHEN** 源码不变但 reportId、Context 或既有执行输入投影身份已不匹配
- **THEN** 旧运行 SHALL 不使当前节点 DONE，返回 AI_MIGRATION_CONTEXT_CHANGED；创建资格 SHALL 仍由当前有效报告、可投影条目、个人绑定和源码门禁决定，不新增确认清单前置

#### Scenario: 身份信息不完整
- **WHEN** 无法从现有持久元数据确定运行输入身份
- **THEN** SHALL 保留其历史详情，不猜测为当前完成，返回 AI_MIGRATION_INPUT_IDENTITY_UNAVAILABLE；overview SHALL 不因缺少记录而抛出未处理异常

#### Scenario: 自身写会话
- **WHEN** 当前迁移任务持有有效项目写会话及 attempt 租约，固定输入受到现有协议保护，工作区为 EDITING
- **THEN** 该迁移节点 SHALL 为 RUNNING；未发布不同项目提交且无需恢复时 SHALL 推荐 ai-migration，保留当前基线的有效扫描及报告；新冲突任务仍被阻止，其他任务或历史会话 MUST NOT 借此获得资格
- **AND** overview 查询 MUST NOT 触发执行、模型请求、发布恢复或修改任务

#### Scenario: 修复成功发布后确认基线
- **WHEN** 迁移结果发布到项目 head 并随后被用户确认为新基线
- **THEN** 发布后、确认前节点 SHALL 表达 SOURCE_BASELINE_PENDING；确认后旧运行 SHALL 仍属于原输入，不能仅因项目 resultCommit 等于新 baseline 判定新轮 DONE
- **AND** run.status、运行级 base/result、项目发布映射、原报告及固定 diff SHALL 保持真实可追溯

#### Scenario: 无变化及部分成功
- **WHEN** 有效运行成功但未改变源码，或按原协议合法部分成功
- **THEN** 无变化 SHALL 不生成候选提交；当前身份仍有效时可返回执行 DONE，但 SHALL 保留逐项结果及未完成事实，不表示全部问题已修复或构建测试成功

#### Scenario: marker、回滚与发布恢复
- **WHEN** 仅生成运行 marker、失败/取消的局部修改、运行级回滚，或项目发布尚未完成
- **THEN** SHALL 依据真实项目发布记录判定源码更新，不从运行 Git HEAD 推断项目 head；成功发布新项目提交后才适用候选基线门禁
- **AND** 自身已发布后的终态恢复 SHALL 继续复用原恢复协议，不因新的第五来源或自身状态变化重新调用模型

#### Scenario: 领取租约前的当前运行
- **WHEN** 工作区 READY 且当前输入匹配的任务为 PENDING、QUEUED 或 RUNNING，尚未获得编辑租约
- **THEN** SHALL 推荐 ai-migration，不以缺少会话误判为无当前任务；既有任务幂等及重复启动保护 SHALL 保留

#### Scenario: 无效会话不得冒充当前执行
- **WHEN** 会话过期、task 已终态、attempt 被替换，或项目/actor/task/runId/head/version/generation/报告投影身份不匹配
- **THEN** SHALL 不把它作为当前活动迁移抢占推荐；未释放租约仍按编辑占用禁止冲突任务，不提示无依据的新基线
- **AND** 普通有项目访问权限的非触发者 SHALL 获得相同真实运行结论，不读取或暴露个人密钥

#### Scenario: 发布前失败和取消
- **WHEN** 当前运行失败或取消但从未登记不同项目 head
- **THEN** SHALL 保留任务真实终态并走现有安全清理，不能因运行候选修改或 marker 产生基线确认提示
- **AND** 租约释放后 SHALL 重新计算真实主线资格；清理前不得伪造 RUNNING

#### Scenario: 发布后收尾失败
- **WHEN** 已登记不同项目 head 后任务终态更新、ref 或投影收尾失败
- **THEN** SHALL 以真实发布记录展示候选或恢复状态，不能仅以任务未成功取消已公开的新基线事实
- **AND** 恢复 SHALL 复用原操作与输入身份，不重跑模型或重复发布

### Requirement: AI 迁移源码必须保留合法 Git 软链接并隔离非源码输入

后端 SHALL 在隔离执行器与进程执行路径中原样传递合法 Git 源码链接。运行级 baseline、source 各自形成独立边界，MUST NOT 将工作区、其他项目或执行器宿主目录视为合法目标。Agent 输入、技能、结果和控制文件约束保持不变。

#### Scenario: 迁移未改动已有链接

- **WHEN** 已确认基线含内部文件、目录、回指、循环或断链，Agent 仅修改真实源码或没有修改
- **THEN** 工作区准备、基线比对、运行提交、diff、MIGRATION_SOURCE 快照和受控发布保留相同链接，不生成由复制或忽略链接导致的虚假变更
- **AND** 保留既有迁移输入、运行源码树映射、重试与回滚规则，不因已有合法链接导致任务失败

#### Scenario: Agent 新增或修改链接

- **WHEN** 受支持的修复输出改变链接、普通文件类型或中间目录
- **THEN** SHALL 在读取差异、归档及提交发布前分别确保操作针对已验证内容，对合法变更记录真实差异
- **AND** 链接指向同级 input、baseline、运行仓库元数据或其他外部目标时应明确拒绝，不能读取目标内容、发布成功产物或更新项目源码

#### Scenario: 非源码控制文件仍受保护

- **WHEN** Agent 替换受保护输入、结果文件、补丁文件或其父路径为链接
- **THEN** SHALL 按既有完整性检查拒绝，记录安全诊断并按原流程清理或释放租约，恢复时不得复用被替换内容
