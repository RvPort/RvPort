# KB Schema V3 后端联合验收

> 后续[数据库发布复验](revalidation.md)已完成三对制品核对及用户确认的 V2 一次、V3 三次实际发布。下文保留前次验证范围及当时的缺口。

本轮在 `codex/optimize-kb-result-and-report-storage` 上执行，源码根为仓库内 `backend` 与 `tools/kb-scanner`。工具基准、输入摘要和语义核对见[工具验收记录](../../../../../tools/kb-scanner/openspec/changes/archive/2026-12-22-introduce-kb-scanner-schema-v3/verification.md)，前端参照[接口契约](frontend-contract.md)。下文 B 指后端本地 `.migration-reports/v3-1219/`，S 指工具同名目录。均为本机导出，原始输入、临时环境配置及凭据不提交。

## 部署和回退

1. 先在隔离库核验变更 0151，再部署可读两版的 API、Worker 和支持两版的 Scanner。混部期间新任务保持 2.0，确认旧 Worker 不再领取任务后才切写。不要把 V3 消息交给不识别它的旧二进制。
2. 对 API 和 Worker 同时注入 `RVPORT_KB_SCAN_SCHEMA_VERSION=3.0`，显式传递给容器。只改变之后新建任务的输入，已有任务、派生重试和幂等重放使用冻结值。旧数据的空版本沿用历史判定。不要改写原归档。
3. 回退时将两服务切回 `2.0` 并保留双读、字典表及固定源码。等已排队的 V3 工作自然完成，按记录版本读取、下载和生成评估，不降级数据库。缺省仍为 2.0。

## Docker 单测与门禁

下列构建从仓库根执行，独立测试网络 `kbv3-maven`。Maven 仓库来自本轮前置测试容器，只复用依赖，执行了 clean verify。测试镜像默认入口原样运行。

```powershell
$env:BUILDX_BUILDER='rvport-local-builder'
docker buildx build --load --target unit-test -t kbv319:gate -f backend/Dockerfile .
docker create --name kbv3-gate --network kbv3-maven --memory 6g --cpus 2 kbv319:gate
docker cp kbv3-bunit:/opt/maven-cache/repository/. - | docker cp - kbv3-gate:/opt/maven-cache/repository/
docker start -a kbv3-gate
Set-Location backend
docker cp src kbv3-bunit:/workspace/backend/
docker exec kbv3-bunit python3 src/main/resources/analysis/coverage_gate.py start --receipt /tmp/receipt9.json
docker exec kbv3-bunit mvn -B -s /opt/maven-cache/settings.xml '-Dmaven.repo.local=/opt/maven-cache/repository' clean verify
docker exec kbv3-bunit python3 src/main/resources/analysis/coverage_gate.py verify --receipt /tmp/receipt9.json
```

默认镜像及同源码显式门禁均通过。B 中 `unit-gate.log`、`verify9.log`、`surefire9/`、`jacoco9/`、`gate.json`。共 3,254 项，27 项条件跳过，失败及错误均为 0。移走实际 XML 后门禁失败，已恢复，见 `missing.log`。前期夹具枚举、模拟依赖、字节换行及新增异常分支覆盖不足均已修正后重跑。JaCoCo 以编译产物纳入未加载的业务类，排除生成的 jOOQ，保持原有包级门禁。

| 范围 | 行 % | 分支 % |
|---|---:|---:|
| 后端整体 | 96.46 | 91.57 |
| kb | 96.52 | 90.50 |
| kb.runtime | 98.24 | 90.71 |
| report.review | 93.94 | 90.47 |
| ai.enhancement | 98.38 | 92.06 |
| ai.migration | 94.09 | 90.15 |

独立 PostgreSQL 数据库 `kbv3tests` 使用本轮临时库的空结构。首次仅导入结构缺少 admin，补入该临时实例自行初始化的 users 后重跑。通过隔离网络、测试库连接变量及 `RVPORT_MIGRATION_TEST_ENABLED=true`、`RVPORT_KB_CANDIDATE_DB_TEST=true`、`RVPORT_REPORT_REVIEW_DB_TEST=true` 执行 `mvn -o -B -s /opt/maven-cache/settings.xml -Dmaven.repo.local=/opt/maven-cache/repository -Dtest=KbScanDatabaseTests,KbCandidateDatabaseTests,ReportQueryDatabaseTests,ReportReviewDatabaseTests test`。8/8 通过，包含旧结果、发布事务及回滚，见 B `db-gate2.log`。不把这 8 项算入默认覆盖率。

