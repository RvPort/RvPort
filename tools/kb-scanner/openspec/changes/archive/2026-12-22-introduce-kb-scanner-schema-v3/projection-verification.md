# 报告投影 P0–P2 验收记录

本轮仅修改 KB Scanner。原有 [硬限制对照](revalidation.md) 保留。新记录相对工具根目录位于本地 `.migration-reports/v3-p012-21/`，不提交源码副本、运行日志和凭据。测量方法见 [设计](design.md)。

## 测量口径

- 用 `tests/performance/projection_probe.py` 在隔离子进程 `report_projector.start` 安装诊断。墙钟使用单调时钟，CPU 为进程时钟，游标只计取下一项。嵌套项不相加。批次和阶段边界读取进程 I/O，rchar/wchar 为逻辑字节，read_bytes/write_bytes 为实际 I/O 计数，文件缓存、并发、调度都可能影响结果。
- R 按封存视图的唯一原始行计数。E、T、U 用分批写入的磁盘表去重，T 在作用域过滤前计数，U 取最终链边的关系来源。诊断会额外回放邻接、校验按需路径的可用关系、记录端点与执行计划。这部分开销只在诊断轮计入。正式配对只保留双方相同的阶段和函数计时，不启用触达统计。
- 选取 vectorscan 的 `src/*.c` 子集，探针开启与关闭的 JSON、HTML、日志逐字节相同。11 个发现，R/E/T/U 为 1,519 / 1,481 / 94 / 10。单轮投影 1.15 / 0.34 秒，含冷启动和额外测量，不据此推算全量开销。原始记录见 `probe.events`、`plain.events` 和 `probe.json`。
- 用输入、规则、Python 模块摘要及请求版本、已确认的制品摘要复算历史六次事件。V2 为 1a/2b/3a，V3 为 1b/2a/3b。Analyzer 中位数 2,710.64 / 2,700.61 秒，投影 3,147.56 / 2,577.66 秒，证据链 1,046.29 / 489.07 秒，内含查询 613.67 / 399.00 秒。见 `history.txt`。历史记录只用于解释变化，不进入新版门禁。

## 物理读取、写入和策略实验

- SQLite 8 MiB 页缓存，10 万行带 1,900 字节正文的表，固定随机种子采样 25,000 个键。原表回查耗时 0.804 秒，逻辑读 164,883,200 字节。窄表构建和读取分别为 0.568、0.551 秒，查询逻辑读 104,327,945 字节。覆盖索引构建和读取分别为 0.487、0.330 秒，查询逻辑读 4,430,601 字节，查询计划确认为覆盖扫描。三者命中 12,501 行。一次小批查询难以摊薄建索引的成本。全量路径顺序读取最终视图，实体与位置映射只保存已定位绑定，按关系 ID 与同关系内行序恢复访问顺序。原始记录见 `sqlite.log`。
- 同一数据集逐条写弧和批写含双向索引分别为 1.077 和 0.915 秒。整数映射首次实验缺列亲和性导致联表读取 230.98 秒。补齐显式类型再比较，文本批写建表与查询分别为 1.455 和 0.560 秒，整数方案为 2.690 和 0.802 秒。两者查询摘要一致。整数映射将数据库从 36,536,320 字节缩至 19,828,736 字节，增加了建表与反查开销，因此继续使用原始 ID。见 `typed.log`。
- 固定 5,000 条关系，单次低触达、密集访问和扇出 5,000 三种图。全量与按需含准备时间分别为 0.323 / 0.252、1.879 / 2.987、0.359 / 0.627 秒。各对遍历计数和查询摘要相同，见 `synthetic.log`。调用者可通过进程内 `demand.STRATEGY` 强制对照，CLI 和协议不增加字段。
- 单集合 100 万个成员，20 个唯一值与 100 万个唯一值的编码均为 69,000,001 字节。512 MiB 预算下耗时 6.53 / 72.92 秒，2,048 MiB 下为 6.66 / 77.43 秒。同一压力进程累计峰值 RSS 113,000 KiB，临时目录末次采样 167,817,216 字节。见 `stress.log`。这是合成引用编码实验。单发现大扇出、缓存淘汰、非法摘要、中断、空间不足、回滚和代次切换另有隔离单测。

