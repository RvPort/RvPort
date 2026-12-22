# Schema 3.0 独立验证

> 后续[容器限额及全量分阶段复验](revalidation.md)已核验真实控制器。三对最终版本的投影墙钟降幅为 18.11%，仍未通过 30% 门禁。下文保留较早轮次的原始结论。

## 环境与可复核输入

当前分支 `codex/optimize-kb-result-and-report-storage`。本次只在独立容器中运行，复用了同一工作树内尚未归档的有界流水线。没有把它的验收状态计入本变更。下文路径相对于本工具，原始测量保留在本地 `.migration-reports/v3-1219/`，源码、日志和凭据不随文档发布。

- 固定 vectorscan 解包目录共 2,279 文件，包含 simde/test，实际分析 1,873 文件，无编译数据库。`full-input.sha256` 清单的 SHA-256 为 `36208daa7e46f22699e77322dc761b29535e5f1439908ac836e2105b72e66721`，`rules.sha256` 清单为 `cd5e26c87c14ce0c3085781b3b5311471ca3d85d5cf824223ed67ac2b40e713d`。GCC/Clang 头清单与规则按同一包布局放置。保持按语言、架构、排除目录的相同输入。
- 固定运行镜像 `9b14daf394076ece9fb7bcd4f6fb88b682bac84972230a163c82e7c6937cf421`，将实际工作树的 Scanner、测试驱动和规则复制进 /exp。V2 原实现模块清单摘要 `a67d29030739da5d58502efe23761d68123a48c308a662c6756710913e930c1a`，第一版 V3 为 `629bcd0c7933d6580ebb2ab0f43ae3646818aed5e282af3ab762c3ccebd319cf`。发现单条聚合诊断含 424,275 个引用后，改成逐项编码，最终为 `0755404129e4bb370fec19f51488c3d9db78baab95630a538f900963548cb282`。
- 每轮新进程、独立空临时库。`--network none --memory 2g --memory-swap 2g --cpus 2`，进程用 taskset 绑定两核，SQLite 默认页缓存 8 MiB。容器 inspect 配置为 2147483648 / 2147483648 / 2000000000。Kiri 暴露的 cgroup2 无 memory controller，Docker stats 显示 0 B / 31.22 GiB，无法核验容器硬限制和 swap，**该门禁未通过**。子进程诊断及阶段事件均核实 2 GiB 地址空间。RSS 用 ru_maxrss，VSZ 和临时盘为采样值，不能作为容器硬限制证明。
- 以下为第一轮实际命令。其余轮次切换 `--schema-version 2.0` 或 `3.0` 及输出目录，分别绑定 2,3、6,7、8,9、10,11、12,13。实际并发在不同核对上运行，受共享磁盘、并行构建和宿主调度影响。独立性能运行不套用平台 1,800 秒上限，也没有修改平台配置。

```sh
PYTHONHASHSEED=0 PYTHONPATH=/exp KB_SCANNER_MEMORY_LIMIT_MIB=2048 MALLOC_ARENA_MAX=2 taskset -c 6,7 prlimit --as=2147483648:2147483648 /opt/kb-scanner-venv/bin/python -u -m tests.performance.bounded_child scan --schema-version 3.0 --input /tmp/vs --rules /exp/rulesets/riscv-porting --language c,cpp,rust,go,java,python,asm --exclude "" --exclude-path build --exclude-path node_modules --exclude-path .git --exclude-path target --exclude-path __pycache__ --exclude-path third_party/simd --exclude-path vendor/x86 --source-arch x86 --target-arch riscv64 --output /tmp/pair1a >/tmp/pair1a.events 2>/tmp/pair1a.err
/opt/kb-scanner-venv/bin/python -m tests.performance.v3_compare /tmp/baseline/scan-result.json /tmp/pair1a/scan-result.json
```

## 语义及空间

原 V2 全量 JSON 4,268,035,877 字节，SHA-256 `b14295191a6f03c07948a153cd6cbde172bfd38a76b188b9fcfd96733707e000`，与此前固定同布局样本相同。`branch-selection.macro-include-unresolved` 为 92，未再多出 10 条。V3 为 308,829,458 字节，SHA-256 `8be21b91178dea3fd86e0a6f0a5e828684254048a29c5304529a754daae85cf4`，体积降低 92.76%。首轮对照见 `compare-stream.log`。比较器用 SQLite 解引用，检查定义完整性、顺序、清单摘要、未使用项，按原序逐发现核对上下文省略后的业务字段，诊断引用逐个规范化后按序累积摘要。

