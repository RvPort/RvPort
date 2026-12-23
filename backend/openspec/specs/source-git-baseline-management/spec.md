# source-git-baseline-management 规范

## Purpose

规定 Git 和压缩包来源的受管理提交、初始与当前基线、最新候选、显式基线确认、历史读取及本地质量验收。

## Requirements

### Requirement: 所有新源码必须进入受管理的提交存储
后端 SHALL 将 Git 导入及压缩包上传统一为受管理 Git 提交，分别保存来源、初始提交、当前基线和最新提交，首次成功导入才自动建立初始基线。含子模块的 Git 同步 SHALL 完整展开后创建托管提交，区分上游来源与托管版本。压缩包 SHALL 以清理及展开后的实际工作树创建平台提交。

#### Scenario: 首次 Git 导入
- **WHEN** 指定分支或指定 commit 成功导入且不含子模块
- **THEN** SHALL 固定实际取得的提交，initial、baseline、head 指向该提交，不在后续执行时跟随远端最新值。

#### Scenario: 首次含子模块Git导入
- **WHEN** 固定主提交及所有递归子提交成功取得并转换为普通树
- **THEN** SHALL 创建新的托管提交 B，并使 initial=baseline=head=B；保留主来源 O 和每个依赖锁定版本，不将未展开 O 作为完整平台基线。

#### Scenario: 首次压缩包导入
- **WHEN** 压缩包安全解包并满足源码要求
- **THEN** SHALL 使用平台受控配置初始化仓库并提交，保存 ARCHIVE 来源且 initial=baseline=head。
- **AND** SHALL 从最终工作树移除所有层级的 `.git` 目录及文件，不继承上传仓库历史、配置、凭据、hooks 或 filter。上传仓库的 HEAD 不得成为平台初始提交或其父提交，失败不得发布半成品基线。

#### Scenario: 后续导入不推进基线
- **WHEN** 已有工作区接收新的压缩包或快进 Git 同步
- **THEN** SHALL 只登记新提交并推进 head，不更新 baseline；非快进同步 SHALL 明确拒绝，不丢弃本地修复。
- **AND** 已进入展开模式的 Git 同步 SHALL 按来源谱系和平台 head 共同判断，无本地修复时创建当前托管 head 的单父提交，不用原始 SHA 直接替换托管链。

#### Scenario: 已有仓库的工作区与 HEAD 不同
- **WHEN** 上传包包含修改、未跟踪文件、在工作区已删除的路径或与上传历史不一致的子模块内容
- **THEN** 平台 SHALL 以包内实际文件及已补齐的依赖创建无父提交的首次基线，保留 `ARCHIVE` 来源，不恢复已删除文件，不按上传的 index 或忽略规则排除包内源码，不伪造远端 Git 来源清单
- **AND** 后续扫描、报告、人工和 AI 修复、构建、部署 SHALL 按各自既有版本选择规则读取相应固定树，包含普通依赖目录，不包含上传的 Git 管理数据

#### Scenario: 重复上传与实际变更
- **WHEN** 用户再次上传，差异只涉及被剔除的 Git 管理数据且最终文件树相同
- **THEN** 后端 SHALL 复用当前版本，维持 NO_CHANGES 行为，不创建空提交、重复源码变更事件或新的基线代
- **AND** 若最终文件树发生变化，SHALL 在已有托管 head 之上登记候选，保留历史与当前确认基线，继续要求显式确认。已有工作区请求 `activate=true` SHALL 在解包或获取前拒绝

#### Scenario: 依赖准备期间发生竞争或发布中断
- **WHEN** 准备期间工作区版本或 head 发生变化，或提交发布出现异常
- **THEN** SHALL 按既有权限、租约和预期版本拒绝过期写入。发布前失败不得创建成功版本或成功 SSE，已登记但收尾失败 SHALL 依原持久回执恢复同一提交，不重复补取、建仓或推进基线

### Requirement: 分析基线必须由用户显式确认最新提交
后端 SHALL 仅允许在源码 clean、无活动写会话且最新提交已完整登记时，按预期 head、baseline、工作区版本和幂等键确认新基线。MUST NOT 自动确认修复提交或允许旧激活入口绕过。

#### Scenario: 确认最新提交
- **WHEN** 用户确认符合预期的最新提交并选择后续模式
- **THEN** SHALL 原子切换活动源码 revision、递增 baselineGeneration、保存确认审计并发布基线事件。