## 独立 Compose

从仓库根使用本次生成的临时环境文件、覆盖文件、内部网络、独立卷和测试账号，无宿主端口映射。构建时使用本地缓存的 Ubuntu 摘要和离线依赖目录，未向用户实例部署。首次启动缺少独立外部网络，创建该网络再完整启动。后续测试按场景只重建本轮 API/Worker，最终源码又做了完整构建与启动。以下为使用的命令，临时配置、离线目录和账号在验收后清理，复跑需独立创建。

```powershell
$out='tools/kb-scanner/.migration-reports/v3-1219'
$base='tools/kb-scanner/.migration-reports/kb-ix16'
$cs=@('compose','-p','kbv319-stack','--env-file',"$out/stack.env",'-f','docker-compose.yml','-f',"$out/isolated.yml",'-f',"$base/local-llvm.yml")
docker network create --internal kbv319-stack-infra
docker @cs build --builder rvport-local-builder --build-arg UBUNTU_IMAGE=ubuntu:noble@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391 --build-arg KB_SCANNER_PIP_INDEX_URL=file:///app/tools/kb-scanner/kbv319-wheelhouse
docker @cs up -d --wait --wait-timeout 420
docker @cs ps -a
docker exec kbv319-smoke python3 -u /tmp/business.py
```

S `final-check-build.log`、`up-gate.log` 等记录构建启动。API、前端、Redis、PostgreSQL、RabbitMQ、MinIO 健康，Worker 运行，执行器准备服务退出 0。Worker 内按相对路径排序的 Scanner Python 文件清单摘要与工具最终版一致，`0755404129e4bb370fec19f51488c3d9db78baab95630a538f900963548cb282`。

### 业务及故障演练

- V3 扫描 `c27ee654-648f-4ba2-a5ba-3a9fabad1ad5`，70 条原始、60 条候选、10 条排除，124 个步骤、200 条关系对应 460 次成员引用。普通报告 60 项。分别用 occurrenceId 和 stepId 定位到 src/f0.c 的 [3:1,4:1)，非法选择返回 400，不存在返回 404。JSON、HTML、日志下载分别 531631、80866、37014 字节，校验摘要。V2 扫描 `4621b3af-d45a-4fa4-93b6-c9d5e3e7e2a4` 同样 60 条候选，保留内嵌窗口，重启后 V3 按需读取。见 S `v3-business.log`、`business.log`。
- 空库初始化及混排重启通过。在专用克隆库 `kbv3upgrade` 内事务性还原旧视图及旧列结构，重放 0151，四个 V2 版本保持原空版本，11,432 行前后双向 EXCEPT ALL 均无差异，事务回滚，见 B `upgrade.log`。此为 SQL 结构演练，未运行旧平台二进制。
- 暂停本轮 Worker 后冻结 3.0 任务 `35bdfdbd-f427-4457-8f5a-94a441e7e09f`，API 和 Worker 同切 2.0。重启后该任务发布 3.0，新任务扫描 `a931cc7e-8177-415d-b4dc-3accbe9307db` 为 2.0，新报告仍为 60 项。见 S `queued3.log`、`new2.log`。向内部 RabbitMQ 的 rvport.tasks 重复发送同一已完成消息两次，两次日志均为 not claimable，只有一个 PUBLISHED 版本，重试计数及死信均为 0。
- 在本轮数据库用错误 attempt 调用 `KbDictionaryStorage.resolve`，STAGING 与 PUBLISHED 均抛 TaskAttemptLostException，版本行不变。独立 MinIO 中放入 19 字节孤立对象，停 MinIO 并插入待回收键。定时器保留请求并更新重试时间，恢复后队列清空，HEAD 返回 404。见 B `lease.log`、`lease2.log`。仅模拟对象删除故障，未故障注入真实服务。
- 测试 Worker 未挂宿主 Docker socket。通过临时中继记录工作区挂载，再用 `docker run --rm --network kbv319-stack-infra --security-opt no-new-privileges --cap-drop ALL --memory 2g --cpus 2 --pids-limit 256` 挂载本轮工作区，运行 `kbv319:executor`，返回真实退出码。Pi 连接本地可控 SSE 模型，运行 `validate_enhanced_result.py --input-only input/scan-result.json` 并生成预定测试结果。独立增强 `5e2e0754-418d-43ce-ab14-d59f58bccdcd` 70 条，增强报告 `aad1b639-e1a6-4d74-a679-72e1f4d280aa` 60 条。迁移 `9b036130-6997-4bb9-8e6c-374eeaa826f6` 写入受控注释，1 条完成、59 条待处理，生成 diff、源码及补丁系列。用项目头与工作区版本校验执行 hard 回滚至 agent-start，保持 BASELINE_PENDING。覆盖了输入格式、业务接入和回滚，未验证真实模型判断质量、完整输出技能校验或生产 Docker 调度通道。

