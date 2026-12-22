# Analyzer 第二轮优化与验收

## 对照方法

使用扫描器独立根内的 Docker 验收环境，分支为 `codex/optimize-kb-result-and-report-storage`。前版取修改前工作树，包含第 16 节成果。固定 2,279 个 vectorscan 输入文件，按 7.5 的语言和排除范围选入 1,873 个文件，保留 SIMDe 测试。比较时不读取主机编译参数或数据库。主库每个阶段检查 `PRAGMA cache_size = -8192`。前后版均为新扫描进程、新中间库。采样与有序摘要分开，摘要耗时不计入 Analyzer。嵌套子步骤不得与父步骤累加。

本地留档在工具目录下的 `.migration-reports/analyzer-17-1218/`，其中原始输入、日志和数据库不入版本库。下表是 SHA-256 清单文件本身的摘要。

| 清单 | SHA-256 |
|---|---|
| full-input.sha256 | 36208daa7e46f22699e77322dc761b29535e5f1439908ac836e2105b72e66721 |
| rules.sha256 | cd5e26c87c14ce0c3085781b3b5311471ca3d85d5cf824223ed67ac2b40e713d |
| p0.sha256（前版） | 0401bbd701d24ff07e8b6cd8ba34f56a748383fe5941115af5ece23369d584c3 |
| final.sha256（最终版） | 1310c46abd02897f31677a05bae39b684cf9f07be85eededb4180fcc6564dbe7 |

## 分项取舍

- P0 在临时库按主体及名称建立定义、undef 和条件区间索引，定点查询只取两条定义或最内层守卫。内存输入使用排序区间和前缀最大终点。原始条件、递归路径、编译上下文没有跨位置缓存。按快照与规则复用事实头匹配，长记录回读原文。基础需求按封存代次写入工作表，追加事实先遮盖再计算。成功校验的边前缀和封存层可复用，派生边仍须检查。
- P1 在 TU 内复用冻结状态和有界来源快照，保留受限架构域、来源冲突及超限降级。重复头文件复用统计和有序页，活动性仍逐次回放。候选用途只提前保存范围和 ID，命中后才读作用域正文。冲突检测先按定义种类裁剪知识，再取确认项。首次切片暴露消费者仍按完整对象访问范围记录的问题，已修复并增加从定位到物化的回归。失败轮不参与计时。
- SQLite 单独试验 54,000 次写入、36,001 个不同键，含覆盖，逐组核对所有绑定行号和最终正文哈希。512 条或 256 KiB 先到即刷新。四次交错的逐条 UPSERT RETURNING 中位数 2.822 秒，批写并按 ID 查回 rowid 为 2.795 秒，后者两轮更慢。保留逐条 UPSERT，复用同一表和写入代次的符号行号。见 `batch.py` 和 `batch.log`。
- P2 只在 Analyzer 生命周期中允许借用。真实内存计费仍取缓存驻留量。容量控制考虑解析预留、账户、进程 RSS、地址空间和容器余量。退出或压力到来时归还额度，仍在使用的条目保留计费。大分块冷读先验证并绕过缓存，再按复用与重建成本准入。

## 两个真实文件的额外计数

使用 `simde/test/x86/avx2.c` 和 `simde/test/arm/neon/aba.c`。附加计数开销仅存在于本组。顺序为前版、最终版、旁路 Weighted LRU、每次归还后强制淘汰。四组均保留 4,851 个实体、5,372 条关系、3,098 条证明与 17 条诊断，四类有序摘要逐一相等。

| 观测量 | 前版 | 最终版 |
|---|---:|---:|
| 守卫求证次数 | 40 | 40 |
| 文件内逐项访问 / 索引查询（单位不同） | 1,455 次访问 | 42 次查询 |
| 正则请求 / 实际编译 | 19,989 / 25 | 291 / 13 |
| 证明需求入口 / 基础计算 | 2 / 2 | 2 / 1 |
| 端点校验涉及行数 | 1,753 + 5,365 + 6 | 1,753 + 3,612 + 6 |
| 合流 / 快照调用 | 36 / 38 | 36 / 38 |
| 窗口 COUNT/SUM | 4 | 4 |
| 正文解码 | 137,635 | 64,356 |
| 符号行号查询 | 1,307 | 180 |
| Analyzer 秒数 | 20.09 | 15.15 |

