# source-repair-publication 规范

## Purpose

规定人工和 AI 修复共享的隔离会话、租约围栏、运行与项目提交映射，以及可恢复发布、审计和事件一致性。

## Requirements

### Requirement: 人工和AI修复必须共用受控提交发布协议
后端 SHALL 提供人工修复保存适配器及 AI Worker 内部发布端口，共用会话、提交登记、审计和事件机制。提交只推进 head，MUST NOT 自动推进基线或伪造修复成功验证。

#### Scenario: 人工保存
- **WHEN** 授权用户在有效会话内保存文件修改
- **THEN** SHALL 校验预期内容和路径，生成一个有效提交、记录 MANUAL_REPAIR 和实际操作者；无变化返回 NO_CHANGES。

#### Scenario: AI 发布
- **WHEN** 真实执行上下文持有有效会话和 attempt 租约，并发布候选结果提交
- **THEN** SHALL 校验任务/项目/操作者、冻结报告输入、运行基线及已验证结果的 source 子树，生成 expectedHead 的单父项目提交并登记 AI_REPAIR；运行提交无需是项目提交的后代，不信任客户端声明的 actor 或路径。

#### Scenario: 接入已有AI迁移执行
- **WHEN** 本 change 完成交付
- **THEN** SHALL 在现有迁移创建、执行、结果校验、终态和恢复流程调用发布端口，以真实容器集成验收；不增加无鉴权回调或公开调试路由。

#### Scenario: 运行marker与项目提交分离
- **WHEN** 运行产生无改动 marker 或未经结果校验的 agent-finish 提交
- **THEN** SHALL 保留运行审计但不发布项目提交；有效结果无源码变化返回 NO_CHANGES，部分成功保留逐项未完成事实，失败/取消的部分修改不得自动发布。

#### Scenario: 发布映射及重试
- **WHEN** 校验成功的运行 source 子树发布至项目
- **THEN** SHALL 保存 runId、运行 base/result SHA、结果版本、树摘要与项目 base/result SHA/revision 的唯一映射，只纳入源码，不包含运行元数据；重复发布返回同一映射。

### Requirement: 修复会话必须隔离写入并保护并发提交
后端 SHALL 使用独立候选工作目录、项目级持久租约与 fencing 控制写入，MUST NOT 修改任何已发布基线目录。基线确认、导入和修复发布 SHALL 互相执行一致的 CAS 校验。

#### Scenario: 同时保存与确认
- **WHEN** 两个请求从相同 expectedHead 开始保存或确认
- **THEN** SHALL 只允许一个符合最新租约和版本的操作发布，另一个明确冲突且不覆盖代码。

#### Scenario: 失效Worker晚到
- **WHEN** Worker 重启、任务取消或新 attempt 已替换旧租约
- **THEN** 旧会话发布 SHALL 被拒绝，即使结果 commit 已在磁盘存在。

#### Scenario: 放弃及非受控修改
- **WHEN** 用户放弃未发布会话
- **THEN** SHALL 只清理该候选空间，保留已发布提交并恢复对应 READY/BASELINE_PENDING。
- **WHEN** 检测到不可信脏状态或对象缺失
- **THEN** SHALL 进入 RECOVERY_REQUIRED，禁止基线确认及新分析。

### Requirement: 提交发布必须可恢复并与事件登记一致
后端 SHALL 在 Git 准备操作日志、对象保护与数据库发布事务之间建立可恢复协议，并使用幂等 operationId 保证登记唯一。

#### Scenario: 数据库发布前崩溃
- **WHEN** Git 对象已创建但提交登记事务未成功
- **THEN** 对象 SHALL 不作为已发布 head 展示，不发送成功事件；恢复后校验身份再继续或清理未引用候选。

#### Scenario: 数据库发布后广播或ref更新失败
- **WHEN** 提交事实及事件已持久化，但广播或展示 ref 更新失败
- **THEN** SHALL 保留成功事实、按日志重建 ref并允许 SSE 补发，不重复生成提交或回滚已确认历史。

#### Scenario: 重复发布
- **WHEN** 同一会话相同 operationId 和请求内容重放
- **THEN** SHALL 返回原提交范围与版本；异体重放 SHALL 拒绝，审计及事件不得重复写入。

#### Scenario: 自身状态变化与恢复
- **WHEN** 当前任务持有自己的 EDITING 租约，或已发布后恢复尚未完成的 ref/投影/终态
- **THEN** SHALL 按所属会话及持久发布操作恢复，不能因自己造成的 EDITING/head/第五来源变化拒绝自身或重跑模型；其他操作造成的身份替换仍拒绝

### Requirement: 源码事件后的权威工作流读取必须与提交事实一致
后端 SHALL 复用 SOURCE_WORKSPACE_UPDATED、SOURCE_COMMIT_UPDATED 和 SOURCE_BASELINE_UPDATED，在事实事务中登记事件并于提交后广播。overview SHALL 在一致读取中返回源码身份、当前节点、报告/清单资格和事件游标，不得混用不同工作区版本。

#### Scenario: 人工或AI提交后刷新
- **WHEN** 人工保存或 AI 发布提交成功且客户端收到源码提交事件
- **THEN** 新发起的 overview 查询 SHALL 对应该 workspaceVersion 或更高版本，返回一致的 BASELINE_PENDING 门禁或后续状态；历史任务终态 SHALL 不变
- **AND** 事件 SHALL 包含既有源码版本和重新查询标记，不携带完整源码、报告、diff、内部路径或凭据