## 规模与性能

### 独立 V2 回归

在专用 Worker 注入 `src/test/fixtures/kb_storage_fixture.py` 作为 Scanner 替身，使用 `src/test/fixtures/kb_storage_history.py` 驱动 API、真实 PostgreSQL 和对象存储。恢复真实命令再进行正常扫描。S 中 `scale-1361.log`、`scale-10000.log`、`scale-1.log`。

| 发现 / 位置 | 原始字节 | 批次 | 扫描至发布秒 | 列表毫秒 | 报告项 / 秒 |
|---|---:|---:|---:|---:|---:|
| 1,361 / 68,050 | 314,572,816 | 490 | 57.42 | 237 | 1,089 / 6.90 |
| 10,000 / 1,000,000 | 524,288,062 | 4,600 | 350.43 | 726 | 8,000 / 34.78 |
| 1 / 10,000 | 单发现 | 21 | 3.15 | 31 | 1 / 1.09 |

百万位置场景清单确认 14.05 秒。跨批字典、乱序、损坏引用、重复定义和边界见 KbV3ImportTests 及工具压力测试。

### vectorscan 全量制品

在测试容器用 surefire 类路径和 `taskset -c 4,5 java -Xms256m -Xmx1536m -cp "$cp" /tmp/bench/Run.java` 调用真实 KbResultStream、KbWriteBatch，按行计数的 sink 不写 SQL，消毒函数为恒等变换。首轮 V2 252.066 秒、V3 33.694 秒，进程高水位 385,980 / 384,656 KiB（同 JVM 先 3 后 2），见 B `parsebench.log`。两个版本均为 17,511 条发现、17,514 个位置及 1,452 组诊断。V2 为 230,498,954 条 VALUE、1,267,859 条 ENTITY、463,534 批。V3 为 5,736,316 条 VALUE、1,382,374 条 ENTITY、114,515 条定义、1,025,572 条成员、95,386 条检查、1,873 个文件、16,713 批，不含发现索引批次。

### 实际 V3 发布和报告

独立 Worker 使用 `-Xms512m -Xmx2048m` 和 JDBC `reWriteBatchedInserts=true`。专用项目使用相同源码，临时命令回放 Scanner 的三个真实制品，不含扫描器执行时间。首次客户端等待 60 秒超时，任务仍在执行，源码准备本身超过 76 秒。该次在 75% 调用 API 取消，未发布。取消后将额外的短暂存版本及文件模拟老化，超过 24 小时的版本和文件被自动回收，未到期的暂存仍不可见。暴露单组 424,275 个诊断引用，工具改为逐项写入，后端逐项解析，未扩大固定限制。

