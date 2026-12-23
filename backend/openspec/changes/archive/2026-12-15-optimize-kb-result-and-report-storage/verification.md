# 实施验证记录

旧版基准为 dev 的 2a4bc85237f5233dd9d64686e8ad3a2c70444830。独立本地 Compose 项目 rvport-kbr15，专属 297xx 端口、网络、数据卷与镜像，API 和 Worker 各 2 CPU、4 GiB、最大堆 2 GiB。测试报告输出至 backend/.migration-reports/kbr15，不提交部署凭据。基准和新布局比较使用相同资源与样本摘要。

- KB 旧路径在 KbScanRuntimeService 反序列化和脱敏后，把 finding 结构及扁平候选列写进 evidence，KbScanRepository 用 JSON 进行准入判断。前端 ScanResults 列表按页读取 filePath、severity、lineStart、description、suggestion、status 和 id，单条详情仍需原始证据与位置。
- 报告旧路径用 ReportInputSelectionPolicy.current 读取来源，ReviewWorkspaceRepository 存储 manifest，ReportReviewPublication 写输入与草稿。确认、工作区搜索、AI 预算与旧批次恢复均依赖原条目顺序、事实及身份。
- AiMigrationProjector 和 MigrationStatusWriter 依赖报告条目 ID、scannerFindingId、可变迁移状态和回滚顺序。归档与两类下载入口需保持 SCAN_RESULT_JSON 逻辑字节。
- 外部 295 MB 响应和数据库超限尚无本环境证据。记录测试结果时区分输入文件、逻辑 JSON、对象大小和 HTTP 响应。

## 旧版实测

使用隔离 Compose build --builder rvport-local-builder 构建 backend、minio 和 ai-executor，up --no-build -d --wait backend backend-worker。通过 RVPORT_KB_SCAN_PYTHON_COMMAND 接入 src/test/fixtures/kb_storage_fixture.py 合成输出，docker exec rvport-kbr15-client python -B /fixtures/kb_storage_history.py 调用真实 API。夹具结构和引用经 Scanner v2 校验器验证，python -B -m unittest discover -s /tests/python -p test_kb_storage_fixture.py 的 4 项单测通过。

|发现/位置|扫描含轮询|列表字节|普通报告含轮询|manifest::text 字节|下载 SHA-256|
|---|---|---|---|---|---|
|10/25|2.68 s|49401|1.35 s|156547|8d96fe4804298f2723f519bf41daec6b26d0e708c215afdfc3d867c71f4fc3fb|
|100/10000|4.20 s|988328|8.25 s|14773566|ca7aa4cb2074d7b52fcdfd3357afc68aa7ebd19cc991b3ecc0607c36fe826eef|

第一例以两版各 8 条确认完成，确认阶段 0.89 s。第二例 80 个候选，处理前 50 项后保留未确认草稿。1361 条、68050 个位置、300 MiB 样本在文件门禁触发 KB_SCAN_RESULT_TOO_LARGE，未进入数据库。以上为单次观测，非 p95。日志 old-100.log、old-300.log。

## 首轮本地验证与复查（整文件限额调整前）

2026-12-15 在独立项目 rvport-kbr15 运行。根目录使用以下 Compose 前缀。两个本地配置文件用于专用凭据、网络、端口、镜像标签、卷和 CPU/内存限制，验收清理后需重新创建。使用既有构建器，不清理共享缓存。

```powershell
$compose = @('compose','-p','rvport-kbr15','--env-file','backend/.migration-reports/kbr15/compose.env','-f','docker-compose.yml','-f','backend/.migration-reports/kbr15/compose.override.yml')
docker @compose build --builder rvport-local-builder backend
docker @compose build --builder rvport-local-builder minio
docker @compose build --builder rvport-local-builder ai-executor
docker @compose build --builder rvport-local-builder frontend
docker @compose up -d --wait --wait-timeout 240
docker @compose ps -a
docker run --rm --network none --entrypoint sh rvport-kbr15-executor:local -c 'pi --version'
```

构建各镜像并一次启动默认服务，后续变更重建 backend 并再次 up，API、Worker、数据库、Redis、RabbitMQ、MinIO、前端均完成启动检查。ai-executor 为一次性镜像准备服务，正常退出，离线检查入口和 Pi 0.73.0。检查 API 与 Worker 日志，正常启动无迁移错误。隔离模型为网络内部模拟端点。未使用真实 SSH、远程模型或用户数据库。

### Docker 测试