## 测试与覆盖率

从工具目录构建并启动隔离容器。首轮测试发现原有模拟存储未提供批次预算，已更新测试替身并同时断言一次批次计费和实际入库四条弧。最终默认入口 19 组共 8,631 次测试执行通过，计数含不同门禁的重复测试。合并覆盖率时另跑 51 项测试通过。

```powershell
$env:BUILDX_BUILDER='rvport-local-builder'
$env:RVPORT_KB_SCANNER_TEST_IMAGE='kp21:unit'
docker compose -p kp21unit -f compose.test.yml build kb-scanner-test
docker run -d --name kp21-final --network none --cpus 2 --memory 3g --memory-swap 3g --entrypoint sleep kp21:unit infinity
docker exec kp21-final taskset -c 4,5 python tests/run_container_tests.py
docker exec kp21-final sh -ec 'mkdir -p /tmp/cov21; for f in /tmp/*.coverage; do cp "$f" "/tmp/cov21/.coverage.$(basename "$f")"; done; export COVERAGE_FILE=/tmp/cov21/.coverage; python -m coverage combine /tmp/cov21; taskset -c 4,5 python -m coverage run --branch -a --source=kb_scanner,scripts,tools,tests.performance.projection_probe,tests.performance.v3_compare -m unittest tests.unit.test_retained_tools tests.unit.test_retained_measurements tests.unit.test_branch_selection_scale tests.unit.test_exclusion_scale tests.unit.test_test_content_scale tests.test_knowledge_production_contracts tests.unit.schema_v2_projection.test_projection_paths tests.unit.test_schema_v3 tests.unit.test_v3_compare; python -m coverage json -o /tmp/all-latest.json'
```

整体覆盖 `kb_scanner`、`scripts`、`tools` 下自有 Python 源码，包含未加载文件。开发依赖、外部工具链、规则数据及测试夹具不属于产品源码。测试测量器另列。记录见 `unit.log`、`coverage.log`、`coverage.json`、`projection.json`、`counts.txt`。

| 范围 | 行 | 分支 |
|---|---:|---:|
| 整体 | 20,477/20,718 (98.84%) | 7,971/8,258 (96.52%) |
| bindings | 77/78 (98.72%) | 24/26 (92.31%) |
| endpoints | 79/80 (98.75%) | 37/40 (92.50%) |
| source_chain | 314/316 (99.37%) | 150/154 (97.40%) |
| demand | 65/66 (98.48%) | 23/24 (95.83%) |
| memo | 28/28 | 8/8 |
| chain | 225/228 | 93/96 |
| projection_probe | 224/225 (99.56%) | 57/62 (91.94%) |
| v3_compare | 177/179 | 96/98 |

## 根目录独立 Compose

在仓库根目录指定独立项目、临时凭据、专用镜像、无宿主端口、无 Docker socket、专用卷及内部网络。首次构建 LLVM 归档下载不完整，隔离覆盖文件将 backend 与 ai-executor 的 UBUNTU_IMAGE 固定为 `ubuntu:noble@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391`，复用未改变的依赖层并构建本次源码。首次启动缺外部网络，补建独立网络后一次启动全部默认服务。以下是有效命令，临时凭据文件在清理时删除。

```powershell
$o='tools/kb-scanner/.migration-reports/v3-p012-21'
$cs=@('compose','-p','kp21stack','--env-file',"$o/local.env",'-f','docker-compose.yml','-f',"$o/isolated.yml",'-f',"$o/base.yml")
docker @cs build
docker network create --internal kp21stack-infra
docker @cs up -d --wait --wait-timeout 360
docker @cs ps -a
docker exec kp21-client python /tmp/kb_storage_history.py
docker @cs -f tools/kb-scanner/.migration-reports/v3-1219/selection.yml up -d --no-deps --wait backend backend-worker
docker exec kp21-client python /tmp/kb_storage_history.py
```