- 完整重放任务 `59922dd9-5ed9-41bd-a142-119516fc3705`，扫描 `52b2dbb0-7bee-48cc-a25f-6a2dcb67b63c`。耗时 988.319 秒，Worker 978.708 秒，16,748 批。采样 RSS 1,039,592 KiB，15 秒间隔的最大已用堆 406,547 KiB。输入摘要 `8be21b91178dea3fd86e0a6f0a5e828684254048a29c5304529a754daae85cf4`，源码清单摘要 `b72cfacd1555a843fae646f8636ba3be1ce1c157eb43c9edc267b14e90932c6e`。归档前重写后的 JSON 为 308,829,457 字节，压缩归档 96,460,158 字节。数据库总体由 1,472 增至 5,895 MB，含其他表及取消残留，非单个扫描净占用。见 S `import-pair3a.log`、`sampling-pair3a.log`。
- 发布前列表 200 / 0 条，直接访问 404。发布后候选 16,984 条、排除 276 条、提示 251 条。首 10 条 HTTP 四次分别 2075、1353、1571、1360 毫秒，单条证据页 62、27、23、30 毫秒。索引分页、步骤和对应值查询 EXPLAIN ANALYZE BUFFERS 为 1.726、0.175、0.159 毫秒，见 B `plans.log`。SQL 局部用时与完整 HTTP 耗时分开。
- 每项重复携带约 271 KB 的覆盖清单导致首次 readiness 61.39 秒，初次慢报告中断后未产生半成品。来源快照保留一次完整清单，各项保留清单摘要与对应文件信息。首次 readiness 5.45 秒，普通报告 `8a4892f4-e46b-428a-ae66-30782105019b` 87.12 秒。已有报告时，按稳定身份索引继承并保留歧义判定，readiness 144.11 → 6.13 秒。利用主外键约束核对数量后，复核列表首屏 65.04 → 1.06 秒。缺少重生成令牌返回 409，携带正确令牌后重生成 `25700d70-a74d-4488-802f-78685d2067f0` 109.97 秒，16,984 项，源码文件页 0.23 秒。见 S `vsreport2.log` 至 `vsreport5.log`。以上业务测量为单次实测，受并行负载及缓存影响。

### 独立进程重复测量与限制

在相同输入摘要的副本上，按 3/2、2/3、3/2 使用独立 JVM，`taskset -c 14,15 java -Xms256m -Xmx1536m -cp "/tmp/bench:$cp" Run` 分别传入 3.0 或 2.0。每次读取前核实原始 SHA-256，读取后校验发现、位置、诊断数量，堆每 100 毫秒采样。B `parse-replay.log` 记录计数 sink 的重复测量。每版三次的各类行数及批次数一致。

| 格式 | 秒，三轮 | 中位秒 | 峰值堆范围 MiB | 进程 RSS 高水位范围 KiB |
|---|---|---:|---:|---:|
| V2 | 174.51、156.08、170.80 | 170.80 | 189.43–219.46 | 319076–373412 |
| V3 | 20.19、15.18、15.43 | 15.43 | 188.42–217.94 | 326304–387200 |

- 在只读 JDBC 连接上，按 ordinal 每次 128 项，从已发布的完整 V3 版本逐项调用 `KbEvidenceReader.reconstruct`、比对原 scanner ID，用 `KbSkillWriter` 和同一固定源码输出 V2 发现数组。`taskset -c 4,5 java -Xms128m -Xmx1536m -cp "/tmp:$cp" Adapter`。17,511 项全部成功。单独数组 4,186,137,586 字节，1,624.67 秒，退出前采样进程 CPU 约 1,394.66 秒，VmHWM 241,540 KiB。见 B `adapter.log`、`adapter-cpu.txt`。这部分不含技能顶层元数据、预检、模型或推理。V3 永久归档节省不等于旧技能工作区节省，不能承诺多 GB 输入通过技能预检。真实技能入口验证使用上述小型受控项目。
- 约 4.27 GB 的原始 V2 若实写将产生 2.30 亿余 VALUE 行。这份输入只跑了完整解析、分批和计数。真实数据库执行的是 300/500 MiB V2 回归及一份完整 V3 重放。**未完成每一对全量制品的实际双版数据库发布和资源对照**，不能将解析加速当成端到端加速。Kiri 也未暴露可用 cgroup 内存控制器，工具独立门禁见工具报告。两端 4.4 留待复验。
- 最后一次切回 V2 后重查历史 V3，步骤与位置可读，下载三份文件哈希仍一致，大扫描候选列表及证据页仍为 200。S `final-status.log`、`final-log-counts.txt` 记录健康及日志检查。PostgreSQL 记录包含约束拒绝、锁超时、临时库建表阶段的缺表及 autovacuum 取消，最后的约束与锁异常与独立数据库用例时段吻合，复测业务时未持续发生。没有据此宣称所有历史日志均无错误。
- 本轮使用 `docker @cs down -v --timeout 15` 清理独立项目、删除专用网络、测试容器及 kbv319 标签镜像，移除临时离线轮包、环境文件和执行器输出。未使用全局 prune。保留本地测量报告和既有用户资源。仅有后端及 KB Scanner 的变更，未操作其他 OpenSpec 验收状态。