单元容器使用后端测试镜像，独立源码副本。使用内置 Maven 仓库，容器工作目录 /workspace/backend。验证命令如下，最后一条执行本地验收脚本，内容保留在 .migration-reports/kbr15/run-python.sh。

```powershell
docker cp backend/src/. rvport-kbr15-unit:/workspace/backend/src/.
docker exec rvport-kbr15-unit python3 src/main/resources/analysis/coverage_gate.py start --receipt /tmp/kbr-receipt.json
docker exec rvport-kbr15-unit mvn -B -s /opt/maven-cache/settings.xml "-Dmaven.repo.local=/opt/maven-cache/repository" clean verify
docker exec rvport-kbr15-unit sh /tmp/run-python.sh
```

verify7.log 记录 Java 3136 项，失败 0、错误 0、条件跳过 26。以源码摘要及本轮 JaCoCo exec/XML、Surefire 结果校验。临时移动 XML 后 verify 按预期拒绝，再还原，python.log 中 MISSING_REPORT_GATE_OK。另在 kbrfresh 上启用 RVPORT_KB_CANDIDATE_DB_TEST、RVPORT_REPORT_REVIEW_DB_TEST、RVPORT_AI_MIGRATION_DB_TEST，运行 Maven test，选择 ReportQueryDatabaseTests、ReportReviewDatabaseTests、KbCandidateDatabaseTests、MigrationStatusWriterDbTests，dbfinal.log 7 项通过、无跳过。独立数据库测试不计入默认覆盖率。