客户端仅连专用网络，使用仓库现有 HTTP 夹具。六个有健康检查的服务均 healthy，Worker 正常运行，执行器自检退出 0。Worker 内模块清单摘要 `71c013d0f99aad0b7886372dbe4257656e0f4f20531e7f53a405a4ed18dec40d` 与测试源码一致。日志检索 Exception、ERROR、panic、FATAL 均为零。V3 和切回 V2 后各完成一次真实扫描、分页、普通报告、复核、两次确认与下载。各 4 个候选，数据库两版本各一份。切换后重读原 V3，列表总数和报告下载 SHA-256 不变。见 `compose-build.log`、`compose-up.log`、`health.log`、`schema.txt`、`v3-smoke.log`、`v2-smoke.log`、`mixed.txt`。验收栈、客户容器、卷、网络及专用应用镜像已清理。

## 全量诊断

测试容器运行前校验 2,279 个输入文件及规则的 SHA-256 清单，指定固定输入目录和 `PYTHONHASHSEED=0`、`MALLOC_ARENA_MAX=2`。运行时来自 `9b14daf39407` 的 Python 环境，在 `/exp` 放入各轮实测工作树的模块和测试，非镜像预装的旧代码。诊断与正式轮均记录制品版本及三制品 SHA-256。旧版仅新增一次全量诊断。脚本在测试进程内复用 `tests.performance.bounded_child`，仅在投影入口挂接计时。全量指清单中的全部文件，沿用固定排除参数，未缩减分析范围。

| V3 诊断轮次 | 原版 1c | P0 2c | P1 3c |
|---|---:|---:|---:|
| 投影前总墙钟 s | 6,452.86 | 6,281.97 | 6,381.41 |
| 首发现 s | 2,402.20 | 2,228.11 | 803.78 |
| SourceChainIndex 墙钟 / CPU s | 1,914.45 / 820.3 | 1,655.66 / 622.1 | 328.61 / 312.3 |
| 初始化逻辑读 / 物理读 GiB | 92.55 / 23.15 | 63.66 / 21.42 | 38.50 / 5.88 |
| 批查端点 s | 1,168.33 | 921.65 | 16.48，另建映射 89.98 |
| src / dst 索引 s | 6.87 / 6.96 | 6.55 / 6.43 | 4.27 / 2.53 |
| 投影含诊断 s | 5,259.61 | 4,993.01 | 3,359.39 |
| 其中触达回放 s | 1,640.58 | 1,589.32 | 1,477.68 |
| 投影实际读 GiB | 40.32 | 41.50 | 20.48 |
| 进程峰值 RSS MiB | 1,084.26 | 1,095.79 | 1,099.83 |
| 发布时临时目录字节 | 14,850,979,037 | 14,752,261,341 | 15,275,947,205 |

三次上游均完成 1,873 个文件、1,309,254 个实体、1,700,601 条关系和 50,474 条证明路径。未将准备成本移入 Analyzer。每批去重后原版请求 2,940,923 个端点，全局唯一 1,146,635 个，跨批重复 61.01%。P0 缓存后仍需补查 1,610,229 个，省去 1,330,694 个。两轮都发起 6,643 批，P0 缩小了批内补查规模，但仍随机回表。P1 端点窄表补查 6,458 批，执行计划从 `USING INDEX ids_1` 改为 `USING COVERING INDEX binding_…_locations`。全量转换 1,664,880 条弧，6,504 次批写，批写调用累计 9.20 秒。原始计时与计划见各轮 `.audit.json`，查询与链、构图与写入都有包含关系。统计回放、全局端点去重会增加实际 I/O，不能从总数简单相减得出正式耗时。

