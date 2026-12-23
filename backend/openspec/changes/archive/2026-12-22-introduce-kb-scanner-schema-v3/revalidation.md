# vectorscan 数据库发布对照（2026-12-21）

本轮补验后端 4.4，沿用[前次联合验收](verification.md)的源码范围。只更改验收记录和任务状态，不改变运行代码、协议或阈值。根据用户在执行中的调整，保留三对 Scanner 制品和完整语义比对，V2 实际数据库发布取一次，V3 取三次。V2 单次观测不代表耗时分布，不对它计算三轮中位数。工具 4.4 的独立投影耗时门禁见[工具复验](../../../../../tools/kb-scanner/openspec/changes/archive/2026-12-22-introduce-kb-scanner-schema-v3/revalidation.md)。

## 运行边界与复核方法

- 每组同版本的 JSON、HTML、日志均逐一比对 SHA-256。扫描数据来自同一份 2,279 个文件的 vectorscan，包含 simde/test。结果涉及 1,873 个文件。生成器输出已在三对间解引用核实，数据库另核对发现序号、标识、分类和位置计数。运行顺序为 2a、3a、3b、1a（停止）、1b。2b 的三个制品仅比对，不入库。
- 仓库根实际构建命令为 `docker buildx build --builder rvport-local-builder --load --target build -t k3r21:jar -f backend/Dockerfile .`。运行时基础层 `9b14daf39407`，替换为本次工作树构建的 JAR 和 Scanner 模块，临时镜像 `k3r21:app`。JAR SHA-256 为 `a4252b09efd4b537823b54b9a98a71f95b6a98497c7ee476cae96b2038312856`。
- 使用专用内部网络、无宿主端口的独立 Compose 项目、专用卷及测试账号。完整默认 Compose、单测和覆盖率的前次结果保留原日期。本次仅复核 4.4 涉及的实际服务和数据链路。以下为当次 PowerShell 命令摘录，临时配置和数据库不随报告分发。

```powershell
$bo='backend/.migration-reports/v3-1221'
$base='tools/kb-scanner/.migration-reports/v3-1219'
$cs=@('compose','-p','k3r21-db','--env-file',"$bo/local.env",'-f','docker-compose.yml','-f',"$base/isolated.yml",'-f',"$bo/replay.yml")
docker @cs up -d --no-build --pull never --wait --wait-timeout 250 backend backend-worker
$pg='k3r21-db-postgres-1'
docker exec $pg pg_dump -Fc -U rvport --no-owner --no-acl rvport -f /tmp/seed
$id='1b'
$db="k3slot$id"
docker exec $pg createdb -U rvport "$db"
docker exec $pg pg_restore --exit-on-error --no-owner --no-acl -U rvport -d $db /tmp/seed
$cs[-1]="$bo/$id.yml"
docker @cs up --no-deps -d --no-build --pull never --wait --wait-timeout 230 backend backend-worker
docker exec k3r21-client python3 -u /tmp/test.py scan
```

每轮从同一已导入源码的种子库恢复，含一个无关小项目。PostgreSQL 18.4，shared_buffers 512 MB、max_wal_size 4 GB、checkpoint_timeout 15 min、wal_compression on，Worker 连接启用 reWriteBatchedInserts。Worker JVM 使用 `-Xms512m -Xmx2048m -XX:ActiveProcessorCount=2`。这里的 2 GiB 是 JVM 最大堆，Scanner 的容器上限在工具侧单独核验。

每次新建 Worker，将对应停止容器中的三制品通过 `docker cp` 复制至独立 Worker。选择对应的 RVPORT_KB_SCAN_SCHEMA_VERSION，请求经测试会话发到实际扫描 API。隔离环境仅用回放命令替代重新扫描，复制到任务输出目录后再次核对 JSON 摘要。其余执行、清洗、批写、归档、发布、查询均走现有后端。没有向业务表直接灌入发现。这里测的是回放提交至任务成功，包含准备、复制校验和提交开销，不包含前面几小时的 Scanner 运行，不能把它直接说成 SQL 用时。

本地导出位于 `backend/.migration-reports/v3-1221/`。每轮按 `*-before.log`、`*-inflight.log`、`*-sampling.log`、`*-replay.log`、`*-rows.log`、`*-counts.log`、`*-pages.log` 复核。约 15 秒一次读取 PostgreSQL 状态、库大小、JVM 已用堆和进程 VmHWM。最大堆采样是已观测下界，不能视为连续峰值。数据库增量取任务后与恢复后 pg_database_size 之差，含索引及其他表，不含 WAL 和对象存储。扫描记录耗时取 kb_scan_runs 的起止时间，任务耗时取 tasks 的起止时间，扫描记录与任务结束点可能不同。

## 发布实测