| 核对项 | 原出现次数 | V3 存储 |
|---|---:|---|
| 发现 | 17,511 | 17,511 |
| 位置 | 17,514 | 17,514 |
| 步骤 | 804,236 | 52,890 个定义，保留全部引用 |
| 关系 | 221,336 | 61,625 个定义，保留全部引用 |
| 断点 | 41,832 | 41,832 |
| 分组诊断 | 1,452 | 保留内容、顺序及引用 |

### 机制测量

- 真实 SQLite、IntermediateStore 和字典编码器，单个集合 1,000,000 个引用，输出均为 69,000,001 字节。512 MiB 预算下，20 个唯一值和 100 万个唯一值分别用时 6.923 / 82.193 秒，峰值 RSS 58,728 / 71,316 KiB。2,048 MiB 预算下分别 5.355 / 83.164 秒，58,784 / 114,340 KiB。结束时临时文件合计 69,758,976 / 201,904,128 字节。见 `stress.log`。这是单集合编码压力测试，未把合成数据冒充完整业务图。
- 另取真实源文件 avx2.h、avx2.c、CMakeLists.txt 进行 `python -m cProfile -o /tmp/3.pstats -m tests.performance.bounded_child scan` 子集归因。602 次证据链构建累计 14.492 → 12.316 秒，位置计算 5,063 次 / 1.064 秒 → 3,202 次 / 0.283 秒，V3 字典 intern 13,117 次 / 2.249 秒。发布 0.204 → 0.248 秒。全程 json.dumps 578,020 → 575,706 次。投影阶段 29.24 → 24.48 秒。详见 `detail-2.txt`、`detail-3.txt`。统计包含父子调用，不能相加。该子集用于定位热点，不能外推为全量投影分项或 CPU 数据。

## 全量对照

| 轮次 | 版本 | 流水线秒 | 投影秒 | 峰值 RSS MiB | 采样 VSZ MiB | 投影 CPU 秒约 | 投影 wchar 增量约 |
|---|---|---:|---:|---:|---:|---:|---:|
| baseline | 2.0 | 4748.20 | 1942.21 | 1242.6 | 1182.5 | — | — |
| pair1a | 3.0 初版 | 4146.61 | 1041.05 | 1217.0 | 1164.6 | — | — |
| pair1b | 2.0 | 5597.40 | 1601.02 | 1235.8 | 1177.9 | 1457.4 | 10138885264 |
| pair2a | 2.0 | 5421.96 | 2251.99 | 1244.3 | 1169.0 | — | — |
| pair2b | 3.0 最终 | 4428.66 | 811.28 | 1066.8 | 1085.3 | 742.6 | 4293779530 |
| pair3a | 3.0 初版 | 4226.65 | 1023.09 | 1208.5 | 1151.6 | — | — |
| pair3b | 2.0 | 5624.22 | 1518.42 | 1243.6 | 1180.2 | 1393 | 10141294022 |
| more1 | 3.0 最终 | 4899.76 | 883.29 | 1062.7 | 1083.3 | 813.8 | 4294870912 |
| more3 | 3.0 最终 | 4795.40 | 870.59 | 1056.7 | 1071.3 | 798.7 | 4294366130 |

阶段墙钟测量取 `*.events` 的开始和结束时间戳，总计自第一个阶段开始到投影结束，不含容器启动及外部比较器。`*.cpu` 在后续五轮 Analyzer 进行时开始以三秒间隔读取进程 stat 和 io。仅对有完整投影采样的轮次报告投影首尾样本之间的 CPU 与写入差值，wchar 含 SQLite 和临时输出，并非物理磁盘写入或 JSON 最终大小。VSZ 采样可能错过 RSS 达到高水位的时刻。

