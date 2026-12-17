## MODIFIED Requirements

### Requirement: 所有新源码必须进入受管理的提交存储
后端 SHALL 将 Git 导入及压缩包上传统一为受管理 Git 提交，分别保存来源、初始提交、当前基线和最新提交，首次成功导入才自动建立初始基线。含子模块导入 SHALL 完整展开后创建托管提交，区分上游来源与托管版本。

#### Scenario: 首次 Git 导入
- **WHEN** 指定分支或指定 commit 成功导入且不含子模块
- **THEN** SHALL 固定实际取得的提交，initial、baseline、head 指向该提交，不在后续执行时跟随远端最新值。

#### Scenario: 首次含子模块Git导入
- **WHEN** 固定主提交及所有递归子提交成功取得并转换为普通树
- **THEN** SHALL 创建新的托管提交 B，并使 initial=baseline=head=B；保留主来源 O 和每个依赖锁定版本，不将未展开 O 作为完整平台基线。

#### Scenario: 首次压缩包导入
- **WHEN** 压缩包安全解包并满足源码要求
- **THEN** SHALL 使用平台受控配置初始化仓库并提交，保存 ARCHIVE 来源且 initial=baseline=head。
- **AND** SHALL 拒绝上传包内 Git 元数据，不执行仓库 hooks/filter；失败不得发布半成品基线。

#### Scenario: 后续导入不推进基线
- **WHEN** 已有工作区接收新的压缩包或快进 Git 同步
- **THEN** SHALL 只登记新提交并推进 head，不更新 baseline；非快进同步 SHALL 明确拒绝，不丢弃本地修复。
- **AND** 已进入展开模式的 Git 同步 SHALL 按来源谱系和平台 head 共同判断，无本地修复时创建当前托管 head 的单父提交，不用原始 SHA 直接替换托管链。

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
