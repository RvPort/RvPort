# git-submodule-flattening 规范

## Purpose

规定 Git 子模块锁定版本的递归获取、普通目录展开、来源身份、托管基线、后续同步保护和失败恢复要求。

## Requirements

### Requirement: 递归导入必须固定父提交锁定的来源图
后端 SHALL 固定主仓库实际提交，并递归读取该提交的 gitlink 和 `.gitmodules` 获取每个锁定子提交；MUST NOT 用依赖分支、远端 HEAD 或 `--remote` 替换锁定版本。同一 import 自动重试 SHALL 使用持久获取检查点中的主提交与策略。

#### Scenario: 分支继续推进
- **WHEN** 主仓库或依赖分支在主提交锁定后继续推进，且导入发生自动重试
- **THEN** SHALL 继续已锁定主提交及其递归 gitlink，不分析新分支内容；只有新的导入请求才重新解析请求引用。

#### Scenario: 嵌套及重复挂载
- **WHEN** 两个合法目录引用同一仓库提交，且其中存在嵌套依赖
- **THEN** SHALL 完整展开每个挂载路径，允许对象缓存复用但分别登记来源；祖先链循环、重复或非法重叠路径 SHALL 拒绝。

#### Scenario: 配置或对象不完整
- **WHEN** gitlink 缺少唯一匹配配置、配置存在孤立声明、固定对象不可读取或取得对象身份不符
- **THEN** SHALL 返回具体阶段、相对路径及原因，不以空目录、最新依赖或不完整树发布基线。

### Requirement: 子模块获取必须约束协议凭据和资源
后端 SHALL 按直接父仓库解析相对 URL，限制允许协议、凭据作用域、重定向、递归数量、输出及磁盘时间预算，MUST NOT 执行仓库自定义更新命令。默认上限 SHALL 为深度 8、128 个挂载、总获取 300 秒、缓存 2 GiB，并沿用单文件 64 MiB、源码 1 GiB、100000 文件上限；任务期限更短时优先任务期限。上限 SHALL 由后端受控配置管理。

#### Scenario: 跨来源依赖需要认证
- **WHEN** 子模块来源的 scheme/host/有效 port 不同于主凭据授权作用域
- **THEN** SHALL 不转发主凭据，包括跨来源重定向；匿名访问失败且可证实认证拒绝时返回认证原因，不新增跨来源凭据接口。

#### Scenario: 不可信路径与协议
- **WHEN** 配置声明逃逸路径、本地绝对路径、file/ext 协议、内嵌秘密 URL 或自定义命令
- **THEN** SHALL 在网络/文件操作前拒绝，不执行配置中的命令、不泄漏凭据。

#### Scenario: 多模块耗尽总预算
- **WHEN** 获取或展开累计超过配置预算
- **THEN** SHALL 终止相关进程并返回限制名、阈值与观测值，不对每个依赖重置总预算；同依赖多路径 SHALL 按实际展开内容计费。

### Requirement: 展开树必须由顶层Git完整管理
后端 SHALL 按固定 tree/blob 将全部 gitlink 替换为普通目录文件，移除子模块引用及 Git 元数据，保留文件字节、可执行位和许可证。MUST NOT 执行 hooks/filter 或应用 export-ignore/export-subst 改写输入。

#### Scenario: 首次展开提交
- **WHEN** 含子模块源码完整获取并转换成功
- **THEN** SHALL 创建以主提交 O 为单父的托管提交 B，initial=baseline=head=B；O 保留为来源事实，不登记为完整平台源码版本。

#### Scenario: 清理元数据
- **WHEN** 每层 `.gitmodules` 包含已展开声明或其他非子模块内容
- **THEN** SHALL 删除子模块配置，无剩余内容时删除文件，否则保留其余配置/注释；输出树不得残留 gitlink 或 `.git` 文件/目录。

#### Scenario: 子模块包含不支持对象
- **WHEN** 主树或依赖树含当前不支持的符号链接、LFS 指针或特殊对象
- **THEN** SHALL 明确路径和类型并拒绝完整发布，不静默跳过，不借此变更扩展对象支持范围。

### Requirement: 来源清单必须不可变且区分托管版本
后端 SHALL 原子发布不可变来源清单及 revision 引用，记录主仓库 URL/请求引用/实际提交、递归挂载父子路径和 URL/锁定提交、策略版本、来源指纹、展开树及导入托管提交。现有 `gitCommit` SHALL 表示实际 revision 提交，新增可空 `gitOrigin` SHALL 表达来源事实。

#### Scenario: 查询导入与修复版本
- **WHEN** 用户读取导入 B 或基于 B 修复的 C
- **THEN** SHALL 分别返回实际 gitCommit=B/C，且来源清单仍指向原 O、子提交及 importedManagedCommit=B；不得将子模块原 SHA 当作已修复依赖的版本。

#### Scenario: 历史和权限
- **WHEN** 历史源码无清单或用户无项目访问权限
- **THEN** 历史授权查询 SHALL 兼容返回 gitOrigin=null，不猜测回填；越权查询 SHALL 拒绝，不泄漏来源或对象。