旁路与强制淘汰分别耗时 29.49 和 31.71 秒。该小样本没有观察到合流调用或窗口统计减少。重复包含的定向单测对两个筛选范围各访问五次，共查询四次，逐出后再查询一次。见 `cbase.events`、`cafter.events`、`bypass.events`、`evict.events`。

## 语义检查

局部宏回放沿用原 25 文件样本及 695 个常量标签。241 个启用位置中 233 个正确、8 个未知、0 个误排除。454 个禁用位置中 410 个正确、29 个误保留、15 个未知。按未知也保留计算额外候选为 44 个。另在隔离副本等宽替换 6 处默认宏的定位实验中，68 个位置全部吻合（24 启用、44 禁用）。没有在正式扫描时替换源码。见 `labels/checklocal.jsonl` 与 `labels/substitute.jsonl`。

两个文件与 39 文件样本重新走默认 V2 发布路径，`rerun.sha` 与 `rerun39.sha` 中 JSON、HTML 和日志共六项 SHA-256 均与上轮 `graph-p12-1217` 一致。覆盖候选位置、配置、来源与引用闭包。全量用四类 Analyzer 有序输出比对，另跑一次最终版发布。没有把全量前后版三制品逐字节等价作为本次结论。

## 78 文件逐组对照

时间单位为秒，RSS 为 MiB。记录按运行次序排列，P1 和 P2 均包含前一级修改。P2 各组均与前版的四项有序摘要一致。样本受同时运行的任务影响，部分构建选择耗时上升，不能将相邻行差值视为单项收益。

| 轮次 | 总时间 | 源码图 | 构建选择 | 测试内容 | 候选用途 | RSS | 借入 / 归还 MiB |
|---|---:|---:|---:|---:|---:|---:|---:|
| 前版 | 247.02 | 63.68 | 122.44 | 30.90 | 24.21 | 505.79 | 无 |
| P0 | 192.98 | 38.32 | 135.77 | 4.98 | 9.54 | 499.57 | 无 |
| P1 | 237.91 | 53.76 | 158.10 | 6.78 | 11.50 | 464.29 | 无 |
| P2 默认 | 239.02 | 59.91 | 153.32 | 6.73 | 9.72 | 458.40 | 0 / 0 |
| P2 64 | 232.92 | 58.29 | 154.02 | 4.49 | 8.58 | 475.91 | 64 / 64 |
| P2 128 | 190.50 | 41.92 | 121.74 | 6.89 | 12.22 | 505.54 | 128 / 128 |
| P2 128 | 252.87 | 65.15 | 160.42 | 5.79 | 12.75 | 515.01 | 128 / 128 |
| P2 64 | 169.81 | 40.83 | 111.95 | 4.52 | 7.67 | 473.90 | 64 / 64 |
| P2 默认 | 169.93 | 38.61 | 112.66 | 5.65 | 8.06 | 458.84 | 0 / 0 |
| P2 1536 MiB 预算 | 180.00 | 43.32 | 117.72 | 5.17 | 8.11 | 457.34 | 0 / 0 |

借用量指获准的额度。只有离线试验 `window.py` 为两个非零组模拟 512 MiB 容器可用余量，时间与进程峰值均为实测。各组退出后未还额度为零。默认与 64 MiB 反向复测只相差约 0.12 秒，128 MiB 波动更大，未见可重复的明显收益。故保留统一借还和回收实现，生产默认额外借用量为 0，缺可靠读数时不借用。SQLite 页缓存保持 8 MiB。

## 完整 vectorscan 对照

Analyzer 中位数从 1347.06 秒降至 926.14 秒，减少 31.25%。仍比 635 秒目标多 291.14 秒。前后版本交错启动，使用同一基础镜像 9b14daf39407 与 SQLite 3.45.1，前版和最终版分别绑定 CPU 0、1 及 6、7，独立发布用 8、9。每组申请 2 CPU、2 GiB 内存、无额外 swap，进程地址空间硬限 2 GiB。各容器共享宿主机，部分时段并发，未清宿主机页缓存。两轮都变快，但 CPU 负载和物理读不同，尤其首轮前版较慢。结果仅代表本轮观测，不能直接外推到单独运行或与历史最快值比较。