三轮 R/E/T/U 分别为 1,700,601 / 1,623,703 / 321,990 / 49,754。过滤前访问 51,214,527 次，最终采用 246,780 次，T/R 18.93%，T∩E/E 19.83%，U/R 2.93%。投影类型候选 1,652,703 条，宏作用域 19,931 条。合成边另计 9,249 次。诊断输出不写进制品。三轮 JSON、HTML 和日志均与历史 V3 的三个 SHA-256 逐项一致。

## 同一候选版本的三对正式复验

以工具根目录 `tests/performance/bounded_child.py` 的阶段事件为准。正式轮仅对 source、query、chains、publish、dedup、jcs 和 dumps 记录调用次数、单调墙钟与 CPU。每轮由独立容器复核源码清单和规则清单，密封后摘要分别为 `36208daa7e46f22699e77322dc761b29535e5f1439908ac836e2105b72e66721`、`cd5e26c87c14ce0c3085781b3b5311471ca3d85d5cf824223ed67ac2b40e713d`，六份 Python 源码清单与前述 Worker 摘要相同。运行参数如下，V2 将版本替换为 2.0。每对轮次绑定同一组核心，分别为 0,1、8,9 和 12,13。

```sh
PYTHONPATH=/exp PYTHONHASHSEED=0 MALLOC_ARENA_MAX=2 KB_SCANNER_MEMORY_LIMIT_MIB=2048 taskset -c 0,1 prlimit --as=2147483648:2147483648 /opt/kb-scanner-venv/bin/python -u /exp/probe.py scan --schema-version 3.0 --input /tmp/vs --rules /exp/rulesets/riscv-porting --language c,cpp,rust,go,java,python,asm --exclude "" --exclude-path build --exclude-path node_modules --exclude-path .git --exclude-path target --exclude-path __pycache__ --exclude-path third_party/simd --exclude-path vendor/x86 --source-arch x86 --target-arch riscv64 --output /tmp/result
docker exec kp21-final taskset -c 4,5 prlimit --as=2147483648:2147483648 python -m tests.performance.v3_compare /tmp/pairs/1a/scan-result.json /tmp/pairs/1b/scan-result.json
```

Kiri 的 Docker 接口没有报告可用内存控制器。独立容器使用 `--network none --cpus 2 --memory 2g --memory-swap 2g`。核实容器 PID 与完整 ID 匹配后，将本次子进程放入独立的 v1 CPU 和内存控制组，随后才启动扫描。实测 CPU 配额 200,000/100,000，memory 与 memsw 限值均 2,147,483,648 字节，swappiness 0，进程地址空间软硬限制均为 2 GiB，SQLite 默认页缓存 8 MiB。控制器含页缓存，memory 最大计数高出配置 4 KiB，memsw 最大计数高出 132 KiB，六轮 oom_kill 均为 0。该计数与单进程 RSS 不同。保留每轮 `.cgroup`、`.max`、`.source`、`.events`、`.exit`、`.sha`、每对 `.compare`、`.gzip` 和汇总 `score.txt`。

| 轮次 | 协议 | 总墙钟 s | 投影墙钟 s | 投影 CPU s | 投影物理读 GiB | 峰值 RSS MiB |
|---|---|---:|---:|---:|---:|---:|
| 1a | V2 | 8,788.51 | 2,466.72 | 1,886.89 | 30.77 | 1,291.89 |
| 1b | V3 | 6,394.95 | 1,199.74 | 761.07 | 22.76 | 1,092.81 |
| 2a | V3 | 7,585.38 | 1,487.61 | 1,037.14 | 18.97 | 1,086.93 |
| 2b | V2 | 6,766.50 | 1,744.93 | 1,310.88 | 30.21 | 1,291.89 |
| 3a | V2 | 8,588.22 | 2,489.47 | 1,903.96 | 30.84 | 1,289.54 |
| 3b | V3 | 6,111.29 | 1,113.34 | 748.41 | 20.36 | 1,098.53 |

