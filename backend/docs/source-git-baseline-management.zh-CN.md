# 源码 Git 基线与修复发布

源码工作区分别记录初始提交 `initialCommit`、当前分析基线 `baselineCommit` 和最新提交 `headCommit`。首次 Git 导入保留实际 checkout 的完整 SHA；首次压缩包导入在后端建立受管理 Git 提交。后续导入、AI 修复和人工保存产生候选提交，只有用户确认最新提交后才移动分析基线。

## 对接入口

工作区根路径为 `/api/projects/{projectId}/source-workspace`：

| 方法与后缀 | 用途 |
|---|---|
| GET 根路径 | 状态、提交身份、待确认数量、动作资格及当前基线的 `analysisChain` 摘要 |
| GET `/commits` | 固定游标的提交历史，默认 20、最多 100 条 |
| POST `/initialize` | 从旧项目当前固定 revision 显式初始化，不访问远程 Git |
| POST `/repair-sessions` | 创建当前用户的人工编辑会话 |
| POST `/repair-sessions/{sessionId}/commits` | 原子保存最多 100 个文件操作并提交 |
| POST `/repair-sessions/{sessionId}/abort` | 放弃尚未发布的会话 |
| POST `/baseline-confirmations` | 核对 head/base/version 后确认最新基线 |
| GET `/analysis-chains/{chainId}` | 查看确认所产生的自动分析链 |
| POST `/analysis-chains/{chainId}/resume` | 原确认者恢复同一固定输入的失败或阻塞链 |
| GET `/commits/{commit}/files` | 固定提交的文件树 |
| GET `/commits/{commit}/files/{fileKey}/context` | 固定源码分段读取，最多 500 行 |
| GET `/diff`、`/diff/{diffFileKey}` | 明确提交对的文件摘要和差异块，供 AI 修复代码框使用 |

源码管理节点不承担 diff 展示。上述 diff 接口必须提供完整 `baseCommit` 和 `targetCommit`，不接受 HEAD、分支名或 Git 表达式。历史读取与当前工作区状态无关，不因确认新基线而漂移。

新增写操作要求有效会话、CSRF 和 `Idempotency-Key`；actor 始终来自登录身份。同键同请求返回原结果，同键异体返回 409。人工会话只允许原创建者保存或放弃；管理员不能接管他人正在编辑的候选目录。客户端不得提供服务器路径、来源类型或伪造 actor。

## 基线和门禁

| 状态 | 扫描及新报告 | 可确认基线 |
|---|---|---|
| UNINITIALIZED | 禁止，先导入或初始化 | 否 |
| READY | 按各分析自身前置条件判断 | 否，已是当前基线 |
| EDITING | 禁止 | 否 |
| BASELINE_PENDING | 禁止，历史结果仍可读取 | 是 |
| RECOVERY_REQUIRED | 禁止，等待发布恢复 | 否 |

知识库、内存序、浮点分析保持源码分析能力，不额外要求 x86 构建；依赖分析仍遵守有效 x86 构建条件。Worker 领取、重试和发布结果均复检固定源码身份。运行中的旧输入可以保存历史结果，但不能作为新 head 的当前结果或推动已过期的自动链。

部署、构建验证及自动化测试可使用历史已确认的固定 revision；它们不要求前置 x86 构建成功，也不能使用尚未确认的候选 revision。显式选择候选会得到 `SOURCE_VALIDATION_BASELINE_REQUIRED`。自动化测试仍依赖对应成功的构建验证。

确认时必须显式传入 `afterConfirm`：`NONE`、`KB_STANDARD` 或 `KB_AI_ENHANCED`。NONE 不创建任务；其他选项在同一事务中登记固定 KB 参数及分析链，扫描成功后生成包含本次 KB 结果的报告。零发现可以合法生成空报告，失败不借用旧扫描、不静默降级普通报告，也不回滚用户已确认的基线。AI 模式使用确认者个人的 `REPORT_AI_REVIEW`，恢复不改用管理员或后来操作者的配置。

## AI 迁移接入

AI 迁移继续使用当前有效报告中全部可投影扫描项，沿用现有 solver 过滤和去重；不新增确认清单或 KB 结果硬前置。任务冻结个人 `AI_MIGRATION`、报告 Context、复核与迁移投影版本及原始源码身份。

运行 Git 与项目 Git 分离。运行仓库保留完整 source、baseline、input 和 marker；通过 `SourceAiPublicationService` 的 begin/checkpoint/publish/abort 内部端口，把校验后的 source 树发布为 expected head 的单父项目提交。执行失败、取消、未校验的 agent-finish 或无变化不会产生候选提交。已校验结果可恢复发布，避免重新调用模型。

