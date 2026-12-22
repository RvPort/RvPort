# 知识库扫描进度和超时对接

## 页面怎么更新

以当前项目的 `taskId` 和 `taskType=KB_SCAN` 定位扫描任务。其他类型也可能使用 `stageId=kb-scan`。使用现有登录会话，项目权限同时约束详情、事件、日志和制品。一个用户的项目游标不能用于另一个项目或账号。

| 入口 | 用途 |
|---|---|
| `GET /api/projects/{projectId}/task-events` | 订阅 `task.progress`。SSE 的数字 `id` 用于去重和补发，显式 `afterEventId` 优先于 `Last-Event-ID`，无游标时从最新位置开始。一次历史补发最多 500 条。|
| `GET /api/tasks/{taskId}` | 首次打开、断线或补发有缺口时刷新 `status`、`progress`、`message` 和可选 `diagnostics`。该详情沿用单个 message 字段。收到终态后丢弃旧进度。|
| `GET /api/tasks/{taskId}/logs?page=1&pageSize=50` | 分页查看 `logType`、`excerpt` 和时间等。默认每页 20 条，最大 200 条。需要更早的记录时继续翻页。|
| `GET /api/tasks/{taskId}/log-events` | 单任务日志事件流，使用该流自己的数字 `Last-Event-ID`，一次补发最多 1000 条。处理 stdout、stderr 和 terminal。也可通过 `GET /api/tasks/{taskId}/log-increments?afterEventId=0` 增量读取。|

先获取项目快照及其 `latestTaskEventId`，从该游标接续项目流。按事件数字 ID 处理，即使百分比相同也更新阶段说明。断线后传最近已处理的游标，补发可能和实时事件交叠。事件中的 `eventId` 是业务字符串，请勿传给数字游标。项目 `task.log` 只提示日志变化，页面无需解析 Scanner 的 stderr。最新 20 条动态可继续保留，完整时间线由任务日志分页提供。

## 进度含义

| 百分比 | 当前工作 |
|---|---|
| 5、10、15 | 准备任务、整理输入、启动 Scanner |
| 15、16、17、25 | 检查工作区、加载知识库、解析源码、归一化证据 |
| 35、40、45 | 实体索引、关系构建、证明路径 |
| 50、52、53、54、55、56、58 | 构建选择、测试资产、测试内容、测试选择、架构家族、函数多版本、候选用途 |
| 60、62、64、65、72 | 检测、分类、风险评估、投影、写出 |
| 75、85、92、95 | 导入、保存制品、发布、确认事务已提交 |
| 100 | 任务成功 |

百分比表示工作阶段，不能用于估算剩余时间。只有同一单位的有效正分母才允许插值，最多到下一里程碑前一格。缺少总数时保留起始百分比。解析单元和关系写入次数可能包含重复操作。跳过的步骤没有事件。重试沿用任务进度下限，日志中的 attempt 标明本次尝试。失败、取消或失租不补发 100%。

以下是时限为 1,800 秒的历史任务相邻事件的字段节选。首条开始后，计数和 RSS 可能变化，百分比仍为 40。

```text
id: 601
event: task.progress
data: {"stageId":"kb-scan","taskType":"KB_SCAN","status":"RUNNING","progress":40,"message":"开始 · 构建证据关系 · 0 秒 · 120/1800 秒","messageEn":"Started Relations · 0s · 120/1800s"}

id: 605
event: task.progress
data: {"stageId":"kb-scan","taskType":"KB_SCAN","status":"RUNNING","progress":40,"message":"进行中 · 构建证据关系 · 83000 次关系写入 · RSS 535 MiB · 30 秒 · 150/1800 秒","messageEn":"Running Relations · 83000 relations · RSS 535 MiB · 30s · 150/1800s"}

id: 703
event: task.progress
data: {"stageId":"kb-scan","taskType":"KB_SCAN","status":"RUNNING","progress":40,"message":"即将超时，剩余 60 秒 · 最近阶段 · 构建证据关系 · 1740/1800 秒","messageEn":"Deadline in 60s · Last stage · Relations · 1740/1800s"}

id: 705
event: task.failed
data: {"stageId":"kb-scan","taskType":"KB_SCAN","status":"FAILED","progress":40}
```

普通摘要约每 30 秒合并一次。无新回调时报告最近观测和间隔，旧 Scanner 则显示“等待扫描器反馈 / Waiting for scanner”。事件可能丢失。判断成功必须以任务终态和已发布结果为准。超时请检查 `errorCode` 和诊断中的 `reasonCode=KB_SCAN_TIMEOUT`、`timeoutSeconds`、`elapsedMs`、`exitCode`、`timedOut`、`resultAvailable` 及可选 `lastObservedStage`。无观测时不要推断具体卡住的步骤。

## 配置、清理与回退

知识库扫描默认时限为 10,800 秒（3 小时），只计 Scanner 子进程，不含前置准备和退出后的入库。可在 Compose 环境文件中设置 `RVPORT_KB_SCAN_TIMEOUT_SECONDS` 为正整数秒数，再重建 backend 和 backend-worker。移除覆盖值即可恢复默认值，零或负值也回退到默认值。

API 在创建任务时保存有效时限。已排队任务沿用原时限，例如旧任务仍为 1,800 秒。Worker 仅在任务缺少有效时限时读取自身配置，配置无效则使用 10,800 秒。要使用新时限，请重新发起扫描。

每次执行只在最后 60 秒或总预算最后 10% 中更短的窗口预警一次。预警不延长截止时刻。超时先发 TERM，最多等待 5 秒后强制结束，管道排空最多 10 秒。终止和清理可能使观察到的总耗时超过预算。同预算超时不会自动重试。应检查最后阶段和输入规模，再决定是否调整时限重新发起。

工具协议见[实时进度说明](../../tools/kb-scanner/docs/live-progress.md)。Worker 按执行身份创建独占目录，正常、异常和取消均尝试回收。启动时及此后每 5 分钟复查，单次最多检查 64 个目录并在目录间检查 2 秒预算。遇到链接、身份不符、占用、租约不明或清理异常时保留并记录 KB_SCRATCH_RETAINED 等安全提示。历史共享临时目录不在回收范围。回退可先换回旧 Scanner，保留等待说明和 Worker 超时，再按需要回退 Worker。独立 CLI 不传启用变量即可关闭进度。无需数据库迁移或重写 V2/V3 制品。