按协议取三次中位数，投影 2,466.72 → 1,199.74 秒，降低 51.36%。投影 CPU 1,886.89 → 761.07 秒，物理读 30.77 → 20.36 GiB。查询 677.04 → 319.41 秒，源码定位 377.90 → 22.24 秒，发布 89.55 → 9.51 秒。相对历史同协议投影中位数，V2 缩短 680.84 秒，V3 缩短 1,377.92 秒。全流程 8,588.22 → 6,394.95 秒，降低 25.54%。三对共用一台宿主机，a 批与更多诊断进程同时运行，负载差异使第 2 对 V3 总耗时高于 V2。按同批次内协议中位数复算，a 批投影降低约 39.97%，b 批降低约 33.72%。单批每种协议只有一或两次样本，不能将 51.36% 视为任意环境的稳定收益。

V2 JSON 4,268,035,877 字节，V3 为 308,829,458 字节，下降 92.76%。gzip -n -6 后分别为 629,566,478 / 96,637,849 字节。三对分别逐项解引用零差异，均为 17,511 个发现、17,514 个位置、804,236 个步骤、221,336 条链边、41,832 个断点。V3 使用 1,873 个文件、52,890 个唯一步骤和 61,625 条唯一边。每种协议的 JSON、HTML、日志均逐字节稳定，且与同协议历史摘要相符。`tests.performance.v3_compare.evaluate` 的体积、总耗时、投影和 RSS 门禁通过。**全流程仍超过单独的 1,800 秒目标**，该项属于有界流水线的后续工作，未更改其任务或门槛。

## P2 选择结论

**默认使用 P1 全量路径。** P2 可在独立进程将 `kb_scanner.projection.v2.demand.STRATEGY` 设为 `"demand"` 后执行同一协议。选路只检查当前封存视图和双向索引。缺少索引或分布未知时使用全量。选路后遇到数据损坏、预算硬失败、磁盘故障或取消，均按原协议失败，不跨版本重试和混合发布。

- 各阶段诊断使用当时的实现，保留独立模块摘要。P1 强制全量 3c 和 P2 强制按需 2d 的全流程为 9,739.65 / 17,378.47 秒，含诊断的投影为 3,359.39 / 11,055.74 秒。2d 峰值 RSS 1,076.50 MiB，投影实际读 25.15 GiB，临时目录末次采样 14,827,136,221 字节。四轮诊断 R/E/T/U、访问与采用次数完全相同。通过 `cmp` 核对四份诊断与正式 V3 三制品字节相同，故相同的逐项解引用结论也适用于诊断结果。见 `identity.txt`。
- 2d 中窄映射查回 46,696,491 次，累计 4,112.59 秒。预扫的 E 校验额外消耗 361.65 秒，带有邻接读取的诊断回放累计 5,962.84 秒。诊断会提前读取邻接并对超大桶再流式查回，计时与映射成本部分重合，两个策略的探针开销也不同，不能把墙钟差直接当成无探针的减速倍数。中间锚点、同证据多个实体、覆盖冲突和宏作用域都需要保留，按需查询的重复成本无法只用 T/R 预测。
- 最终代码另用双路径 CLI 加 V2 解引用对照。9 个真实 C 文件触达 94/1,519，密集样本 91/92，525 个共享宏调用的样本 2,434/5,257。全量 / 按需端到端用时分别为 4.09 / 3.78、1.99 / 1.99、8.47 / 7.25 秒，分别核对 11、271、1,052 个发现。每组同版三制品、触达统计一致，跨版本逐项比对通过，见 `low.log`、`matrix.log`。结合 5,000 条固定图及真实 vectorscan，当前没有足够稳定且可在建图前识别的按需获益区间。
- 三对正式轮全部使用最终工作树和同一默认策略。后续若再优化，优先考虑对超大邻接桶建立可复用的磁盘候选页，并单独比较不启用触达回放时的端到端收益。本轮未增加此类存储或更改页缓存配置。
