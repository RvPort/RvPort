# 后端对接契约

本文件是 `flatten-git-submodules-for-source-baseline` 的后端对接合同。实现和验收状态见 tasks.md 与 verification.md；仅调整后端，接口现有鉴权、响应外层、分页和任务查询约定保持不变。

## 导入与来源身份

- 继续使用 `POST /api/projects/{projectId}/sources/git-sync`，不要求前端增加展开开关。主仓库存在子模块时自动执行完整获取和展开；不存在子模块时保留普通 Git 行为。
- 请求选择的分支仅在本 import 首次解析时决定主提交。后续自动重试固定已解析提交；重新发起新的导入请求才允许重新解析分支。
- 子模块版本只取父提交 gitlink，不取依赖最新版本或 `.gitmodules` 中的 branch。根和每层子模块的相对路径、来源 URL、固定提交分别保留。
- 首次展开成功后，源码响应 `gitCommit` 及 workspace initial/baseline/head 均表示新的托管提交 B；原主提交 O 通过新增 `gitOrigin.upstreamCommit` 表达。不得把 O 写入 B 的内容身份，也不将 O 登记为完整可分析版本。
- `GET /api/projects/{projectId}/sources` 及复用源码响应的入口新增可空 `gitOrigin`。无来源清单的历史记录返回 null；不改写旧记录。列表查询按页批量读取来源，禁止对每个条目执行递归获取或 N+1 数据库查询。

| gitOrigin 字段 | 语义 |
|---|---|
| manifestId | 已发布不可变来源记录标识，权限跟随项目 |
| strategyVersion | `flatten-v1`，指纹及展开策略版本 |
| repositoryUrl | 主仓库规范化、无秘密的来源 URL |
| requestedRef | 首次导入请求的分支/提交；仅作来源审计，不作为后续执行指针 |
| upstreamCommit | 固定主提交 O |
| importedManagedCommit | 该来源完成导入时生成的托管提交 B；修复版本的实际 gitCommit 可以为 C |
| expandedTree | 导入提交 B 的展开树身份；不能当作修复 C 的树身份 |
| sourceFingerprint | 来源图与策略的稳定指纹，不包含凭据 |
| submodules | 最多 128 个挂载记录，按完整相对路径稳定排序 |

每个 submodules 元素包含 `relativePath`、`parentPath`（主仓库用空字符串）、`repositoryUrl` 和 `commit`。记录所有嵌套挂载，不以同一 URL/commit 合并不同路径。路径及来源配置须有有界长度/总大小校验，不能借 128 条上限产生无限响应。完整清单只含来源元数据，不包含源码、凭据、缓存路径或内部 Git 配置。修复、回滚产生的新 revision 继承原来源引用；来源清单不追踪当前子目录的“独立 Git HEAD”。

## 同步与确认

| 情况 | 可观察结果 |
|---|---|
| 首次完整导入 | 一个托管 revision，initial=baseline=head=B |
| 同 import 重试 | 原回执/同一提交，事件和审计不重复 |
| 新请求取得相同来源图，head 仍为对应导入提交 | 复用提交及 revision，不递增基线代，不产生新提交事件 |
| 上游快进且无本地修复 | 新托管 B2 以 B1 为父，只推进 head，沿用待确认基线状态 |
| 来源变化但展开内容相同 | 新来源版本及托管提交，保留来源变化审计；仍需确认 |
| 上游分叉/回退/换仓库或已有本地修复 | `SOURCE_IMPORT_DIVERGED`，不覆盖、不自动合并 |
| 已展开来源后来不再包含子模块 | 延续托管提交链，保存空子模块清单，不退回上游 SHA 身份 |

保留现有手动基线确认、扫描与报告门禁、AI 内部验证及平台构建测试的各自规则。提交/基线事件沿用现有项目级 SSE；只在事实事务提交后发出相应事件，不把“主仓库 clone 成功”当作源码发布成功。

## 任务失败诊断

通过既有任务错误/诊断响应承载下列信息，沿用项目标准中英文错误字段，不新增无鉴权调试路由。新增结构化 detail：`phase`、`relativePath`、`lockedCommit`、`reason`、`retryable`、`outputTruncated`；资源超限增加 `limitName`、`limit`、`observed`。根仓库阶段 relativePath 为空，尚未锁定的 commit 为空，不伪造值。状态 HTTP 语义不变：异步执行失败由任务终态表达，提交时能判定的无效参数仍走既有 4xx。

