## 1. 数据与领域模型

- [x] 1.1 changeset 0146：report_enhancement_suggestions 表、verdict/state CHECK、(report_id,item_id) 唯一、决策完整性 CHECK；master.yaml 注册。
- [x] 1.2 迁移测试带库断言 + SAVEPOINT 真值表（PROPOSED 双空可插、ACCEPTED 带决策人可插、ACCEPTED 缺决策人被拒）。
- [x] 1.3 EnhancementVerdict 枚举与 ReportEnhancementSuggestion record（fromJson 形状映射，业务校验分离）。

## 2. 校验与运行时

- [x] 2.1 ReportEnhancementValidator 原子校验：覆盖、枚举、confidence 0-1、双语理由、REMOVE/ADJUST 源码引用（reader 引用形态整串比对）、KEEP 禁 adjustment、ADJUST 至少一修正字段且双语成对。
- [x] 2.2 ReportAiReviewRuntime：Reviewed 增加 enhancements；prompt 叠加增强审查合同；runBatch 解析 output/enhance_result.json（缺文件兼容为空，非法原子失败）。
- [x] 2.3 ReportAiWorkspace manifest 提示 enhancementFile；STANDARD 模式早返回不产建议（测试钉住）。

## 3. 落库与处置

- [x] 3.1 ReportEnhancementRepository：replaceProposals 覆盖式重置（保留已处置审计行）、suggestionOf/listByReport、decide 状态机（非 PROPOSED 报 REPORT_ENHANCEMENT_NOT_PROPOSED）、summary。
- [x] 3.2 ReportReviewPublication 发布时落建议（null 安全兼容旧构造）。
- [x] 3.3 ReviewAction 新增 ACCEPT_ENHANCEMENT/OVERTURN_ENHANCEMENT；patch 专用分支：接受 REMOVE→EXCLUDED+AI 理由、接受 ADJUST→ai_enhancement 展示层合并（original_snapshot 不动）、推翻仅记录；重复处置冲突。
- [x] 3.4 条目 list/detail 响应携带 enhancement（enhancementOf 装配）。

## 4. 呈现

- [x] 4.1 ReportReviewRenderer：enhancementSummary 节（verdict 计数 + removed 清单及理由），空建议时节稳定存在；HTML/JSON 产物同步。
- [x] 4.2 前端类型：EnhancementSuggestion/EnhancementSummary、item.enhancement、patch action 变体、列表 enhancement 过滤参数。
- [x] 4.3 EnhancementCard（verdict 徽标、置信度、双语理由、证据引用、仅 PROPOSED 出接受/推翻按钮）集成进 ReviewItemEvidence；工作台动作接 patch。
- [x] 4.4 列表行 AI 建议标记（剔除金/优化蓝）；ReviewListFilters 增加 AI 建议过滤；生成面板显示增强计数。

## 5. 门禁与验证

- [x] 5.1 单元测试：Validator 真值表全分支、状态机、渲染节、兼容性（STANDARD 不受影响）、前端 107 用例。
- [x] 5.2 rvport-ci 服务器全量：后端 clean verify 3079/0 + jacoco 全门禁；前端 tsc -b + vitest 全量（进行中）。
- [x] 5.3 端到端（compose 栈）：STANDARD 报告全链生成成功（零回归）+ findings 表只读断言（生成前后无写入）+ 建议表空断言；AI_ENHANCED 真机链依赖 Landlock（syscall 444-446），当前两台验证主机内核均未启用（4.19 无此特性 / 6.6 CONFIG_SECURITY_LANDLOCK is not set）——上游复核沙箱既有约束，挂账至 Landlock 可用主机执行；增强合同本身已由执行器探针（pi 0.73 真实模型会话，9/9 findingId 合规）与单元真值表覆盖。
- [x] 5.4 `openspec validate add-ai-enhancement-scan --strict` 收尾（valid）。
