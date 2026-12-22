# KB 结果与源码定位联调契约

## 读取顺序

1. 列表、详情增加 `schemaVersion`、`sourceRevisionId`、`contextMode`（`embedded` 或 `onDemand`）。V2 及缺少新增字段的旧响应继续按原流程。V3 未指定 detail 返回有界 fact、conclusion、主位置、统计、链状态和分页能力，不返回整库。展示“未内嵌”不得将发现判为证据不足。
2. `GET /api/findings/{findingId}/occurrences?page=1&pageSize=20` 和 `GET /api/findings/{findingId}/evidence?section=STEPS&page=1&pageSize=20` 沿用 PageResponse 与原权限、总数、顺序、过滤和分页上限。步骤行含原 id、kind、status、source 及 `canLocate`，位置行含原 id、location 及 `canLocate`。EDGES 保留关联业务 ID。无位置知识步骤只看说明，不能再据 context.lines 是否存在判断能否查看。
3. `GET /api/findings/{findingId}/code-context` 无参数仍取主位置。支持 `?occurrenceId=...` 或 `?stepId=...`，互斥，均为当前发现内业务 ID，须 URL 编码。findingId 使用后端 UUID，不能传 scannerFindingId 或全局 ref。禁止传路径、任意源码版本或窗口大小。缓存按用户、项目、扫描版本、发现及选中类型和 ID 隔离，切换选择丢弃迟到响应。
4. 继续使用 ApiResponse，保留 findingId、scanRunId、filePath、contextBefore、contextAfter、startLine、endLine、highlightStartLine、highlightEndLine 和 lines。V3 增加 sourceRevisionId、fileSha256、span、columnUnit（utf8-byte）、truncated。上下各最多 20 行，命中优先，总计不超过 256 行、65,536 字符，超长不拆字符，无法显示命中时显式失败。高亮为 1 基半开区间，结束列 1 的末行不高亮；编辑器使用 UTF-16 时按原行转换。以下仅摘录示意字段。

```json
{
  "filePath": "include/simd.h",
  "span": {"start":{"line":12,"column":9},"end":{"line":12,"column":20}},
  "columnUnit": "utf8-byte",
  "lines": [{"lineNumber":12,"text":"#define VECTOR_LOAD(p) load(p)","highlighted":true}]
}
```

## 失败与回退

| HTTP | 业务码 | 中文 / English |
|---|---|---|
| 400 | FINDING_QUERY_INVALID | 选择参数无效 / Invalid location selector |
| 404 | FINDING_SOURCE_LOCATION_UNAVAILABLE | 无可用源码位置 / Source location unavailable |
| 404 | FINDING_SOURCE_FILE_NOT_FOUND | 固定源码不可用 / Pinned source unavailable |
| 409 | FINDING_SOURCE_DIGEST_MISMATCH | 源码与扫描版本不符 / Source differs from scan |
| 422 | FINDING_SOURCE_RANGE_UNREADABLE | 无法展示此范围 / Cannot display source range |

未登录、越权和跨项目按原权限策略拒绝，非成员与不存在的选择返回相同 404，不泄漏路径。错误沿用统一响应，含双语说明和 traceId。只回退到同一版本已有的可读证据，不能换到最新文件。下载展示实际版本，V2 可离线查看内嵌片段，V3 完整代码需要固定源码。

## 后端交付夹具

提供 V2 历史无新增字段、V3 有界详情和分页、跨文件同 ID 不同 incoming、无位置知识节点、多字节和跨行高亮、摘要漂移、跨账号与越权、原版下载的可重放请求与响应。确认前端支持按需定位后才启用 V3 写入。本次不修改前端。

## 可重放例子

在独立联调实例登录后调用。以下 ID 来自隔离样本，实例重建后用新上传项目返回的 ID 替换。按实际响应选中第一条有位置的步骤或出现项，用 URL 编码传原业务 ID。使用同一份样本时，文件 `src/f0.c` 第 3 行为 `#include <immintrin.h>`，下一行是第一个宏。下面摘录关键字段，完整响应保留标准 `data`、`timestamp`、`traceId` 包装。