#### Scenario: 并发及重复确认
- **WHEN** 另一操作已推进 head 或基线，或请求携带过期 workspaceVersion
- **THEN** SHALL 返回冲突且不改变基线、不创建链。
- **WHEN** 相同操作者以相同幂等键重放相同确认请求
- **THEN** SHALL 返回原确认和任务链；同键异体 SHALL 拒绝。

#### Scenario: 无新提交或工作区不完整
- **WHEN** head 已是基线，或工作区正在写入、含未提交变化、等待恢复
- **THEN** 新确认请求 SHALL 返回明确原因，不制造空确认或后台任务。

### Requirement: 源码版本身份必须不可变且可按固定提交重建
每个登记提交 SHALL 绑定不可变源码版本和内容身份。已用于分析、报告、修复或确认的对象 MUST NOT 因 head 推进而改写、丢失或被清理。展开子模块的内容 SHALL 包含在固定托管树内，不依赖再次网络获取。

#### Scenario: 压缩包修复后的新基线
- **WHEN** ARCHIVE 来源代码修复后被确认为新基线
- **THEN** 扫描和报告 SHALL 从该固定提交读取，不能再次分析原上传包。

#### Scenario: 历史结果读取
- **WHEN** 用户在多轮修复和基线切换后读取旧报告或源码
- **THEN** SHALL 返回原提交对应内容及原版本身份，不使用当前工作目录替代。

#### Scenario: Git 属性或外部对象影响物化
- **WHEN** 仓库含 export-ignore、export-subst、filter、gitlink 或外部 LFS 内容
- **THEN** SHALL 按固定 tree/blob 保护源码完整性，gitlink SHALL 在完整获取并校验后展开为普通树；对仍不支持的外部内容明确诊断，不能静默修改或遗漏源码形成“完整”基线。

#### Scenario: 展开源码供下游消费
- **WHEN** 扫描、报告、快照、修复、平台构建或部署读取含展开依赖的版本
- **THEN** SHALL 读取该托管提交的完整固定内容，不跟随依赖远端、不重新执行 submodule update，不改变各流程原有资格和版本选择规则。

### Requirement: 源码管理摘要与修复代码差异必须职责分离
源码管理 SHALL 提供提交历史、初始/基线/最新摘要、来源与待确认状态，不承担 diff 展示。后端 SHALL 单独提供授权范围内固定 commit 的文件内容和差异查询，供 AI 修复代码框使用。

#### Scenario: 查询源码管理节点
- **WHEN** 客户端查询工作区与提交列表
- **THEN** SHALL 返回稳定分页、来源、操作者、时间及版本状态，不在节点响应中附带源码正文或完整 diff。

#### Scenario: AI 修复代码框选择版本
- **WHEN** 用户选择同项目已登记的 baseCommit 与 targetCommit
- **THEN** SHALL 返回固定版本差异，表达新增/修改/删除/确定性重命名、二进制和截断，不随当前基线改变比较范围。

#### Scenario: 越权与非法源码定位
- **WHEN** 请求访问其他项目提交、未登记 SHA、Git 表达式、越界路径或不安全文件
- **THEN** SHALL 安全拒绝，不暴露对象、服务器路径或凭据；无差异与不可读 SHALL 分别表达。

### Requirement: 旧项目初始化必须显式且保留历史
未受管理的现存项目 SHALL 明确表达 UNINITIALIZED，并要求用户从当前固定源码显式初始化；MUST NOT 清空旧源码、分析、报告或确认数据。

#### Scenario: 初始化旧压缩包或 Git 项目
- **WHEN** 授权用户确认从当前固定 revision 初始化
- **THEN** SHALL 验证内容、创建新的受管理基线身份，保留原版本及历史结果，不自动启动分析或访问远端。

#### Scenario: 初始化失败与重试
- **WHEN** 原固定来源不可读或操作在发布前失败
- **THEN** SHALL 保留原历史事实并返回可恢复原因，重复请求不能创建多个工作区或初始基线。

### Requirement: 基线管理必须通过独立本地质量验收
所有受影响自有代码 SHALL 有正常、边界和异常路径单元测试；整体及受影响模块行和分支覆盖率 SHALL 各至少 90%，含未加载源码，禁止缩小统计范围。

#### Scenario: Docker 测试和覆盖率
- **WHEN** 实现交付前执行本地验收
- **THEN** SHALL 在受限资源 Docker 中实际运行测试、验证 JaCoCo exec/XML/HTML 和缺失/为空门禁，导出真实证据。

#### Scenario: 全量 Compose
- **WHEN** 完成实现验收
- **THEN** SHALL 从仓库根完整构建默认服务并一次 up -d --wait，使用独立网络、卷、账号及本地 Git 夹具，不连接现有部署、真实 SSH 或模型。