| 轮次 | 工作区 | 规则 | 前端解析 | 归一化 | 分析 | 检测 | 分类 | 评定 | 最终缓存命中 / 未命中 / 淘汰 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| baseline | 0.32 | 0.40 | 676.90 | 514.90 | 1284.74 | 245.37 | 42.27 | 32.38 | 26739426 / 4843199 / 4839173 |
| pair1a | 0.43 | 0.39 | 869.62 | 503.44 | 1439.62 | 223.84 | 29.17 | 30.72 | 28010776 / 2839889 / 2789822 |
| pair1b | 0.75 | 0.54 | 1396.93 | 751.70 | 1507.75 | 269.15 | 37.68 | 24.71 | 26734545 / 4848080 / 4844052 |
| pair2a | 0.30 | 0.44 | 876.59 | 509.04 | 1486.37 | 217.23 | 37.24 | 33.86 | 26735422 / 4847203 / 4843177 |
| pair2b | 1.23 | 0.81 | 1188.37 | 749.56 | 1437.67 | 180.65 | 30.51 | 20.99 | 28009014 / 2842524 / 2793032 |
| pair3a | 0.48 | 0.46 | 880.08 | 518.57 | 1495.69 | 213.09 | 45.43 | 41.55 | 28011531 / 2839297 / 2789229 |
| pair3b | 0.34 | 0.70 | 1472.37 | 758.57 | 1587.61 | 221.74 | 33.03 | 23.16 | 26735453 / 4847172 / 4843140 |
| more1 | 1.04 | 0.79 | 1384.63 | 898.76 | 1488.57 | 185.18 | 29.85 | 20.89 | 28009118 / 2842436 / 2792903 |
| more3 | 1.50 | 1.22 | 1393.42 | 882.77 | 1410.44 | 179.04 | 30.18 | 20.64 | 28009131 / 2842432 / 2792904 |

- 同核配对按 pair1a → pair1b（3/2）、pair2a → pair2b（2/3）、pair3a → pair3b（3/2）。V2 三次投影中位 1,601.02 秒，范围 1,518.42–2,251.99 秒。配对 V3 中位 1,023.09 秒，范围 811.28–1,041.05 秒，下降 36.10%。总耗时中位从 5,597.40 降为 4,226.65 秒，下降 24.49%。baseline 是额外的原始 V2 校准轮，未纳入中位数。
- 两次初版 V3 在逐条诊断改动前已结束，额外启动 more1、more3 验证最终代码。按最终版三次（more1、pair2b、more3）单列，投影中位 870.59 秒，范围 811.28–883.29 秒，比上述 V2 中位下降 45.62%，达到 30%，未达到挑战值 50%。总耗时中位 4,795.40 秒，范围 4,428.66–4,899.76 秒，比上述 V2 中位下降 14.33%。这是不同核对上的补充对照，不宣称三对都是最终版本同核运行。峰值 RSS 最大 1066.8 MiB，低于 1,536 MiB。仍超过另一个 change 的全流程 1,800 秒目标，未调整平台超时。
- 临时盘事件中的最大记录 V2 为 18,497,744,917 字节，V3 为 14,498,537,493 字节。输入布局相同，前端解析与归一化在并行负载下显著波动，不能将其波动归因于协议。
- `gzip -n -c scan-result.json | wc -c` 分别为 629,566,478 和 96,637,849 字节，下降 84.65%。HTML 分别为 39,372,886 和 17,853,232 字节，日志均为 2,267,518 字节。逐轮以 `sha256sum scan*` 核验，同版本三份制品均逐字节稳定，跨版本按解引用后语义比较。V2 HTML 与日志 SHA-256 为 `fa2089569560be28e37e7bafa81ca59b1c1371f767f54936781b0094dd9de3be`、`a24d64708d1c2f77e451c49070eb9378c40b95178d53856ae67753b767c313ea`。V3 分别为 `3cbadd596f619a9adbf411396c8e0f660c8f5f478a6fdaa8d2624160b324b2b5`、`413f900c9d7549e9a29b8b7723ffa7062718a62ee4b080c3f278e59b384d62e6`。
- 首次在原 V2 环境调用比较器因缺少 V3 模块退出，见 `compare-first.log`。补齐比较器依赖后在同一输入上重跑，见 `compare-initial.log`、`compare-stream.log`。三对全量解引用比对均通过，见 `compare-1.log`、`compare-2.log`、`compare-3.log`，三份统计的 SHA-256 一致。所有轮次校验同版本制品哈希及输入范围。Kiri 的 `docker info` 返回 MemoryLimit=false、SwapLimit=false。全量分项只具备阶段墙钟与部分 CPU 数据，细分函数测量仅来自子集。**4.4 未通过完整门禁**，需要具备内存和 swap 控制的独立 Docker 环境复验，使用最终版做三对同核采集，补全逐阶段 CPU、窗口、查询、去重、编码及发布分项。


## Docker 单元测试与覆盖率