```http
GET /api/kb-scans/c27ee654-648f-4ba2-a5ba-3a9fabad1ad5/findings?page=1&pageSize=5

GET /api/findings/fc3bcfaf-9ee5-4cec-8a9d-c85a619a7fa1

GET /api/findings/fc3bcfaf-9ee5-4cec-8a9d-c85a619a7fa1/occurrences?page=1&pageSize=20

GET /api/findings/fc3bcfaf-9ee5-4cec-8a9d-c85a619a7fa1/evidence?section=STEPS&page=1&pageSize=20

GET /api/findings/fc3bcfaf-9ee5-4cec-8a9d-c85a619a7fa1/code-context?stepId=step%3A7c0a3ee55051eaffa6c9840331b2da301f560ad6713f0c36c8b72aad8a4db99d

GET /api/findings/fc3bcfaf-9ee5-4cec-8a9d-c85a619a7fa1/code-context?occurrenceId=occurrence%3A1e2b9b547ea82baad2d0f4c788b2a65f54b76b43659ab02cd478332844a64d7e

GET /api/kb-scans/c27ee654-648f-4ba2-a5ba-3a9fabad1ad5/artifacts

GET /api/findings/484f502a-da0d-42e0-bf36-261337ef392a/code-context
```

```json
{
  "list":{"total":60,"items":[{"id":"fc3bcfaf-9ee5-4cec-8a9d-c85a619a7fa1","schemaVersion":"3.0","contextMode":"onDemand","filePath":"src/f0.c","occurrenceCount":1}]},
  "steps":[{"canLocate":false},{"canLocate":true,"source":{"file":"src/f0.c"}}],
  "window":{"sourceRevisionId":"5764ada4-dc42-45d6-a75c-903d26ee01c9","filePath":"src/f0.c","columnUnit":"utf8-byte","span":{"start":{"line":3,"column":1},"end":{"line":4,"column":1}}},
  "legacy":{"schemaVersion":"2.0","contextMode":"embedded"}
}
```

| 复测 | 预期 |
|---|---|
| 传 `?file=src/f0.c`、双选或重复 `stepId` | 400，`FINDING_QUERY_INVALID` |
| 传 `?stepId=doesnotexist` 或选无位置步骤 | 404，`FINDING_SOURCE_LOCATION_UNAVAILABLE` |
| 用无权限账号重放以上请求 | 在项目鉴权处拒绝，不返回源码、完整摘要或存在性差异 |
| 证据跨文件或相同业务 ID 对应不同 incoming | 先切换发现，再查其 STEPS 和 EDGES。不得跨发现缓存步骤或用 ID 补接边 |
| `中😀z` 第 4 至 8 字节列的半开区间 | 编辑器 UTF-16 列 2 至 4，只选中 emoji。末行列 1 不高亮 |
| 保留原文件路径但内容变化 | 409，停止展示旧窗口，仍允许查看历史结论 |
| 先生成 V2 再切 V3，随后配置退回 V2 | 历史仍按记录版本打开。下载用 `/api/kb-scans/{scanId}/artifacts/{artifactId}/download` 和对应的 SHA-256 校验 |

工具与后端同源样本分别位于 `tests/fixtures/schema-v3/` 和 `src/test/resources/kb-v3/`，可重放 V2/V3 原始下载合同。用例 `KbPinnedSourceTests`、`KbV3ImportTests` 和 `KbScanControllerTests` 覆盖字节位置、失效与成员校验。

### 大型 V3 报告的覆盖信息

报告来源快照的 `execution.summary.coverage.files` 保留当次完整文件清单。对含该清单的 V3 知识库输入，条目的 `originalSnapshot.analysisEvidence.coverage` 保留汇总、`manifestFileCount` 和 `manifestSha256`。该摘要按文件清单原序、对象键排序后计算，参与人工决定继承的证据比较，区别于扫描协议的原始字节清单摘要。条目仅通过 `analysisEvidence.fileCoverage` 提供同一路径的覆盖状态。无匹配时该字段缺省，不能推断为分析完整。列表不应将其他文件的覆盖状态当作当前文件的证据。V2 和既有冻结快照保持原表示。