| 指标 | 前 1 | 后 1 | 前 2 | 后 2 | 前中位 | 后中位 |
|---|---:|---:|---:|---:|---:|---:|
| Analyzer 秒 | 1575.21 | 966.71 | 1118.90 | 885.56 | 1347.06 | 926.14 |
| 源码图 _source | 999.84 | 642.66 | 686.14 | 597.40 | 842.99 | 620.03 |
| 构建选择 _build | 288.19 | 228.26 | 242.04 | 207.18 | 265.11 | 217.72 |
| 测试资产 _test_assets | 74.32 | 34.63 | 53.05 | 29.94 | 63.69 | 32.29 |
| 测试内容 _test_content | 44.01 | 10.53 | 33.81 | 8.52 | 38.91 | 9.53 |
| 测试选择 _test_selection | 16.72 | 15.85 | 15.43 | 13.82 | 16.08 | 14.83 |
| 架构族 _family | 3.92 | 1.86 | 1.86 | 1.76 | 2.89 | 1.81 |
| 多版本 _multiversion | 0.00 | 0.02 | 0.00 | 0.00 | 0.00 | 0.01 |
| 候选用途 _usage | 138.61 | 26.53 | 79.64 | 20.94 | 109.12 | 23.73 |
| 其中 实体索引 index | 442.62 | 243.56 | 307.52 | 243.19 | 375.07 | 243.37 |
| 其中 宏与调用 _calls_and_macro_invocations | 119.83 | 83.21 | 76.08 | 71.85 | 97.95 | 77.53 |
| 其中 守卫关系 _branch_relations | 177.59 | 126.28 | 119.56 | 117.96 | 148.58 | 122.12 |
| 其中 宏替换 _macro_replacements | 13.70 | 10.93 | 9.63 | 9.28 | 11.66 | 10.11 |
| 其中 关系校验 _validate_relations | 11.28 | 14.73 | 8.41 | 12.40 | 9.85 | 13.57 |
| 其中 证明路径 proof_resolve | 137.67 | 97.25 | 91.95 | 87.30 | 114.81 | 92.28 |
| 其中 选择绑定 bind_branch_selection | 47.64 | 33.39 | 45.21 | 32.13 | 46.43 | 32.76 |
| CPU 秒 | 1563.53 | 950.43 | 1095.79 | 864.28 | 1329.66 | 907.36 |
| 峰值 RSS MiB | 927.50 | 935.55 | 917.36 | 931.74 | 922.43 | 933.64 |
| 采样峰值 VSZ MiB | 935.88 | 959.30 | 935.36 | 944.41 | 935.62 | 951.85 |
| 临时盘观测峰值 GiB | 11.76 | 11.78 | 11.76 | 11.78 | 11.76 | 11.78 |
| rchar GiB | 209.32 | 190.35 | 209.33 | 190.34 | 209.33 | 190.34 |
| wchar GiB | 32.42 | 32.27 | 32.42 | 32.27 | 32.42 | 32.27 |
| read_bytes GiB | 3.50 | 3.64 | 2.11 | 0.59 | 2.80 | 2.11 |
| write_bytes GiB | 18.44 | 18.15 | 18.26 | 18.15 | 18.35 | 18.15 |
| LRU hits | 15999358.00 | 16003864.00 | 15999239.00 | 16004920.00 | 15999298.50 | 16004392.00 |
| LRU misses | 722495.00 | 722128.00 | 722614.00 | 721072.00 | 722554.50 | 721600.00 |
| LRU evictions | 703163.00 | 696804.00 | 703347.00 | 696234.00 | 703255.00 | 696519.00 |

前后均处理 3,047,114 条证据和 19,265 条知识。图中实体按存储顺序校验行摘要，依次纳入 ID 和摘要，其余集合按顺序计算稳定标识摘要。每轮从新进程启动至 Analyzer 出口，RSS 取进程高水位，VSZ 取预算模块采样，临时盘取阶段记录和约每 20 秒目录采样的最大值。首轮目录采样从中途开始。CPU、LRU 和 /proc/self/io 取 Analyzer 起止差。rchar、wchar 为逻辑量，read_bytes、write_bytes 为内核 I/O 记账。四轮阶段出口均未触发压力回收。引擎未提供可核验的 cgroup current、limit 和 peak，以上进程测量不能替代容器限制验收。