以下按秒计时，回放复制及校验时间已包含在任务内。末段为版本记录 updated_at 到任务结束的间隔，不能解释为单个发布事务耗时。每一行均为 SUCCEEDED / PUBLISHED，重试为 0。

| 轮次 | 任务 ID | 任务 | 扫描记录 | 回放复制校验 | 末段 | 批次 |
|---|---|---:|---:|---:|---:|---:|
| 3a V2 | 7f0e6536-c559-4ed7-9cf2-befa556bcad2 | 9489.370 | 9427.402 | 18.872 | 1.760 | 463569 |
| 1b V3 | c6d75f91-d92d-4cca-af63-319f3e80e022 | 682.012 | 621.908 | 0.602 | 1.724 | 16748 |
| 2a V3 | e415fe93-7f7b-415b-b2dc-a319bd9fb9e9 | 656.836 | 600.218 | 0.526 | 3.014 | 16748 |
| 3b V3 | 612397c0-5c82-4163-b226-7938bcddf4c9 | 613.973 | 551.424 | 0.457 | 1.484 | 16748 |

| 轮次 | 库增量 GiB | RSS 高水位 MiB | 堆采样最大 MiB | 采样次数 | 首次列表 ms | 列表中位 ms | 证据中位 ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| 3a V2 | 51.752 | 1264.2 | 492.6 | 604 | 2077 | 947 | 43 |
| 1b V3 | 3.334 | 851.3 | 396.6 | 41 | 1411 | 1129 | 22 |
| 2a V3 | 3.502 | 978.4 | 389.8 | 40 | 1525 | 1422 | 40 |
| 3b V3 | 3.334 | 833.4 | 396.2 | 37 | 1045 | 1016 | 50 |

- V3 任务中位 656.84 秒，范围 613.97–682.01 秒。与 V2 单次相比耗时约减少 93.1%，库增量中位约减少 93.6%。共享磁盘的并发负载随时间不同，结果只反映本次量级。每轮取候选第一页 10 项并读首项 STEPS 页，共四次。入口返回候选总数均为 16,984。证据页实际条数为 2 或 6，未固定同一个首项身份，不能证明单条证据读取加速。列表中位仍约 1 秒，不能把入库加速当作 HTTP 加速。
- 3a 版本实际 VALUE 行 230,498,954，三个 V3 各为 5,736,316，减少 97.51%。排除种子行后，实体新增分别为 1,267,859 和 1,382,374。V3 另有 114,515 条定义、1,025,572 个成员、95,386 条检查、1,873 个文件。上述新增统计结合全量解析计数及数据库 pg_stat_user_tables 插入统计，VALUE 行和发现数另按版本执行 count(*) 实查。
- 对四次成功发布，暂存期对外发现及制品均为 0。发布后均有 17,511 条发现、17,514 个位置、1,452 组诊断，候选 16,984、排除 276、提示 251。按 ordinal 拼接 scanner_id、ordinal、disposition、occurrence_count 的 MD5 比对值均为 `f46482090e23fa4e8ef96c4b60ee3a9a`。这只检验数据库索引顺序及分类，制品完整语义由工具的三对解引用对照验证。
- 后端清洗后的 JSON 字节为 4,268,035,876 → 308,829,457，归档为 630,187,300 → 96,460,158 字节，HTML 为 39,372,886 → 17,853,232 字节，日志均为 2,267,518 字节。回放输入比清洗后的 JSON 多 1 字节，归档量取实际存储对象，独立于命令行 gzip 对照。
- 同一固定输入的 AI 兼容开销见[上次完整适配测量](verification.md)。V3 归档逻辑摘要仍为 `bbece1eb49576bed989295be759e2c20fe90f94db9eb2a75752a2f4e3f80ee73`。前次按需重建旧技能数组耗时 1,624.67 秒、4,186,137,586 字节、VmHWM 241,540 KiB，本次不重复执行。模型推理及预检不在这些数字内。后续应优先让消费者能够直接读取位置和共享证据，避免全量展开回旧格式。

## 中断记录和清理

按用户调整在 1a 暂存中停止隔离 Worker，最后采样约 3,936 秒，含种子数据的累计 VALUE 插入统计为 98,426,300。该轮没有作为成功或性能结果，采样脚本随 Worker 停止而退出。最后一份 V3 另用干净种子库，不复用中断库。数据库只保留一次 V2 成功发布，未再触发 2b 写入。

使用 `docker @cs down -v --timeout 15` 及按名移除专用客户端、扫描与比对容器、临时镜像、网络、临时配置文件及本轮创建的空 cgroup。按名称复查无本次容器、卷、网络、镜像标签或控制组残留。没有执行全局清理。保留脱敏验收数据及 `summary.log`，不发布本地测试数据。
