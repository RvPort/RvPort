# KB Scanner 3.0 输出合同

`scan --schema-version 3.0` 直接生成位置引用版，2.0 仍为默认、自包含的离线格式，1.0 只支持显式旧调用。未知版本在解析阶段拒绝。三版本均发布同名 JSON、HTML、日志；生成失败不降级。需要离线源码窗口时用同一固定输入显式运行 2.0。切换不会改写已有制品。

### 两端共同遵守的 3.0 数据合同

同名 change 的本节和验收口径在两个根分别维护。Scanner 拥有 JSON Schema、词汇表、规范化比对器和黄金文件，后端以同版本夹具及摘要做独立消费测试。只发布一份 UTF-8 `scan-result.json`。生产顺序固定，消费端遇到字段换序时按版本暂存校验，拒绝重复键。除下列差异，沿用 V2 业务字段、类型、顺序语义和双语词汇。

| 结构 | 约定 |
|---|---|
| `schemaVersion, scan, project, summary` | 版本 `"3.0"`。保留扫描 ID、工具与知识来源摘要、范围、状态、readiness 和原计数。`scan.sourceManifestSha256` 绑定本次实际读取的项目文件集合。平台另行绑定 projectId、scanRunId、sourceRevisionId 和固定树身份，独立 CLI 不伪造平台 UUID。 |
| `files[]` | 路径按 UTF-8 字节升序唯一。每项 `{file,sha256,bytes}`，摘要为原始字节 SHA-256 小写十六进制，路径为项目相对正斜线，禁止绝对路径、回退段、NUL、规范化碰撞和链接逃逸。清单摘要逐项拼接 UTF-8 路径、NUL、摘要 ASCII、NUL、十进制长度和 LF 后取 SHA-256。覆盖参与分析及证据定位的项目文件，保留目标与只读依赖边界。未取得内容的外部头保留缺口及引用者位置，不生成虚构文件。 |
| `steps[]`、`edges[]` | 分别为 `{ref,value}` 数组。value 是对应 V2 Step 或 Edge 按本合同替换位置后的完整内容，含原业务 id、来源、状态、配置、扩展。ref 分别为 `s:`、`e:` 加 64 位小写十六进制 SHA-256。仅本份制品内有效，不作跨版本业务键。 |
| `findings[]` | 保持原 id、fact、matchedText、conclusion、occurrences、primaryOccurrenceId 和扩展。`evidenceChain` 中原 steps/edges 数组替换为 `stepRefs[]/edgeRefs[]` 字符串数组，顺序与原数组完全相同。rootStepId、primaryPath、impactStepIds、边端点和断点仍引用发现内原业务 ID。保留 breaks、预算、截断、判定与原因，不对断点去重。 |
| `diagnostics, extensions` | 诊断计数、代表位置、知识、关系及原始 provenance 的命名空间保持原语义，不能当成字典 ref。诊断和扩展中的源码也执行相同位置规则。所有大数组逐项处理。 |

源码位置统一为 `{file,span:{start:{line,column},end:{line,column}},context:{status,reasonCodes}}`。保留已有上下文状态及原因用于语义对照，不输出 lines、highlights、窗口预算或等价代码副本。原始匹配词、必要宏表达式及推理证据仍保留。行列从 1 起，左闭右开，列为原文件行内 UTF-8 字节偏移加一，CRLF 为一个换行，不展开制表符。按生产者实际单位转换，覆盖中文、emoji、BOM、多行末列 1、EOF 和空行。缺失位置沿用允许的无位置类型并记录缺口，不以猜测补全。非法坐标或摘要不符不可映射。展示时转换到编辑器使用的字符单位。主动省略展示正文不产生 context_unavailable，不消除已有 partial/unknown，不宣称目标架构已验证。

ref 的哈希输入为 UTF-8 类型前缀 `step` 或 `edge`、NUL、规范化 value 的 UTF-8 字节。规范化采用 JSON Canonicalization Scheme（RFC 8785），禁止重复键、非法 Unicode、非有限数及有损数字转换。规范化只作用于单个字典值，数组保序，语义字段不得省略。先完成路径有关的 incoming、配置、候选用途等扩展，再按完整值去重，摘要相同时复核内容，不一致报冲突。字典按 ref 排序。每个发现内同类业务 ID 唯一，每条边两端、根、主路径、影响及断点的实际引用必须在该发现内可解析。缺失证据由合法 break 的 missingId 表达，不放宽实际引用。拒绝悬空、错型、重复定义、孤立定义和跨版本引用。允许原图含环，按既有路径与预算检验，不推断额外边。

例如调用 A 和 B 引用同一宏 M。若 M 的完整值相同，字典只写一次，两条链各保持各自顺序。若 B 的 M 增加一条 incoming，仍保留原 M.id，B 使用另一 ref。对照时按原序解引用，逐项核对差异，严禁仅按 Step.id、位置或符号合并。

结构校验见 [JSON Schema](scan-result-v3.schema.json)。同一版本内字典成员、排序和闭包须另外校验。见 [固定样本](../tests/fixtures/schema-v3/v3.json)、[V2 对照](../tests/fixtures/schema-v3/v2.json)、[规范字节向量](../tests/fixtures/schema-v3/jcs.json)。扫描器只按输入根解析文件，平台必须先校验账号与项目访问权，再凭该发现所属版本和文件摘要定位。文件哈希与字典引用均不能作为访问令牌。