Python 在容器用 coverage run --branch --source=src/main/resources/analysis,src/main/resources/bitcode,src/main/resources/agentruntime,agent-cli -m pytest -q src/test/python 执行 341 项，另对两个新增夹具独立采集 5 项。统计包含未加载自有类和脚本。JaCoCo 排除自动生成的 cn/rvport/backend/jooq/**，依赖库与 Scanner 工具不属于后端自有源码。未新增覆盖率排除。

| 范围 | 行 % | 分支 % |
| --- | ---: | ---: |
| Java 全部 | 96.56 | 91.78 |
| kb | 97.48 | 92.29 |
| kb.runtime | 98.20 | 91.82 |
| report | 96.98 | 91.27 |
| report.review | 95.50 | 91.20 |
| ai.migration | 94.09 | 90.14 |
| archive.runtime | 100 | 96.43 |
| artifact | 91.59 | 90.74 |
| config | 100 | 94.34 |
| worker | 97.11 | 93.77 |
| Python 全部 | 98.10 | 96.16 |
| kb_storage_fixture.py | 98.15 | 93.75 |
| kb_storage_history.py | 98.46 | 94.44 |

报告均在 backend/.migration-reports/kbr15/final 下，包含 verified-coverage.json、jacoco/index.html、jacoco/jacoco.xml、jacoco.exec、surefire-reports、backend-python-coverage.json、helper-coverage.json。报告仅保留在本机。

### 合成大结果与查询

同一 HTTP 客户端经真实认证、源码上传、任务、对象存储、扫描导入、普通报告、复核、确认和下载。以发现数、位置数、目标字节数设置隔离 Worker /tmp/kbr-fixture，扫描命令使用 /opt/kb-scanner-venv/bin/python /tmp/kb_storage_fixture.py。耗时包含生成夹具和轮询。样本在不同轮次单独运行，最新镜像单独重跑百万位置，数据如下。

| 发现/位置 | 逻辑字节 | gzip 字节 | 写入批次 | 扫描秒 | 报告秒 | 候选数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 100/10000 | 4713762 | 113840 | 46 | 12.69 | 3.10 | 80 |
| 1/10000 | 4571888 | 68436 | 21 | 8.56 | 2.32 | 1 |
| 1361/68050 | 314572816 | 4946195 | 490 | 34.37 | 6.32 | 1089 |
| 10000/1000000 | 524288062 | 45060916 | 4600 | 295.10 | 29.62 | 8000 |

100 条样本的导入比旧版 4.20 秒更慢，报告从 8.25 秒下降到 3.10 秒，首屏从 988328 字节降至 14047 字节。逐条存储增加索引和写入开销。百万位置结果约 8.6% 的原始字节用于 gzip 对象。两次百万样本与其余样本共存时，pg_total_relation_size 包含索引，实体表 1981 MiB、值表 530 MiB、索引摘要表 14 MiB、长文本表 16 KiB。应另为 WAL、暂存版本和保留的旧数据留出空间。heap.log 每约 4 秒用 jcmd 1 GC.heap_info 和 /proc/1/status 采样 80 次，覆盖第二次百万位置导入及报告阶段，堆已用采样最大 535445 KiB，VmHWM 1593544 KiB。采样不等于持续跟踪分配峰值。

首轮使用当时的默认 100 MiB 复测 300 MiB 失败 KB_SCAN_RESULT_TOO_LARGE，latest 无结果，14 个事件。512 MiB 配置允许两组大结果。百万位置两次输入 SHA-256 均为 2d98e033846d0d29f3a68cab8402e49b6347a396830c5dbe2f97a96c09115e9a，按格式与按 ID 下载均与原文一致。最新扫描 10000 条内联证据非空数为 0，普通报告 8000 条输入，manifest::text 83 字节。前一轮同样本分批处置 85.46 秒，确认 8000 条 6.43 秒。单条万位置完成两版确认。见 new3、single、scale300、million、millionFinal、limitFinal、confirm 日志。该夹具的长配置字符串可压缩性高，不能外推真实项目压缩率。

### HTTP 实测

benchFinal.log 为已读完响应的毫秒数，首请求后预热一次，10 次的中位数和最近秩 p95。4 并发 8 次最慢 852 ms。旧轮次 bench.log 首屏 p95 为 1302 ms。两轮首屏均小于 256 KiB 且 p95 低于 2 秒，深页与筛选低于 3 秒。列表一次批量读取摘要和纳入状态，无每条位置、证据图和来源交叉联表。plans.log 保留 EXPLAIN ANALYZE BUFFERS，独立代表查询深页 169.939 ms、位置 0.191 ms、复核页 0.681 ms。

| 接口 | 首次 | p50 | p95 | 字节 |
| --- | ---: | ---: | ---: | ---: |
| 发现 10 条 | 311 | 315 | 364 | 14379 |
| 第 800 页 | 334 | 323 | 360 | 14382 |
| 风险与标题 | 326 | 353 | 429 | 14379 |
| 单条摘要 | 240 | 213 | 377 | 1831 |
| 位置第 4 页 | 22.7 | 12.6 | 14.8 | 7644 |
| 步骤 | 17.6 | 10.7 | 12.8 | 1077 |
| 来源 | 20.1 | 12.4 | 18.5 | 7469 |

perf.log 对 38822428、53822428 字节旧报告各 800 项复跑。source-files / review-items 首次为 229/126、37/110 ms，中位数 55/118、31/88 ms，p95 为 118/212、42/121 ms。保留原报告工作区测试的正文、关键词、深页和并发场景。原历史基准见 fix-report-workspace-query-performance 归档，未把旧版历史计时当成本轮实测。旧报告的复核正文页仍可能大于 256 KiB，256 KiB 门槛用于新格式 KB 列表。

额外核对 SQL 数量。在隔离 PostgreSQL 临时禁用参数日志，仅提取执行时间、连接进程 ID 及操作类型，取样后恢复配置。按 sqlsizes.log 的三个 HTTP 时间窗过滤 sqlcounts.log，列表页长 1、10、100 均返回相应条数，业务连接 2661 每次均 14 条 SELECT，另有事务与会话指令。其他连接有同时运行的心跳和定时任务，不计入列表。

### 旧库升级、回退与失败隔离

- 旧镜像通过 API 写入，使用 pg_dump 自定义格式备份，pg_restore 到另一个独立库 kbrrestore。Liquibase 0147–0150 扩表及后续启动，kbrfresh 从空库建表再运行数据库测试。旧数据自动发现并回填，基于原 evidence.finding 比对 110 条。旧下载按各自制品摘要复核，不将旧版序列化后的字段顺序当作原始文件字节。
- 恢复库故意破坏第 55 条，已完成的 54 条得以保留，LEGACY_SOURCE_INVALID 隔离，另一扫描继续完成。暂停后从备份恢复缺失字段并重新排队。两实例在第 65 条附近中断，模拟租约失效，重启后从检查点继续。活动报告延后。旧报告中一条证据与当前扫描刻意设置为不同，结果保存报告专属版本。最终两条 SCAN、两条 REPORT 均 DONE，110 个不同发现、10025 个位置、88 个复核项及 2 版确认。主库另两份 800 项性能夹具也完成迁移。详见 recovery.log、readcheck.log。inheritFinal.log 的原报告重新生成 8 条全部待修复，待复核 0。历史与新报告 inputs 分别读取 8 和 8000。
- constraints.log 在事务内验证旧源仍等价时的回退读取并回滚演练，拒绝新格式空 JSON 内联、跨项目引用和重复发布。同一报告已有新人工决定时仅向前修复，未执行覆盖旧数据的破坏性降级。
- 尾部损坏和取消分别留下 68、223 条暂存，未发布的发现、制品和 latest 均不可见，重试数 0。禁用测试对象的正确键，按格式下载得到 404，恢复后 HTTP 200 且 SHA-256 相同。无权用户读发现、位置、证据、制品、报告下载均 404，5 类非法请求均为 400 FINDING_QUERY_INVALID。见 failure、cancel、missingObject、restoredObject、cross 日志。
- 在 100 条已暂存时强制停止专用 Worker 并重启，消息重投未抢占原运行。使用同一隔离库的临时 API 以 90 秒失联阈值和 1 秒清理周期加速判定。旧任务明确失败 WORKER_LOST，实际 108 条暂存、0 可见、latest 为空，13 个事件。没有将这次失联描述为自动恢复成功。撤下模拟扫描器，使用同项目的真实 AVX 源码和镜像内 KB Scanner 重新发起。仅一版 PUBLISHED，4 条发现、4 个位置，均与原制品逐条比较相等，每条 2 个步骤。普通报告成功，4 条待复核，SSE 检查 24 个事件。见 restartFinal、realFinal、realflow 日志。
- aibatch2.log 使用真实 DSH 搭配隔离网络模拟模型，80 个候选按 32、32、16 分批。第一批完成后模拟上游 503，7 次请求失败后任务重试一次，解除故障后总计完成 3 批、80 条，无重复第一批。超预算单独由 ReportReviewGenerationServiceTests、ReportAiResourceGuardTests、ReportAiReviewRuntimeTests 验证 REPORT_AI_REVIEW_INPUT_TOO_LARGE 和 REPORT_AI_BUDGET_EXHAUSTED，未调用外部模型。迁移输入、标记、保护新状态和回滚由单测及 MigrationStatusWriterDbTests 验证。未使用 8000 个候选调用真实远端模型。
- 验收边界为后端。合成夹具不能复现外部 DPDK 的全部特征。大报告仍需处理按条的元数据集合，大文件下载和完整单条详情有与正文大小相关的成本。原始 295 MB 浏览器反馈未在其现场重放。该轮未改变默认限额。当前限额语义和验证见下文，Scanner 内存和前端接入未改变。

### 清理和交付

已执行 docker rm -f -v rvport-kbr15-client rvport-kbr15-unit、docker @compose down --volumes --remove-orphans、docker network rm rvport-kbr15-infra rvport-kbr15-deps，逐名移除专用 backend、frontend、minio、unit、executor 镜像。恢复演练的附加实例已单独移除。docker ps -a、image ls、volume ls、network ls 复查无 rvport-kbr15 资源。删除临时 env 与覆盖配置，保留本地测试报告和脱敏指标。未执行全局 prune，未重建现有用户服务。接口与恢复操作见 [后端对接说明](../../../../docs/知识库结果与评估报告存储升级.md)。

## 追加验证（整文件限额可选，当前版本）

2026-12-15 使用独立项目 rvport-kbr0。取消默认整文件大小限制，根 Compose 仅调整两个后端服务的默认值。保留显式正整数、原始字节口径和单成员保护。本轮重跑 300 MiB 对照，500 MiB 及百万位置数据沿用上文显式 512 MiB 的首轮记录。

### 测试与覆盖率

从仓库根执行以下命令。初次离线容器缺少 Maven clean 插件，改用独立依赖网络。为确保容器内使用最终版测试，将修正旧零值断言的测试文件复制后重新开始采集。

```powershell
docker buildx build --builder rvport-local-builder --load --target unit-test -t rvport-kbr0-unit:local -f backend/Dockerfile .
docker network create rvport-kbr0-deps
docker run --name rvport-kbr0-unit --network rvport-kbr0-deps --cpus 2 --memory 6g -d rvport-kbr0-unit:local sleep infinity
docker cp backend/src/test/java/cn/rvport/backend/kb/runtime/KbScanRuntimeServiceUtilityTests.java rvport-kbr0-unit:/workspace/backend/src/test/java/cn/rvport/backend/kb/runtime/KbScanRuntimeServiceUtilityTests.java
docker cp backend/.migration-reports/kbr15/run-python.sh rvport-kbr0-unit:/tmp/run-python.sh
docker exec rvport-kbr0-unit python3 src/main/resources/analysis/coverage_gate.py start --receipt /tmp/kbr-receipt.json
docker exec rvport-kbr0-unit mvn -B -s /opt/maven-cache/settings.xml "-Dmaven.repo.local=/opt/maven-cache/repository" clean verify
docker exec rvport-kbr0-unit sh /tmp/run-python.sh
```

Java 3138 项，失败 0、错误 0、按条件跳过 26 项。Python 341 项与新增辅助脚本测试 5 项均通过，缺失覆盖率报告时按预期拒绝。口径及生成代码排除与首轮相同。以下依次为行覆盖率、分支覆盖率。

| 范围 | 行 % | 分支 % |
| --- | ---: | ---: |
| Java 全部 | 96.57 | 91.80 |
| config | 100 | 94.34 |
| kb.runtime | 98.21 | 92.17 |
| kb | 97.48 | 92.29 |
| report | 96.98 | 91.27 |
| report.review | 95.50 | 91.20 |
| ai.migration | 94.09 | 90.14 |
| archive.runtime | 100 | 96.43 |
| artifact | 91.59 | 90.74 |
| worker | 97.11 | 93.78 |
| Python 全部 | 98.10 | 96.16 |

当前报告在 backend/.migration-reports/kbr0/final，见 verified-coverage.json、jacoco/index.html、jacoco.exec、surefire-reports 和两个 Python JSON。日志见上级目录 verify.log、python.log。

### 部署配置对照

按首轮的隔离方式重新建立临时 env 和 override，使用专属网络、镜像、卷和随机凭据，无宿主机端口、Docker 套接字或用户工作区挂载。先不提供输出上限变量。使用与首轮相同的合成扫描命令和真实后端。

```powershell
$compose = @('compose','-p','rvport-kbr0','--env-file','backend/.migration-reports/kbr0/compose.env','-f','docker-compose.yml','-f','backend/.migration-reports/kbr0/override.yml')
docker network create --internal rvport-kbr0-infra
docker @compose config --format json | ConvertFrom-Json -AsHashtable | ForEach-Object { $_.services.backend.environment.RVPORT_KB_SCAN_MAX_OUTPUT_BYTES; $_.services.'backend-worker'.environment.RVPORT_KB_SCAN_MAX_OUTPUT_BYTES }
docker @compose build --builder rvport-local-builder backend
docker @compose build --builder rvport-local-builder minio
docker @compose build --builder rvport-local-builder ai-executor
docker @compose build --builder rvport-local-builder frontend
docker @compose up -d --wait --wait-timeout 240
docker cp backend/src/test/fixtures/kb_storage_fixture.py rvport-kbr0-backend-worker-1:/tmp/kb_storage_fixture.py
'1361 68050 314572800' | docker exec -i rvport-kbr0-backend-worker-1 tee /tmp/kbr-fixture
docker exec rvport-kbr0-client python -B /fixtures/kb_storage_history.py
docker @compose run --no-deps --rm --name rvport-kbr0-invalid -e RVPORT_KB_SCAN_MAX_OUTPUT_BYTES=-1 backend
$env:RVPORT_KB_SCAN_MAX_OUTPUT_BYTES='104857600'
docker @compose up -d --wait --wait-timeout 240
```

- 全部默认服务启动检查通过，执行器自检正常退出。API 和 Worker 实际环境均为 0。314572816 字节的合法结果分 490 批写入 1361 条发现、68050 个位置，无内联证据。扫描含轮询 61.03 秒，报告 1089 个候选，普通生成 5.16 秒，下载成功。
- 独立负值实例按预期启动失败，错误明确指出 RVPORT_KB_SCAN_MAX_OUTPUT_BYTES must be non-negative。
- 显式限额后两个服务均为 104857600。重新挂载相同参数的扫描夹具，使用独立 HTTP 客户端新建同源码项目并扫描。命中 KB_SCAN_RESULT_TOO_LARGE，重试 0 次、可见发现 0 条、latest 无结果。原成功版本仍可见。日志见 success.log、negative.log、explicit.log、db.log 和 services.log。
- 清理使用 docker rm -f -v 移除专用客户端和单测容器，docker @compose down --volumes --remove-orphans 移除验收服务与卷，逐名删除两个网络和五个专用镜像，移除临时配置。复查仅匹配 rvport-kbr0 的容器、卷、网络和镜像，数量为 0。未变更用户测试环境。