已发布结果的 hard 回滚生成新的 `AI_REVERT` 提交，不重写项目历史或自动移动基线；soft/working-tree 仅改变运行视图。回滚要求原运行终态、幂等键及 expected head/version，制品按版本保存。第五类报告来源携带输入/结果源码和发布身份；确认修复基线后仅作 `RESULT_PROVENANCE`，不能把旧源码的 MIGRATED 状态扣减新扫描风险。未协调的迁移投影阻止生成可信新报告。

## SSE 与前端刷新

沿用项目 SSE 与游标重放，新增 `source.commit.updated`、`source.baseline.updated`、`source.workspace.updated`。事件包含公开源码身份、`workspaceVersion`、`baselineGeneration` 及中英文说明；人工操作的 taskId 可以为空。只在事实事务提交后广播，广播失败仍可重放。候选提交事件不表示 active revision 已切换，前端应重新查询工作区及 readiness；处理乱序事件时使用版本，不按到达顺序覆盖更新的状态。

## 大报告与 Agent 文件读取

继承查询与 AI 迁移输入查询不提取报告 manifest 的展示证据。原始证据展示和导出保持独立；性能验证必须同时报告真实仓储 SQL 与 HTTP 耗时。

结果评估的 AI 复核使用只读固定源码和 V2 执行器输入。可在根目录 `.env` 中设置以下参数。更新后重新创建 API 和 Worker，确保两端配置一致。通过 `GET /api/projects/{projectId}/reports/evaluation/readiness` 的 `inputBudget.limits` 核对生效值。独立增强扫描和 AI 迁移不使用这些分批参数。

| 环境变量 | 默认值 | 作用 |
|---|---|---|
| `RVPORT_REPORT_AI_REVIEW_BATCHING_ENABLED` | `true` | 设为 `false` 时忽略条数和输入字节拆分阈值，每次任务尝试将全部可复核的 KB 发现送入同一个执行器。 |
| `RVPORT_REPORT_AI_REVIEW_MAX_BATCH_ITEMS` | `32` | 每批最多 1 至 10000 条。 |
| `RVPORT_REPORT_AI_REVIEW_MAX_BATCH_INPUT_BYTES` | `1048576` | 按 V2 投影后的实际 UTF-8 字节数拆批。设为 `0` 可关闭此软阈值。 |
| `RVPORT_REPORT_AI_REVIEW_MAX_BATCH_OUTPUT_BYTES` | `268435456` | 单次执行器输出文件的字节上限，默认 256 MiB。关闭分批时对整个结果生效。必须大于 0 且小于工作区预算。 |

开启分批时，条数或字节数任一超限就另起一批。单条证据超过软阈值时单独成批。举例来说，将每批条数设为 `64`、字节阈值设为 `0`，在输出预算允许时，218 条会分成 64、64、64、26 四批。同一任务重试时可复用输入和配置匹配且已通过校验的批次，全部成功后统一发布。

两种模式均保留总条数和投影暂存限制，默认分别为 10000 条和 1 GiB。V2 增强结果需要保留原始发现，单批输入不能超过输出上限。输出文件超过上限时，任务以 `REPORT_AI_OUTPUT_LIMIT_EXCEEDED` 失败，诊断记录实际字节数和上限。关闭分批时不截断数据，也不自动切回分批。

## 本地验收与执行器

编译、测试及全部验收仅在专用 Docker 容器、网络和数据卷中进行。动态执行器只挂载当前运行的 input/baseline（只读）、source/output（可写）和固定提示文件；不挂载项目 Git、其他运行、Docker socket 或后端凭据。取消和恢复清理同时验证容器归属标签与名称。

在 Windows Docker Desktop 上，`RVPORT_AI_WORKSPACE_HOST_DIR` 是 Compose 的宿主挂载路径；Worker 的 `RVPORT_AI_WORKSPACE_HOST_ROOT` 必须是 Docker daemon 可解析的同一目录。验收应通过双视图文件校验确认映射，不能仅检查配置字符串相同。生产 Linux 部署使用该主机的实际绝对路径。

完整字段、错误码及验收矩阵见本 change 的 [接口契约](../openspec/changes/add-source-git-baseline-management/api-contract.md)、[验证计划](../openspec/changes/add-source-git-baseline-management/verification-plan.md) 和 [实际验证记录](../openspec/changes/add-source-git-baseline-management/implementation-notes.md)。当前验证进度以实际记录为准，不将设计矩阵视为已通过验收。
