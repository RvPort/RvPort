# Git 子模块展开与来源契约

## 导入后的版本含义

Git 导入自动读取主提交锁定的 gitlink，并递归获取子模块的固定提交。`.gitmodules` 的 `branch`、`update`、`shallow` 不决定实际版本，也不会触发其中配置的命令。平台从 Git 对象直接生成普通目录，保留文件字节、可执行位和许可证；不执行 checkout filters、hooks 或 export 属性。

Git 同步存在子模块时，第一次导入生成单父托管提交 B，父提交为上游 O。initial、baseline、head 都指向 B。O 仅是来源审计对象，不登记为可扫描的源码版本。不含子模块的普通 Git 导入仍保留原 SHA。压缩包采用下述独立规则。

## 源码压缩包上传

调用 `POST /api/projects/{projectId}/sources/archive`，使用 multipart 字段 `file`。支持 ZIP、RAR、7z、tar.gz、tgz、tar.xz 和单文件 gzip。保留顶层目录结构。解包先校验路径、文件类型和大小，跳过任意层级的 `.git` 目录、文件及大小写变体。保留 `.gitignore`、`.gitattributes` 和普通工作文件，包括未提交和未跟踪的文件。禁止链接、路径越界和同路径覆盖。

1. 每份 `.gitmodules` 以所在目录为根。子模块已有工作文件时按实际内容导入，不补回用户删除的单个文件。先递归处理嵌套声明，再移除已展开的子模块段。其余配置和注释保留，空白文件删除。
2. 缺失、空目录或只有 Git 管理数据的子模块必须从直接父提交树得到锁定 SHA 和一致的声明。仅在需要时从原包读取受限的 HEAD、引用和对象，在隔离仓库校验。上传的 Git 配置、凭据、hooks、filter、暂存区和外部对象库都不参与执行。禁止以分支最新版本代替锁定提交。
3. 补取默认仅允许匿名 HTTPS、443 端口和可固定到公网 IPv4 的域名，禁止跳转。嵌套相对 URL 需要已知父地址，无法从上传配置推断根地址。管理员可以通过 `rvport.source.archive.trusted-mirror` 显式指定一个可信的 `http://IPv4:端口` 镜像，默认关闭。仅在受控隔离网络使用，该例外允许上传者请求该来源上的仓库路径。
4. 仍返回 `ARCHIVE`。平台以净化后的树建立无父提交的首次基线。相同内容复用原版本，后续变化产生候选提交，需手动确认。原包可能含敏感历史，按现有权限保管。浏览、扫描与构建使用固定源码，历史读取不补取依赖。

### 上传失败排查

| HTTP 与示例错误码 | 操作建议 |
|---|---|
| 400 `SOURCE_ARCHIVE_EMPTY`、`SOURCE_ARCHIVE_UNSAFE_PATH` | 检查压缩包是否只含管理文件，移除越界路径、链接和重复条目。 |
| 422 `SOURCE_ARCHIVE_SUBMODULE_LOCK_UNAVAILABLE` | 查看 `details.relativePath` 和 `details.reason`。例如 `MISSING_GITLINK` 表示父提交未锁定该路径，`MISSING_BASE_URL` 表示相对地址没有可信基址。 |
| 422 `SOURCE_SUBMODULE_INPUT_REJECTED` | 检查挂载点重叠、声明冲突和来源限制。 |
| 502 `SOURCE_SUBMODULE_FETCH_FAILED` | 核对固定提交是否可匿名获取。私有依赖请随包交付。 |
| 413 或 504 `SOURCE_SUBMODULE_LIMIT_EXCEEDED` | 分别检查容量或递归限制、累计时间。按 `phase`、`reason` 和 `retryable` 决定是否重试，已知版本见 `lockedCommit`。 |

建议先在可信工作副本中准备好所有子模块，检查本地增删改并备份，再把每层的实际文件一起打包。可以排除所有 `.git`，无需提供密钥。不要只打包父仓库的跟踪文件。缺少私有依赖且无法随包提供时，可在新项目使用带授权的 Git 同步。

展开目录由最外层项目仓库统一管理。AI 或人工同时修改主代码与依赖代码后，只发布一个项目提交 C。子目录不存在独立 `.git`，不需要用户再提交子模块。源码管理继续负责版本和基线，diff 沿用修复工作区。

## 接口兼容和来源身份

沿用 `POST /api/projects/{projectId}/sources/git-sync`。源码列表响应新增可空 `gitOrigin`，权限、分页及响应外层不变。列表在一次 SQL 中读取本页关联清单，没有逐条远端请求。旧 revision 返回 `gitOrigin: null`。

`gitOrigin` 包含 `manifestId`、`strategyVersion`、`repositoryUrl`、`requestedRef`、`upstreamCommit`、`importedManagedCommit`、`expandedTree`、`sourceFingerprint`、`submodules`。子项含完整 `relativePath`、直接父挂载 `parentPath`、规范化 `repositoryUrl`、固定 `commit`，按路径排序。