#### Scenario: 来源列表查询
- **WHEN** 一页源码记录携带来源清单
- **THEN** SHALL 批量读取有界元数据，不增加 N+1 查询或远端调用，不携带源码、凭据和宿主路径。

### Requirement: 重复导入及后续同步必须保护本地修复
后端 SHALL 分别比较上游来源谱系和平台提交谱系。进入展开模式后 MUST NOT 用平台展开 SHA 与远端 SHA 的普通快进判断代替来源判断，MUST NOT 自动覆盖或合并本地修复。

#### Scenario: 相同来源重复导入
- **WHEN** 新请求取得相同来源图/策略且平台 head 仍为该来源导入提交
- **THEN** SHALL 复用原 revision/提交，不增加基线代或源码提交事件；相同来源但 head 已修复 SHALL 返回 SOURCE_IMPORT_DIVERGED。

#### Scenario: 无修复时上游推进
- **WHEN** O2 为同仓库 O1 后代且平台 head 恰为最近导入提交 B1
- **THEN** SHALL 生成以 B1 为父的 B2，登记 O2 及完整依赖图，只推进 head，保留手动基线确认。

#### Scenario: 来源变化但内容相同或已删除全部子模块
- **WHEN** 合法上游推进的展开树相同，或者新主提交不再包含子模块
- **THEN** SHALL 仍登记新来源及托管 B2，允许无树差异提交；后者登记空子模块清单且继续托管链，不退回原始 SHA 规则。

#### Scenario: 分叉与本地修复保护
- **WHEN** 上游回退、分叉、换仓库，或平台 head 已有 AI/人工/验证修复/回滚提交
- **THEN** SHALL 明确拒绝同步，保留 head、baseline、修复及历史对象；树内容碰巧相同不解除保护。

#### Scenario: 历史普通Git首次遇到子模块
- **WHEN** 项目没有来源清单而新来源包含子模块
- **THEN** SHALL 仅在现有 URL/提交事实能证明上游谱系且无本地修复时转入展开模式，否则拒绝，不假定历史来源。

### Requirement: 失败取消和恢复不得发布不完整源码
获取、展开、提交准备和发布 SHALL 沿用项目权限、幂等、CAS、attempt 围栏及可恢复发布协议。自动重试 SHALL 有界且冻结输入，确定性失败 MUST NOT 反复执行获取。

#### Scenario: 发布前失败或取消
- **WHEN** 任一依赖失败、任务取消、租约失效或预算耗尽
- **THEN** SHALL 终止所属进程树、清理该操作私有未发布资源，不创建 revision、不推进基线/head、不发送源码发布成功事件。

#### Scenario: 发布后收尾失败
- **WHEN** revision、清单及发布事实已入库而 ref 或广播未完成
- **THEN** SHALL 从持久操作恢复同一提交/回执与 SSE，不重新解析分支或生成第二次提交。

#### Scenario: 并发或晚到attempt
- **WHEN** 导入与修复/确认竞争或失效 attempt 尝试发布
- **THEN** SHALL 按租约和 CAS 只允许合法发布，失败方不覆盖新事实，不清理其他操作或已发布资源。

### Requirement: 失败诊断必须有界脱敏且可操作
后端 SHALL 按获取、发现、展开和发布阶段输出具体路径、锁定提交、错误分类、可重试标记及中英文说明，落盘前脱敏，每个 stdout/stderr 摘要最多 64 KiB 并标记截断。

#### Scenario: 确定性故障与暂时网络故障
- **WHEN** 发生可判定的配置/路径/对象/认证/资源/分叉故障或暂时网络故障
- **THEN** 前者 SHALL 明确终态，后者 SHALL 在任务有限重试及期限内重试同一输入；无法可靠分类的错误 SHALL 保守停止并保留脱敏摘要，不伪造根因。

#### Scenario: 输出含秘密及大量内容
- **WHEN** Git 输出含 token、授权头、环境、askpass 内容或宿主路径并持续写入
- **THEN** SHALL 在文件、日志、数据库和 API 前脱敏、有界采集并避免阻塞子进程，不保存原始秘密。

### Requirement: 子模块展开必须通过独立本地完整质量验收
本变更 SHALL 为所有受影响自有代码提供正常、边界、异常单元测试，在 Docker 运行默认完整测试，整体及受影响模块行/分支覆盖率均至少 90%，包含未加载代码，不缩小范围或降低门槛。

#### Scenario: 可重复夹具和真实样本
- **WHEN** 执行交付验证
- **THEN** SHALL 验证嵌套锁定、重复、同步保护、取消、发布恢复、预算和凭据隔离，并以固定 vectorscan/SIMDe 提交补充真实样本；不可获取或不支持时如实记录阻塞。

#### Scenario: 覆盖率及完整Compose
- **WHEN** 记录验收完成
- **THEN** SHALL 验证 JaCoCo 实际 exec/XML/HTML 和缺失报告门禁，从仓库根完整构建默认服务并一次 up -d --wait，使用独立网络、卷、账号和本地受控执行器验证下游完整固定源码。
- **AND** SHALL 保持 dev、仅改后端，不改前端/工具/远程/当前用户环境，并在导出证据后清理本次临时资源；未达标不得标记完成。