阶段枚举：`MAIN_FETCH`、`SUBMODULE_DISCOVERY`、`SUBMODULE_FETCH`、`FLATTEN`、`PUBLISH`。

| 错误分类 | 建议稳定错误码 | 自动重试 |
|---|---|---|
| gitlink 与配置缺失、重复或不一致 | SOURCE_SUBMODULE_CONFIG_INVALID | 否 |
| 路径逃逸/协议或凭据 URL 不允许 | SOURCE_SUBMODULE_INPUT_REJECTED | 否 |
| 可证实固定提交不可获取或身份不符 | SOURCE_SUBMODULE_COMMIT_UNAVAILABLE | 否 |
| 已确认的认证拒绝 | SOURCE_SUBMODULE_AUTH_REQUIRED | 否 |
| 递归环或资源预算耗尽 | SOURCE_SUBMODULE_LIMIT_EXCEEDED | 否 |
| 暂时网络中断 | SOURCE_SUBMODULE_FETCH_FAILED，reason=NETWORK_TRANSIENT | 现有有限次数及总期限内 |
| 无法可靠分类的 Git 失败 | SOURCE_SUBMODULE_FETCH_FAILED，reason=UNKNOWN | 否；保留有界脱敏摘要 |
| 子树含当前不支持对象 | 复用 SOURCE_OBJECT_UNSUPPORTED | 否 |
| 来源谱系或本地修复冲突 | 复用 SOURCE_IMPORT_DIVERGED | 否 |

示例中英文说明：“无法获取子模块 simde 固定提交，请检查仓库访问权限。” / “Cannot fetch the pinned commit for submodule simde; check repository access.” 具体失败原因必须来自证据；单凭不明确的 stderr 不得断言提交不存在。脱敏在任何日志、数据库或文件落盘前完成，每条输出流摘要最多 64 KiB。认证字段、授权头、带秘密 URL、宿主路径和 askpass 内容不能返回。

取消和 attempt 失效沿用任务现有语义，终止其进程树；不以取消转成功或创建半成品基线。数据库发布后的收尾失败按发布操作恢复，不重复网络导入或制造第二个提交。

## 联调夹具与证据

提供无凭据 fixture：普通仓库；一级/两级子模块；同依赖两个路径；父锁定旧提交而子分支已前进；相对 URL；项目修复后上游推进；缺对象、跨来源认证、非法路径、资源限制、取消和重启恢复。响应示例区分 O、B、修复 C；所有源码展示、diff、快照和部署核对同一固定内容。

可复用夹具位于 `src/test/java/cn/rvport/backend/source/submodule/`：`SubmoduleComposeAcceptanceTests` 通过真实接口断言源码响应、任务终态和报告固定文件；`GitSubmoduleResolverTests` 验证递归与错误分类；`GitOriginTests` 验证来源字段及指纹；数据库发布与恢复见 `SubmoduleSourceMigrationTests`。路径均相对 backend 根目录。

例如固定公开样本中的来源记录为：主 O=`f87063ca94adccce8c1408e6426fb4407b3208c4`，托管 B=`1024406c0ad00647da1dcc8dd0252877f13ccaba`；`simde` 固定到 `416091ebdb9e901b29d026633e73167d6353a0b0`，嵌套 `simde/test/munit` 固定到 `da8f73412998e4f1adf1100dc187533a51af77fd`。修复后的源码响应 gitCommit 改为 C，这些来源字段仍保持原值。

以下为确定性资源失败的结构化摘要示例，存入工具运行 summary 和任务日志；任务外层 errorCode 为 `SOURCE_SUBMODULE_LIMIT_EXCEEDED`，沿用既有查询入口：

```json
{
  "phase": "SUBMODULE_FETCH",
  "relativePath": "",
  "lockedCommit": null,
  "reason": "CACHE_BYTES",
  "retryable": false,
  "outputTruncated": false,
  "limitName": "CACHE_BYTES",
  "limit": 2147483648,
  "observed": 2147483649,
  "message": "Git 子模块导入失败（SUBMODULE_FETCH）：主仓库",
  "messageEn": "Git submodule import failed (SUBMODULE_FETCH): root repository"
}
```

独立验收额外固定 vectorscan `f87063ca94adccce8c1408e6426fb4407b3208c4` 及 SIMDe `416091ebdb9e901b29d026633e73167d6353a0b0`。公开样本不可获取或触及未支持对象时明确记录阻塞，不能用旧镜像、假成功或空目录代替验收。
