# 扫描进度交付验证

本次只验证可观测性、兼容性和回收。以下命令从仓库根目录依次执行，使用专用一次性容器。联合环境及终止证据见[后端验收记录](../../../../../../backend/openspec/changes/archive/2026-12-22-add-kb-scan-progress-and-timeout-handling/verification.md)。

```powershell
docker build -f tools/kb-scanner/Dockerfile.test --build-arg UBUNTU_IMAGE=ubuntu:noble@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391 -t kbp22-scanner:test .
docker run -d --network none --cpus 2 --memory 3g --memory-swap 3g --name kbp22-unit --entrypoint sleep kbp22-scanner:test infinity
docker exec kbp22-unit python -m unittest -v tests.unit.test_live_progress tests.test_live_progress_cli
docker exec kbp22-unit taskset -c 4,5 python tests/run_container_tests.py
docker exec kbp22-unit sh -ec 'mkdir -p /tmp/cov21; for f in /tmp/*.coverage; do cp "$f" "/tmp/cov21/.coverage.$(basename "$f")"; done; export COVERAGE_FILE=/tmp/cov21/.coverage; python -m coverage combine /tmp/cov21; taskset -c 4,5 python -m coverage run --branch -a --source=kb_scanner,scripts,tools,tests.performance.projection_probe,tests.performance.v3_compare -m unittest tests.unit.test_retained_tools tests.unit.test_retained_measurements tests.unit.test_branch_selection_scale tests.unit.test_exclusion_scale tests.unit.test_test_content_scale tests.test_knowledge_production_contracts tests.unit.schema_v2_projection.test_projection_paths tests.unit.test_schema_v3 tests.unit.test_v3_compare; python -m coverage json -o /tmp/all-latest.json'
```

- 进度与 CLI 定向测试 8 项通过。V2、V3 各收到 40 条阶段事件。分别对比开关前后的 JSON、HTML 和 scan.log，内容一致。双进程实验中 TERM 清除本次运行目录，另一进程保持工作。强杀后可用托管父目录定位 .owner。
- 默认门禁退出码 0。19 轮检查包含重复运行的独立覆盖率套件，不相加计算唯一用例。最后的 340 项回归通过，合并后附加 51 项测试通过。
- 使用 coverage.py 的 branch 模式，基于全部 kb_scanner、scripts 和 tools 自有 Python 文件统计，包含未加载的文件。测试程序、测试夹具、第三方库和生成制品不计入自有产品源码。各受影响文件逐项核对行、分支均至少 90%。报告位于仓库根下的 `backend/.migration-reports/kbp22/`，包括 kquick2.log、kfull2.log、kcov2.log 和 kcov2.json，均不随仓库发布。

| 范围 | 已覆盖行 / 总行 | 已覆盖分支 / 总分支 |
|---|---:|---:|
| 工具整体 | 20594 / 20835 | 7999 / 8286 |
| progress.py | 73 / 73 | 22 / 22 |
| scratch.py | 99 / 99 | 28 / 28 |
| cli.py | 131 / 135 | 34 / 36 |
| pipeline/orchestrator.py | 105 / 105 | 26 / 26 |
| pipeline/composite.py | 255 / 255 | 78 / 78 |
| frontends/cpp/frontend.py | 104 / 105 | 37 / 38 |
| analyzers/evidence_graph.py | 736 / 748 | 323 / 342 |
| graph/catalog.py | 572 / 574 | 186 / 188 |
| projection/publisher.py | 68 / 70 | 23 / 24 |
| projection/v2/pages.py | 94 / 95 | 45 / 46 |

计数单位及旧调用行为见[协议文档](../../../../docs/live-progress.md)。