| 输出 | 每轮数量 | 有序 SHA-256 |
|---|---:|---|
| entities | 1309254 | 1992f369cf9eb76920c6b6c847b0794a0a810129142177bd1eba5d641e6470eb |
| relations | 1700601 | e0835e0699bc56eb0a39cafc03f4f82a6dffe983c6fa043c20895e32aeb1984b |
| proofs | 50474 | 7451d7f371806955a25bb742e9182fa0fec659f39cec9991bae0eaf53303b947 |
| diagnostics | 426889 | e3891887318481b0056c471df96abbac87f4cacd43637a016a255139667373d3 |

四轮状态均为 partial，原有分支选择、宏预算耗尽及未解析包含等诊断保留。完整记录见 `pre1.events`、`after1.events`、`pre2.events`、`after2.events`、`metrics.json` 和 `check.log`。关系校验中位数从 9.85 秒增至 13.57 秒，减少重复校验行数未直接转化为该子步骤加速。下一步优先测量实体索引写入与守卫边生成中的 SQLite 访问、宏回放和证明查询，分开计量不同命中率下的成本，保持原有分析范围。

## 默认 V2 从采集到发布

第 7.5 项单独运行至发布完成，退出码 0。两次输入检查及最终扫描器文件、规则清单核对通过。从首阶段开始到投影结束 4,916.73 秒，超过 1,800 秒目标 3,116.73 秒。此时间不含进程启动和制品校验。进程峰值 RSS 1,319.34 MiB，低于 1,536 MiB。临时目录观测峰值 17.23 GiB，不含已发布制品。该轮没有更改生产超时。7.5 仍未完成。

| 阶段 | 秒 |
|---|---:|
| 源码清单 | 0.56 |
| 知识库 | 0.66 |
| 前端解析 | 1035.68 |
| 归一化 | 695.96 |
| Analyzer | 964.15 |
| 检测 | 153.00 |
| 分类 | 29.53 |
| 评估 | 24.18 |
| 报告投影 | 2007.73 |

投影约占 40.8%，单独一项已超过全程目标。下一轮全流程优化应先拆解投影、解析与归一化。报告包含 17,511 条发现，其中 16,984 条候选、276 条排除、251 条提示。发布完成，评估仍为 provisional。见 `full.events`、`full.disk`、`full.err` 和 `full.sha`。

| 制品 | 字节 | SHA-256 |
|---|---:|---|
| scan-result.json | 4268037098 | e61d0aad3fd5e200c1cbcb4c612012b4fb9f4e0a8f95aa6dc354d194b33e8b16 |
| scan-report.html | 39372887 | 113d43b0bf748088f360ae61e8c0ebbeb34dd8d942ea9fd4704732a0ca3614e2 |
| scan.log | 2267519 | edf299ab0776c35c954b4823d2f6cfba439fdc828f6fc9241f153a2a47862448 |

容器内正式发布命令如下。分组对照使用各自源码副本和 CPU 亲和性，将 `-m tests.performance.bounded_child` 换成 `/exp/cache.py`，在 Analyzer 出口计时后计算摘要。独立核对在比较容器中执行 `python verify.py`，仅保留验收记录和摘要。

```sh
PYTHONHASHSEED=0 PYTHONPATH=/after:/exp KB_SCANNER_MEMORY_LIMIT_MIB=2048 MALLOC_ARENA_MAX=2 \
taskset -c 8,9 prlimit --as=2147483648:2147483648 /opt/kb-scanner-venv/bin/python -u -m tests.performance.bounded_child scan \
  --input /tmp/vs --rules /exp/rulesets/riscv-porting --language c,cpp,rust,go,java,python,asm \
  --exclude "" --exclude-path build --exclude-path node_modules --exclude-path .git --exclude-path target \
  --exclude-path __pycache__ --exclude-path third_party/simd --exclude-path vendor/x86 \
  --source-arch x86 --target-arch riscv64 --output /tmp/res-full
```

## Docker 单元测试与覆盖率

在工具根执行，镜像从当前工作树构建。测试入口退出码 0，运行器 26 项、主门禁 1,273 项、末组回归 338 项均通过，各专项套件有重复用例，不合并计数。覆盖率纳入 kb_scanner、scripts、tools 的 232 个自有可执行文件，包含未加载模块。测试辅助代码单独统计。见 `unit.log`、`coverage/coverage.json`、`coverage/summary.json`、`coverage/html/index.html` 和 `runner.json`。缺测文件与单独行或分支未达标的失败路径由运行器单测覆盖。