从工具目录使用 `docker compose -p kbv319 -f compose.test.yml build kb-scanner-test`，BUILDX_BUILDER 为 rvport-local-builder，RVPORT_KB_SCANNER_TEST_IMAGE 为 kbv319:unit-final。隔离容器使用 `--network none --cpus 2 --memory 3g --memory-swap 3g`。首轮诊断编码分支覆盖率不足，补充多组诊断排序和原字节对照后再次运行。最终测试源码已同步到该容器，生产模块清单与最终 Scanner 一致。

```sh
docker exec kbv3-unit-final taskset -c 4,5 python tests/run_container_tests.py
docker exec kbv3-unit-final sh -ec 'mkdir -p /tmp/cov3; for f in /tmp/*.coverage; do cp "$f" "/tmp/cov3/.coverage.$(basename "$f")"; done; export COVERAGE_FILE=/tmp/cov3/.coverage; python -m coverage combine /tmp/cov3'
docker exec kbv3-unit-final sh -ec 'export COVERAGE_FILE=/tmp/cov3/.coverage; taskset -c 4,5 python -m coverage run --branch -a --source=kb_scanner,scripts,tools -m unittest tests.unit.test_retained_tools tests.unit.test_retained_measurements tests.unit.test_branch_selection_scale tests.unit.test_exclusion_scale tests.unit.test_test_content_scale tests.test_knowledge_production_contracts; python -m coverage json -o /tmp/all-latest.json'
```

默认入口完整通过，包含原 V1/V2 合同、专项门禁、跨版本夹具和最后 338 项回归。补充工具集 25 项通过。`unit-final.log`、`all-latest.json`、`kb-performance-coverage.json`、`kb-scanner-schema-v2-projection-unit-coverage.json` 分别保留入口、合并及专项证据。覆盖率以未加载文件也纳入的自有运行代码计算，排除测试驱动、夹具、生成数据、依赖和虚拟环境。新增比较器另计。原有更严门禁保持不变。

| 范围 | 行 | 分支 |
|---|---:|---:|
| kb_scanner、scripts、tools 共 240 个文件 | 20277/20514 | 7898/8180 |
| kb_scanner 共 229 个文件 | 19672/19869 | 7737/7994 |
| adapters/cli、cli | 41/41、128/132 | 4/4、34/36 |
| core/context、core/results | 92/93、117/117 | 15/16、10/10 |
| discovery、source_manifest | 88/92、50/50 | 31/32、20/20 |
| analyzers/evidence_graph | 732/744 | 323/342 |
| projection/publisher、versioned | 65/67、17/17 | 23/24、6/6 |
| v2/pages、renderers | 92/93、80/80 | 45/46、36/36 |
| v3/canonical、dictionary、location | 41/41、71/71、73/73 | 26/26、34/34、24/24 |
| v3/projector | 119/122 | 30/32 |
| tests/performance/v3_compare | 177/179 | 96/98 |

空 __init__ 无可执行行或分支。投影单元门禁为 99.33% / 97.77%。小夹具复核 5 个发现、5 个位置、14 次步骤引用映射到 11 个定义，12 条关系、4 个断点。离线 V2 与缺省行为继续保留，V3 仅显式开启。

## 联合验收与清理

[后端验收记录](../../../../../../backend/openspec/changes/archive/2026-12-22-introduce-kb-scanner-schema-v3/verification.md)包含仓库根 Compose 参数、镜像校验、历史混排、对象回收、重复投递、受控执行器、数据库及报告测量。运行 `docker compose` 时指定独立项目 kbv319-stack，使用独立内部网络、卷和无宿主端口覆盖文件。新旧版真实小项目均为 70 条原始、60 条候选，V3 历史在回退后仍能按位置读取。首屏、下载与联调未要求前端修改。Scanner CLI 默认版本不变，部署切写由双读后端独立配置。恢复到 2.0 仅影响新任务。

本轮运行结束导出本地测量后，用 `docker stop` 和 `docker rm -v` 定向移除 kbv3-1219、kbv3-pair1a、kbv3-pair2a、kbv3-pair3a、kbv3-more1、kbv3-more3、单测及联合验收容器。只删除本轮 kbv319 临时镜像、专用网络、卷和离线轮包目录，保留原始运行镜像，不使用全局 prune。清理后按名称和标签核查，专用容器、镜像、网络和卷均无剩余。排除其他 change 的状态及用户部署。
