# V2 报告投影 P0 与 P1

## 方案与边界

本轮限定第 21 节。保留 V2 自包含证据、字段、顺序、稳定 ID、引用校验、临时分块及原子发布。未改 V1、后端接口、SQLite 主库默认 8 MiB 或生产超时。未采用跨发现引用表，预期输出体积不变。

- P0 在每份报告的加权 LRU 中按节点和方向缓存原始邻接行，保留数据库行序。每次查询重放分支锚点、宏调用、配置以及路径预算。每桶受 512 条、1 MiB 和缓存容量的 1/32 共同限制，过大或压力状态回退到原 SQL。空桶也可复用。
- P0 释放批次时保留受统一预算约束的源码窗口与无可变扩展的基础步骤。每批首次访问文件重读内容并核对摘要。只按同一冻结对象复用序列化字节，同时保留强引用并计费，避免对象地址复用。路径相关的 incoming 扩展逐条生成。
- P1 直接查询 Analyzer 封存的物理实体表和证据位置索引。关系流按 ID 排序，最多 256 条或 512 KiB 一批，受原批量预算限制，超大单行独立处理。增量表优先，校验实体和关系正文摘要，保留 factId 回退和未定位端点。仍需构建面向报告的专用邻接，因为反向守卫边、中间证据、宏和分支筛选与原图不同。
- P1 复用已通过验证的冻结 Source，跳过没有扩展字段的固定 Source 子树遍历。每条发现仍检查来源引用、主路径、顺序、断点、扩展命名空间和唯一性。默认配置跳过无意义的配置过滤，只有映射为 defines 的候选才查原始关系是否为函数属性所有者。

## 39 文件剖析

使用 vectorscan 的同一 39 文件清单、规则和参数，692 条发现。每组独立进程，新临时库。使用相同调用计时与抽样方式，各执行一次。耗时为秒，子调用已包含在外层时间里。测量存在运行负载和采样开销，单轮只用于定位。

| 项目 | 前版 | P0 | P0 + P1 |
|---|---:|---:|---:|
| 投影总计 | 90.95 | 57.66 | 30.93 |
| 建立证据链索引 | 10.63 | 12.18 | 8.25 |
| 查询证据链 | 45.84 | 23.76 | 9.80 |
| 构造证据步骤 | 6.80 | 1.57 | 1.44 |
| 校验发现引用 | 1.60 | 1.80 | 0.40 |
| 序列化及临时写入 | 12.50 | 4.32 | 4.01 |
| 发布制品 | 1.03 | 1.07 | 1.18 |
| 进程峰值 RSS（MiB） | 370.15 | 368.16 | 362.82 |

两次修改后三份制品均与原版 SHA-256 一致，JSON 仍为 399,532,063 字节。P0 的索引和引用校验单项耗时曾上升，P1 已降低两项耗时。前版 `projection-profile-1218/profile.json`、本轮 `projection-2118/pzero.json` 与 `projection-2118/pone.json` 留存于工具根的 `.migration-reports/`。剖析器统计的是邻接接口调用，命中缓存后不能将该计数当作 SQL 执行次数。

## 单测和门禁

测试独立容器以 2 CPU、3 GiB、无网络执行。初次可达性专项未纳入新增缓存单测，source_chain.py 分支 83.33%。补齐清单后重新构建并执行完整默认入口，专项分支为 95.65%。主门禁 1,278 项，V2 投影专项 282 项，末组 338 项，均通过。套件有交集，不合计用例数。

```powershell
$env:BUILDX_BUILDER='rvport-local-builder'
$env:RVPORT_KB_SCANNER_TEST_IMAGE='kb2118:unit'
docker compose -p kb2118 -f compose.test.yml build kb-scanner-test
docker run -d --name kb-unit-2118 --network none --cpus 2 --memory 3g --memory-swap 3g --entrypoint sleep kb2118:unit infinity
docker exec kb-unit-2118 sh -ec 'taskset -c 4,5 python tests/run_container_tests.py --projection-reachability-unit'
docker exec kb-unit-2118 sh -ec 'taskset -c 4,5 python tests/run_container_tests.py'
```

覆盖率取 `.migration-reports/projection-2118/coverage/summary.json` 和 `coverage.json`。包含 kb_scanner、scripts、tools 下 234 个自有可执行文件及未加载模块。测试代码另测，第三方依赖、非执行规则数据和归档不纳入源码覆盖率。单测输出见 `unit-final.log`。

| 范围 | 行 % | 分支 % |
|---|---:|---:|
| 整体 | 98.07 | 95.65 |
| memo.py | 100.00 | 100.00 |
| source_chain.py | 99.64 | 97.10 |
| endpoints.py | 100.00 | 96.43 |
| chain.py | 98.68 | 96.88 |
| pages.py | 98.92 | 97.83 |
| context.py | 100.00 | 100.00 |
| validation.py | 98.39 | 96.51 |

## 独立 Compose

从仓库根执行。下列为本轮命令记录，专用凭据与构建依赖副本只在验收时存在。隔离覆盖文件移除宿主机端口映射，使用独立网络、卷和账号。未复用现有部署的服务或数据。

