# 工具独立验收记录（2026-12-14）

与后端同名变更联合验收。内存优化已按用户要求留待后续，本轮不提高限额，不改变算法、排除规则、标准头/架构证明或候选消费语义。真实 DPDK 未复现，不宣称性能问题已解决。

证据在仓库根 `.migration-reports/kb-diagnostics-20261214/`，详细 Compose/API/故障与清理说明见 [后端联合验收记录](../../../../../../backend/openspec/changes/archive/2026-12-14-fix-kb-scan-failure-diagnostics/verification.md)。

## 单元测试

当前源码构建 `Dockerfile.test`，独立容器 2 CPU/5 GiB。执行全部独立 unit-suite 门禁及完整回归，另将隔离 unit 全集纳入同一次 coverage 统计；未用 CLI/集成测试替代单元覆盖率。

```powershell
docker buildx build --builder rvport-local-builder --load -f tools/kb-scanner/Dockerfile.test -t rvport-kb-diagnostics-tool-unit-final:20261214 .
docker exec rvport-kb-diagnostics-unit-20261214 python tests/run_container_tests.py
# 全量隔离单元合并统计使用 coverage.Coverage(branch=True, source=['kb_scanner'])，
# unittest.discover('tests/unit', top_level_dir='.')；导出 /tmp/unit-all-coverage.json 与 XML。
```

`tool-final.log`：所有独立模块门禁通过，336 项完整回归通过。`tool-unit-all.log`：1,147 项隔离单元测试通过，141.491 秒。整体行 16,204/16,390 = 98.865%，分支 6,433/6,672 = 96.418%。统计包含未加载自有模块，沿用既有 92 行排除，不新增业务排除。

| 受影响模块 | 行 | 分支 |
|---|---:|---:|
| cli | 98.400% | 94.737% |
| failure_diagnostics | 100% | 100% |
| frontends.cpp.clang_adapter | 100% | 97.826% |
| frontends.cpp.compilation_database | 97.638% | 94.444% |
| frontends.cpp.frontend | 98.734% | 96.667% |
| frontends.cpp.tree_sitter_adapter | 97.347% | 94.253% |
| pipeline.orchestrator | 95.699% | 95.833% |
| projection.projector | 100% | 94.444% |
| projection.v2.projector | 100% | 100% |

覆盖率报告 `tool-unit-all-coverage.{json,xml}` 及 `tool-coverage-gates/`，新镜像诊断模块再验证 10 项通过（`tool-image-final.log`）。共享协议夹具两端 SHA-256 相同：`60684336941b2b0589c930065d975abb5d3d35a97cd9c57e11cefa825cb52f76`。

## 真实 CLI 与边界

`tool-acceptance.json` 保存确定性 1000 文件来源、摘要、耗时/输出字节及子进程累计峰值 RSS。正常 v2 通过；缺失输入、坏规则、不可写输出、非法限额均产生对应结构化诊断。单独测试受控 MemoryError 注入以及真实 2048 MiB RLIMIT_AS 下 3 GiB 分配失败，均退出 2，明确异常与实际限制，不将其等同容器 OOM。单测覆盖父 hard limit 更小、禁用限额、不支持/应用失败、最后观察文件并非根因、编码/写入再次失败及 fatal 预算预留。

联合 Compose 通过双流洪泛、SIGKILL、短超时、真实 CLI、失败诊断 API/SSE、重试历史、导入回滚、权限、取消、Worker 重启及去重；确认未发布残缺发现。输出仅安全白名单，不保存任意异常消息或源码。普通输出仅保存计数/截断标记，协议不可得时明确降级，不伪造根因。

专属资源清理和用户环境不变的证据由后端联合验收记录引用。两个独立 OpenSpec 根分别严格校验，未自动 sync/archive/commit。