```powershell
$env:BUILDX_BUILDER='rvport-local-builder'
$env:RVPORT_KB_SCANNER_TEST_IMAGE='kb1718:unit'
docker compose -p kb1718 -f compose.test.yml build kb-scanner-test
docker run -d --name kb-unit-1718 --network none --cpus 2 --memory 3g --memory-swap 3g --entrypoint sleep kb1718:unit infinity
docker exec kb-unit-1718 sh -ec 'taskset -c 2,3 python tests/run_container_tests.py'
```

| 统计范围 | 行 % | 分支 % |
|---|---:|---:|
| 整体 | 98.05 | 95.62 |
| kb_scanner/working_set.py | 100.00 | 100.00 |
| kb_scanner/graph/catalog.py | 99.65 | 98.94 |
| kb_scanner/spool.py | 99.80 | 99.51 |
| kb_scanner/intermediate.py | 99.60 | 98.68 |
| kb_scanner/pipeline/composite.py | 100.00 | 100.00 |
| kb_scanner/detectors/matchers.py | 97.50 | 93.10 |
| kb_scanner/detectors/demand.py | 97.40 | 93.75 |
| kb_scanner/analyzers/architecture_guards.py | 100.00 | 97.44 |
| kb_scanner/analyzers/architecture_constraints.py | 98.91 | 95.61 |
| kb_scanner/analyzers/evidence_graph.py | 98.25 | 94.15 |
| kb_scanner/analyzers/macro_session.py | 100.00 | 99.32 |
| kb_scanner/analyzers/macro_state.py | 100.00 | 100.00 |
| kb_scanner/analyzers/candidate_usage/session.py | 99.13 | 97.92 |
| kb_scanner/analyzers/candidate_usage/conflicts.py | 100.00 | 96.15 |
| kb_scanner/analyzers/candidate_usage/demand.py | 97.87 | 92.86 |
| kb_scanner/analyzers/candidate_usage/analysis.py | 100.00 | 100.00 |
| tests/performance/analyzer_compare.py | 100.00 | 100.00 |
| tests/run_container_tests.py | 99.80 | 99.23 |

## 独立 Compose

从仓库根执行。下列为本轮命令记录，专用凭据与构建依赖副本只在验收时存在。隔离覆盖文件移除宿主机端口映射，使用独立网络、卷和账号。未复用现有部署的服务或数据。

```powershell
$out='tools/kb-scanner/.migration-reports/analyzer-17-1218'
$base='tools/kb-scanner/.migration-reports/kb-ix16'
$cs=@('compose','-p','kb1718-stack','--env-file',"$out/stack.env",'-f','docker-compose.yml','-f',"$out/isolated.yml",'-f',"$base/local-llvm.yml")
docker @cs build --builder rvport-local-builder --build-arg UBUNTU_IMAGE=ubuntu:noble@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391 --build-arg KB_SCANNER_PIP_INDEX_URL=file:///app/tools/kb-scanner/kb1718-wheelhouse
docker @cs up -d --wait --wait-timeout 420
docker exec kb1718-smoke python -u /tmp/business.py
docker @cs down -v
```

一次启动后前端、后端、PostgreSQL、Redis、MinIO、RabbitMQ 健康，Worker 运行，AI 执行器退出码 0。首次建库日志中有建表前查询 `databasechangeloglock` 的错误，后续 150 条变更已执行，迁移锁已释放。Worker 的 221 个扫描器文件与最终清单一致。隔离小项目导入后执行扫描，latest 与分页正常，70 条原始发现排除 10 条，60 条候选进入普通评估，复核页 60 条，并核对 overview。见 `compose-build.log`、`compose-up.log`、`health.txt`、`compose.log`、`db-check.log` 和 `business.log`。

已清理本轮独立 Compose、临时容器、卷、网络、测试镜像、隔离环境文件中的凭据和额外构建副本。保留原有基础镜像及忽略目录内的验证记录。未修改其他工具或应用程序。后续全流水线规模、性能和环境门槛沿用 [任务清单](tasks.md) 的未完成项。