- `revision.gitCommit`：该版本实际读取的提交，修复后可以为 C。
- `gitOrigin.upstreamCommit`：来源主提交 O。
- `gitOrigin.importedManagedCommit`：导入时的 B，后续修复不改写。
- `gitOrigin.expandedTree`：B 的树，不是修复 C 的树。
- 指纹包含策略、规范化主来源及完整子模块图，不包含凭据、请求分支别名、导入请求 ID 或本地路径。
- URL 最长 8192 字符，挂载路径及请求 ref 最长 4096 字符，来源图字符串总 UTF-8 大小上限 1 MiB，挂载最多 128 个。

清单与获取检查点由数据库保存，拒绝更新。修复版本复用原清单引用。提交构造使用固定平台作者、固定时间和 import ID，使同一导入恢复得到相同提交；实际导入时间以平台审计和版本创建时间为准。

## 同步、重试和本地修复保护

首次解析后持久化主提交 O，自动重试继续读取 O；只有新的导入请求才重新解析分支。子提交不存在或无法证实可读时失败，不用最新分支替代。

同一 import 的重放使用发布回执。新的导入请求若来源指纹相同且当前 head 仍是该来源导入提交，则复用版本，不新增提交或基线代。允许上游快进时，以平台 B1 为父构造 B2；不会要求上游 O2 直接继承平台生成的 B1。来源变化但展开树相同，仍生成新的来源版本。后续删除全部子模块时保留托管链，来源清单为空。

已经出现 AI、人工、验证修复或回滚提交时，后续同步返回 `SOURCE_IMPORT_DIVERGED`，即使内容又与原树相同也不覆盖。换仓库、上游分叉和回退同样拒绝。后续导入只推进 head，保持手动确认基线及现有扫描/报告门禁。

来源、revision、工作区和回执在发布事务中登记；发布后的 Git ref 收尾失败走现有恢复流程。未登记的候选按操作所有权清理，不删除已发布快照、其他任务或历史数据。源码提交和工作区事件沿用项目级 SSE，前端收到后重新获取 overview。

## 安全与诊断

相对 URL 按直接父仓库解析。支持 HTTP(S) 和既有 SSH 地址形态，拒绝本地路径、file、ext、带秘密的 URL。凭据只复用于相同 scheme、host、有效 port（SSH 还比较 user）的来源；跨来源匿名获取，不跟随 HTTP 重定向。Git 全局配置、凭据 helper 和 hooks 被禁用。

配置项（Spring 属性）：

| 属性 | 默认值 |
|---|---:|
| `rvport.source.submodules.max-depth` | 8 |
| `rvport.source.submodules.max-modules` | 128 |
| `rvport.source.submodules.max-cache-bytes` | 2147483648 |
| `rvport.source.submodules.total-timeout-seconds` | 3600（Git 同步时主仓库与子模块共享 1 小时） |

一次导入共享时间和缓存预算，网络与对象命令关联真实 attempt，取消或超限时终止进程树。展开继续遵守既有 64 MiB 单文件、1 GiB 内容总量和 100000 文件上限。Git 软链接按[源码软链接规则](git-source-symlinks.zh-CN.md)校验，LFS 指针及不支持对象明确拒绝，不生成看似完整的基线。

每个 stdout/stderr 独立并发、有界采集，在落盘前去除凭据、授权头及内部工作目录。任务诊断提供阶段、挂载路径、锁定提交、原因、是否可重试、中英文说明、退出码和截断标记；资源超限附阈值与观测值。未知错误只保留保守分类，不把无法解析的远端正文认定为“提交不存在”。明确的暂时网络错误沿用有限重试，认证、配置、对象及预算错误不自动重试。

## 验证入口

从仓库根构建当前后端 `unit-test` 镜像，容器内执行 `mvn -B clean verify`；JaCoCo 整体和受影响包行、分支均需至少 90%。Java 默认单测包含真实本地 Git/HTTP 对象夹具，不需要真实凭据。

额外验收测试通过显式环境变量启用：

- `RVPORT_SUBMODULE_DB_TEST=true`：`SubmoduleSourceMigrationTests`，独立 PostgreSQL 中创建随机数据库并清理，覆盖升级、不可变来源及真实发布恢复。
- `RVPORT_SUBMODULE_PUBLIC_TEST=true`：`SubmodulePublicSourceTests`，固定 vectorscan/SIMDe 公开提交回归，不因网络不可用跳过断言。
- `RVPORT_SUBMODULE_COMPOSE_TEST=true` 且 `RVPORT_ACCEPTANCE_PROJECT=rvport-submodule-20261211`：`SubmoduleComposeAcceptanceTests`，仅面向专属 Compose 服务和夹具主机，通过真实 API、Worker 和数据库验证流程。

本轮实际资源、命令、覆盖率与结果记录在对应 change 的 `verification.md`，运行数据放在忽略的 `.migration-reports/`，不提交真实密钥或日志。

## 后续边界

`SubmoduleTree.flatten` 保留中文 TODO：未来为依赖创建或关联独立迁移项目，先迁移依赖，再将固定依赖结果接入父项目。本次只实现托管副本内的展开，不引入跨项目编排，也不改变 AI 内部构建验证与平台构建验证的各自规则。