```powershell
$out='tools/kb-scanner/.migration-reports/projection-2118'
$base='tools/kb-scanner/.migration-reports/kb-ix16'
$cs=@('compose','-p','kb2118-stack','--env-file',"$out/stack.env",'-f','docker-compose.yml','-f',"$out/isolated.yml",'-f',"$base/local-llvm.yml")
docker @cs build --builder rvport-local-builder --build-arg UBUNTU_IMAGE=ubuntu:noble@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391 --build-arg KB_SCANNER_PIP_INDEX_URL=file:///app/tools/kb-scanner/kb2118-wheelhouse
docker @cs up -d --wait --wait-timeout 420
docker exec kb2118-smoke python -u /tmp/business.py
docker @cs down -v --timeout 15
```

一次启动后前端、后端、PostgreSQL、Redis、MinIO、RabbitMQ 健康，Worker 运行，AI 执行器退出码 0。首次建库日志中有建表前查询 `databasechangeloglock` 的错误，后续 150 条变更已执行，迁移锁已释放。Worker 的 223 个扫描器文件与最终清单一致。隔离小项目导入后执行扫描，latest 与分页正常，70 条原始发现排除 10 条，60 条候选进入普通评估，复核页 60 条，并核对 overview。见 `compose-build.log`、`compose-up.log`、`health.txt`、`compose.log`、`db-check.log` 和 `business.log`。

## vectorscan 全量同条件复核

固定 2,279 个文件的输入清单和知识库摘要。按 7.5 的参数实际纳入 1,873 个文件，含 simde/test。两版均有 3,047,114 条证据、1,309,254 个实体、1,700,601 条关系、50,474 条证明路径、426,879 条 Analyzer 诊断和 17,511 条发现。分析仍有 partial，报告投影完成。JSON 大小 4,268,035,877 字节。按阶段事件统计，整次时间取第一阶段开始至最后阶段结束，包括阶段间隔。峰值为单进程 ru_maxrss。

| 指标 | 优化前同布局复测 | P0 + P1 |
|---|---:|---:|
| 前端源码解析（秒） | 646.85 | 823.27 |
| 归一化（秒） | 386.31 | 426.08 |
| Analyzer（秒） | 765.65 | 799.67 |
| 报告投影（秒） | 1665.03 | 1347.31 |
| 全流程（秒） | 3639.45 | 3582.48 |
| 峰值 RSS（MiB） | 1334.29 | 1266.73 |

同一隔离容器先跑优化版，再用前版清单校验过的 221 个文件复测对照组。优化版 223 个文件。前版在源码解析期间补齐包旁同一份规则，并在 Analyzer 开始前核验。原始三制品 SHA-256 均一致。投影耗时减少 317.72 秒（19.08%），全流程减少 56.97 秒。两次为不同时间的单轮测量，前面未改动的阶段也存在波动，不外推固定加速比。RSS 低于 1,536 MiB。未达到 1,800 秒，且当前引擎未返回可核验的 cgroup 读数，不能替代 7.5 和 7.7。

此前第 17 至 20 节的 2,007.73 秒投影来自另一种目录布局。显式 --rules 指向同一知识库，但 known_headers.architecture_headers 按 Python 包旁的 rulesets 目录加载。历史独立副本只识别 1 个头，完整布局识别 146 个。历史结果多出 simde/simde/simde-features.h 第 309 至 335 行的 10 个未解析头诊断，计数从 92 增至 102。以同一前端重新生成这 10 个证据 ID，仅在内存中补入该组引用和计数，可复原旧 JSON 摘要。HTML 和日志只差该计数。未改历史文件或黄金摘要。比较采用上表两次同布局运行的原始文件，不把历史计时作为本轮同条件基准。规则查找方式保持原状。

工具根下的原始记录位于 `.migration-reports/projection-2118/`。参见 `control.events`、`full.events`、`control.sha`、`full.sha`、`verify.log` 和 `header-check.log`。Docker 启动限制为 --network none --cpus 2 --memory 2g --memory-swap 2g，进程地址空间限制为 2 GiB。以下为两次容器内调用，前版工作目录 /before，优化版 /exp。输入和规则为隔离副本。临时容器、卷、网络和本轮镜像已清理。

```sh
cd /exp
export PYTHONHASHSEED=0 KB_SCANNER_MEMORY_LIMIT_MIB=2048 MALLOC_ARENA_MAX=2
PYTHONPATH=/exp taskset -c 2,3 prlimit --as=2147483648:2147483648 /opt/kb-scanner-venv/bin/python -u -m tests.performance.bounded_child scan --input /tmp/vs --rules /exp/rulesets/riscv-porting --language c,cpp,rust,go,java,python,asm --exclude "" --exclude-path build --exclude-path node_modules --exclude-path .git --exclude-path target --exclude-path __pycache__ --exclude-path third_party/simd --exclude-path vendor/x86 --source-arch x86 --target-arch riscv64 --output /tmp/full >/tmp/full.events 2>/tmp/full.err
cd /before
PYTHONPATH=/before:/exp taskset -c 2,3 prlimit --as=2147483648:2147483648 /opt/kb-scanner-venv/bin/python -u -m tests.performance.bounded_child scan --input /tmp/vs --rules /exp/rulesets/riscv-porting --language c,cpp,rust,go,java,python,asm --exclude "" --exclude-path build --exclude-path node_modules --exclude-path .git --exclude-path target --exclude-path __pycache__ --exclude-path third_party/simd --exclude-path vendor/x86 --source-arch x86 --target-arch riscv64 --output /tmp/control >/tmp/control.events 2>/tmp/control.err
```