#### Scenario: 确认及自动链
- **WHEN** 用户确认最新基线并选择仅确认、KB后普通报告或KB后AI增强报告
- **THEN** 基线事件后 overview SHALL 以新 revision/generation 计算节点和实际自动链进度，不沿用旧 DONE，不由查询额外创建任务

#### Scenario: 并发读取与发布失败
- **WHEN** 查询与发布/确认并发，或写事务失败
- **THEN** 并发查询 SHALL 返回完整旧快照或完整新快照，失败事务不得广播成功；不得返回新源码身份配旧当前完成的混合响应

#### Scenario: 重放与乱序
- **WHEN** 提交/确认请求幂等重放，或 SSE 断线重放、重复/乱序到达
- **THEN** SHALL 不重复生成提交或任务，客户端按既有游标和重新查询合同获得当前状态，不依赖旧事件载荷直接覆盖新状态

#### Scenario: 权限与历史访问
- **WHEN** 源码变化后用户访问旧报告、固定源码或修复 diff，或其他账号请求项目 overview/SSE
- **THEN** 已授权历史访问 SHALL 保留固定版本内容；所有查询和订阅 SHALL 继续执行项目访问校验，不因新状态投影泄露跨项目事实

#### Scenario: 领取编辑租约后刷新
- **WHEN** 无候选提交的 READY 工作区因当前迁移领取租约变为 EDITING 并发出 SOURCE_WORKSPACE_UPDATED
- **THEN** 刷新 SHALL 保留已确认基线有效结果，推荐当前有效 ai-migration 并禁用冲突新动作
- **AND** SHALL 返回 hasPendingBaseline=false、canConfirmBaseline=false，不将租约版本增长解释为新源码提交

#### Scenario: 放弃取消失败和无源码变化
- **WHEN** 发布前放弃/失败/取消清理，或校验结果为 NO_CHANGES
- **THEN** SHALL 沿用 SOURCE_WORKSPACE_UPDATED 表达租约释放，不发送 SOURCE_COMMIT_UPDATED 或创建空提交
- **AND** 刷新 SHALL 按实际 head/base 与各域 Context 重新计算；原来没有候选时不提示新基线，原有候选不得丢失

#### Scenario: 发布收尾恢复
- **WHEN** 数据库已登记不同 head 而 ref 或任务终态收尾失败
- **THEN** 事件与查询 SHALL 保留真实提交事实，恢复期间 canConfirmBaseline=false；恢复成功后按实际候选恢复确认资格
- **AND** 重试及 SSE 补发不得重复生成项目提交/任务，不能因任务失败把已发布提交假装不存在

### Requirement: 源码发布事件必须刷新独立验证上下文
项目级 SSE SHALL 在修复发布、恢复、回滚和基线确认事务提交后提示刷新 validationContext、overview、readiness 和受影响 latest；事件和读取 MUST NOT 自动确认基线、创建验证任务或重放 Agent。

#### Scenario: 完整发布与同一基线确认
- **WHEN** 正式发布 B 或随后确认同一 B
- **THEN** 刷新 SHALL 分别得到 B 的验证目标、以及分析基线切换但验证身份不变；所有双语状态与身份一致

#### Scenario: 编辑与发布失败
- **WHEN** 仅领取租约或发布前失败取消
- **THEN** 刷新 SHALL 保留原已发布目标，只反映执行阻塞或租约释放，不捏造新候选

#### Scenario: 重连和旧事件晚到
- **WHEN** 事件重复、断线重连或旧任务完成事件晚于新提交
- **THEN** 权威读取 SHALL 按同一快照返回当前发布事实，旧事件不能回退验证目标或污染当前节点

### Requirement: 展开依赖必须参与统一修复发布并保留来源
已展开目录 SHALL 与主源码共用既有人工和 AI 修复会话、提交、审计、diff、回滚及验证源码选择协议。新修复 revision SHALL 继承来源清单，MUST NOT 创建嵌套 Git 仓库、推送依赖上游或把原依赖 SHA 宣称为修复后的来源版本。

#### Scenario: 同次修改主源码和依赖
- **WHEN** 有效人工会话或通过既有结果校验的 AI 运行修改主文件及展开子模块文件
- **THEN** SHALL 在顶层生成同一项目修复提交，固定 diff 能查看两处变化，head 推进而 baseline 不自动改变；仍保留原主提交及依赖提交来源。

#### Scenario: 回滚和后续验证
- **WHEN** 用户回滚展开目录修改或对已发布修复执行平台构建和部署
- **THEN** SHALL 使用所选择的固定托管提交完整目录，并继承对应来源；不访问子模块远端、不与 AI 内部验证互认成功状态。

#### Scenario: 未来依赖迁移方向
- **WHEN** 本变更实施完成
- **THEN** 展开实现入口和中文文档 SHALL 含明确 TODO：未来创建或关联依赖迁移项目，先完成依赖迁移并发布固定结果，再回到父项目继续迁移。
- **AND** 本次 SHALL 不创建依赖项目、不实现跨项目调度或推送，只提供单仓库临时展开策略。
