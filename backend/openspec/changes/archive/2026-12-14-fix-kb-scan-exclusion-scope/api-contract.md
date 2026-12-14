# 既有 API 对接说明

2026-12-14 用户明确：保持现有 API，修复 Scanner 和后端清单剪枝。不得新增 excludeDirectoryNames 或 kbExclusionPolicy，不改 inputPlan/摘要版本。

## 请求保持不变

POST /api/projects/{projectId}/kb-scans 继续接受 language、sourceArch、scanScope 和 excludePaths 等原字段。
excludePaths=["drivers","doc","examples","app"] 表示固定源码根的四个精确路径，不是任意层级目录名。scanScope=PATHS 与排除取交集，排除优先，不能自动剥离压缩包顶层目录。
目录名语义仍由工具直接调用的 --exclude 提供；后端原有 --exclude 空值及 --exclude-path 编码保留。前端合并输入框的语义差异只记录，不在本轮修改或要求前端配合才能使用原精确排除。

## 范围及统计

后端在目录入口剪枝；PATHS 外范围使用目录级补集，避免逐子文件展开。files/knownSourceFileCount 只表达真实已枚举文件，跳过子树内容未知，denominatorKnown=false。
真实目录计数、未知子树文件数与空范围说明使用已有 coverage/summary 可扩展容器及诊断；工具 v2 使用 summary.extensions 的命名空间 org.rvport.kb-scanner.scan-scope，v1 沿用已有 summary 扩展能力。不新增 schema/必需字段或握手，不要求旧结果回填。
实际执行计数无法可靠取得时为 null/false；不能复制 PLANNED 数为完成数。后端 scanScope 使用 message/message_en，工具扩展使用 limitation/limitation_en 和 reasonCodes；示例有界、路径相对化。
排除 TU 不应通过编译数据库再次扫描；范围内源码必要依赖头可以被读取，但不能以排除文件为主位置产生独立发现。缺失依赖保持 unknown。

## 兼容与验收

原请求校验、权限、错误外壳、自动链、重试、恢复、摘要身份、历史读取和报告来源保持现状。后端不在导入后删除发现来掩盖 Scanner 漏排。
创建扫描时，现有解析器拒绝的非法路径/范围/语言映射为 400 KB_SCAN_OPTIONS_INVALID，修复此前落入 500 的边界；错误外壳不变，message 与 details.messageEn 不回显用户路径，任务和扫描记录均不写入。基线确认的原错误映射不变。
contract-vectors.json 包含工具完整语义向量；后端只执行自身原接口可表达的精确路径子集，不能据向量给接口新增字段。用真实 API 验证精确排除、嵌套同名保留、PATHS/空范围、报告限制、恢复及跨账号拒绝。
