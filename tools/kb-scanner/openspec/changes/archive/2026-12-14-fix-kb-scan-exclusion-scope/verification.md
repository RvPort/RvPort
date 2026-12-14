# 实施验收记录

日期：2026-12-14。分支 dev，变更前提交 56bae5b。只修改 KB Scanner 与后端。外部 DPDK 原始请求和完整项目未取得，本记录不声称复现或修复所有 DPDK 内存故障。

## 接口边界

用户确认保持后端现有 API。工具 `--exclude` 继续表示任意层级目录名，`--exclude-path` 表示根相对精确文件/子树。后端仍传空 `--exclude` 及重复 `--exclude-path`，不新增请求字段、inputPlan 字段或摘要版本。完整源码物化不改变；必要依赖可以读取，但不能成为独立扫描目标。

## Docker 单元及回归

下列命令从仓库根执行，镜像由本次源码构建。容器限制 2 CPU、4 GiB；全部编译、依赖和测试均在 Docker 内完成。

```powershell
docker buildx build --builder rvport-local-builder --load --target kb-scanner-test -t rvport-kb-exclusion-tool:local -f tools/kb-scanner/Dockerfile.test .
docker run --name rvport-kb-exclusion-tool-final --memory=4g --cpus=2 rvport-kb-exclusion-tool:local
docker cp rvport-kb-exclusion-tool-final:/tmp/kb-source-chain-unit tools/kb-scanner/.migration-reports/kb-exclusion/unit-verified
```

默认入口全部通过，包括 1140 项隔离单元测试、所有模块门禁和 338 项完整回归。额外全发现回归 1496 项通过，定向真实 CLI 组件 2 项通过，历史快照定向回归 13 项通过。集成/真实 parser 结果不计为隔离单元测试证据。

覆盖统计包含 `kb_scanner`、`scripts`、`tools` 下未加载的自有 Python；第三方安装包、非执行规则数据、非部署归档及测试夹具不作为生产分母。未新增业务排除项，未降低门槛。

| 范围 | 行覆盖率 | 分支覆盖率 |
|---|---:|---:|
| 工具整体 | 97.77% | 95.16% |
| exclusion.py | 100.00% | 100.00% |
| discovery.py | 97.73% | 100.00% |
| adapters/cli.py | 100.00% | 100.00% |
| cli.py | 98.40% | 94.74% |
| core/results.py | 100.00% | 100.00% |
| frontends/cpp/workspace.py | 100.00% | 100.00% |
| frontends/cpp/compilation_database.py | 97.69% | 94.64% |
| frontends/build/adapters.py | 95.79% | 92.06% |
| frontends/build/frontend.py | 98.29% | 95.45% |
| frontends/build/workspace.py | 97.50% | 95.00% |
| cpp_frontend.py | 99.57% | 96.36% |
| projection/mapper.py | 99.35% | 95.24% |
| projection/v2/summary.py | 100.00% | 100.00% |
| tools/test_exclusion_scale.py | 98.68% | 95.45% |

证据目录 `.migration-reports/kb-exclusion/`：`default-final.log`、`unit-verified/summary.json`、`unit-verified/coverage.json`、`unit-verified/html/`、各模块 coverage JSON、`regression-final.log`、`component.log`、`snapshot.log`。

历史 JSON 金样继续比较原内容，仅先断言并移除本次新增的可选 scan-scope 扩展后比较；没有重写原发现、知识引用或结论金样。legacy C++ 文件身份经差异审计，只调整发现入口和移除重复过滤，更新对应文件 hash。

## 规模对照

使用 `tools/test_exclusion_scale.py` 的 generate / inspect / measure 子命令，专属 `rvport-kb-exclusion-scale` 卷；夹具生成不计入扫描耗时。基线镜像从变更前工具源码准备，和新镜像均无网络、2 CPU、4 GiB。每个规模各 3 次，以下为中位数。

| 授权文件 | 排除文件 | 旧耗时 | 新耗时 | 旧峰值 RSS | 新峰值 RSS |
|---:|---:|---:|---:|---:|---:|
| 1000 | 1000 | 1.960s | 2.048s | 69.97 MiB | 70.46 MiB |
| 1000 | 10000 | 3.312s | 2.005s | 71.09 MiB | 70.31 MiB |
| 1000 | 100000 | 10.428s | 1.915s | 107.65 MiB | 70.11 MiB |

正确性硬断言：只进入 `.` 和 `src`，每目录一次；不进入排除子树；授权文件始终 1000，剪枝目录 1。18 次真实扫描发现集合 hash 一致：`1b8866de3a9a849364fe8a6349f2ac0669f621d8a81fe5731203dbfb98e4b22d`。授权清单 hash：`b1b10e0ea76bffb0ee9475e8c7248a8ac89ae15a848b0b43cc3cdd8e27c801f3`。

原始记录：`scale-*-fixture.json`、`scale-*-inspect.json`、`scale-*-baseline-*.json`、`scale-*-tool-*.json`、`scale-summary.json`。独立执行脚本 `run-scale.ps1` 保留在同一证据目录。本结果只证明排除子树规模不再驱动发现阶段枚举成本，不承诺解析、依赖读取或报告整体内存问题已解决。

## 需求到证据

| 任务 | 单元/组件证据 |
|---|---|
| 1.1–1.4 | test_exclusion_scope.py；共享 24 向量，SHA-256 `7f2d7383a75b045d62d2aa8a8d579d3bb0107a3cf6e060f542deec576a15be9f`；协议、路径规范化、限额和坏输入先校验 |
| 2.1–2.4 | test_exclusion_scope.py、frontends/cpp/test_workspace.py、build_selection/test_workspace_frontend.py、test_historical_frontend.py；scandir spy、链接、错误与排序 |
| 3.1–3.4 | test_exclusion_scope.py、test_exclusion_scope_component.py；fake parser 无范围外 TU；真实 CLI 七语言、编译数据库、构建文件及必要头依赖 |
| 4.1–4.4 | test_exclusion_scope.py、schema-v2-projection inventory；未知计数、16 项有界示例、空范围、1.0/2.0/HTML/log 及非法规则不发布 |
| 5.1–5.2 | 默认模块门禁、1140 隔离单元、338 完整回归、1496 全发现回归；generatedSet/候选金样继续通过 |
| 5.3–5.4 | test_exclusion_scale.py 独立单元及 18 次真实规模对照 |
| 6.1–6.4 | 与后端同次独立 Compose，见下述联合记录；README、帮助、双根严格校验和清理 |

联合 Compose 的实际命令、API、恢复、权限、镜像身份和清理记录，以[后端验收记录](../../../../../../backend/openspec/changes/archive/2026-12-14-fix-kb-scan-exclusion-scope/verification.md)为准；原始证据位于仓库根相对路径 `backend/.migration-reports/kb-exclusion/`。两根均通过后才分别同步、归档，不自动提交或更新用户测试环境。
