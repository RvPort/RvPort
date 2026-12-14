## Why

扫描流水线已有结构化诊断，但 `run_scan()` 仅返回退出码；部分宽泛异常处理把 MemoryError 包装成 Tree-sitter 初始化失败，失败短路时也不会生成正常结果文件。需要以独立于完整扫描报告的有界诊断通道，把真实失败原因交给调用方。

## What Changes

- 保留原始异常类别，内存分配失败优先传播到统一失败边界，不归类为解析器安装/初始化问题。
- 在 stderr 输出版本化、限长、脱敏的机器可读诊断记录及最小失败摘要；不依赖 scan-result.json 生成成功。
- 保存真实阶段、可得的最后处理位置/进度和资源设置事实；未知信息显式缺失，不把最后文件当成根因。
- 普通异常、结果写入失败、预算未应用和低内存诊断失败都有可测试的退化路径；SIGKILL 等无机会输出时由后端提供外层证据。
- 保持默认 scan-result.json v2、显式 v1、JSON/HTML/scan.log 合同及成功检测语义；stderr 诊断不是第二份主结果，不发布失败 findings。

## Capabilities

### New Capabilities

- `kb-scanner-failure-diagnostics`: 失败诊断协议、异常保真、低内存输出及独立单元验收。

### Modified Capabilities

无。增加失败诊断边界，沿用既有管线短路、非零退出和报告版本语义。

## Impact

- `kb_scanner/cli.py`、`pipeline/orchestrator.py`、捕获异常的 frontend/适配器和新的诊断编码器；只审计并修正会吞掉异常类别的路径。
- 独立映射 CLI、异常分类、编码/脱敏、预算说明的单元测试，以假阶段/假写入器隔离解析器与 OS；真实 CLI 和受限容器验证不能替代单测。
- 对应后端 change 位于仓库根相对路径 `backend/openspec/changes/archive/2026-12-14-fix-kb-scan-failure-diagnostics`，工具只负责生产诊断，不实现任务重试、API 或数据库。
- 不改变扫描算法、架构/分支证明、排除规则、编译器假设、生成知识集及 2048 MiB 默认限制；不扩展 OS/驱动迁移分析。
- 工具整体及受影响模块行/分支至少 90%；独立 Docker 验证后与后端完成完整隔离 Compose 联调并清理临时资源。
