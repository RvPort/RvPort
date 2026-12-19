# 实施与验证记录

状态：44 项实施及验收任务全部完成，最终测试、覆盖率、独立 Compose、重启/取消复验通过，临时资源已清理。规范已于 2026-12-14 同步至三个主能力并归档；下文保留实施阶段的原始验收记录。

## 环境和边界

- 分支：dev；开始实施时源码 HEAD：`0d7af6fdd4858589e0a167d320432ddffa5f57a0`。
- Docker Server：27.5.1，Kiri；现有 `rvport-*` 用户服务保持不变。
- 临时资源前缀：`rvport-submodule-`；私有输出：`backend/.migration-reports/submodules-20261211/`，不提交运行数据。
- 仅修改 backend；不触碰独立 `add-ai-migration-verification` 的编排规则。
- 初次构建因 tools 下嵌套历史报告进入构建上下文，已主动取消。后续使用私有 Dockerfile 副本和仅排除运行报告/Git 元数据的忽略文件，源码与正式 Dockerfile 相同，不删除历史报告、不改工具文件。

## 实际命令

从仓库根执行：

```powershell
docker buildx build --builder rvport-local-builder --load --target unit-test -t rvport-submodule-unit:20261211 -f backend/.migration-reports/submodules-20261211/Dockerfile .
```

初次构建日志：`backend/.migration-reports/submodules-20261211/unit-build.log`。最终构建和测试记录见下文，首次失败日志保留，不作为成功证据。

## 单元测试与覆盖率

当前默认全量命令（不启用任何集成测试环境变量）：

```powershell
docker run --name rvport-submodule-unit-delivery-20261211 --memory=6g --cpus=2 -e MAVEN_OPTS=-Xmx1536m rvport-submodule-unit:20261211
docker cp rvport-submodule-unit-delivery-20261211:/workspace/backend/target/surefire-reports backend/.migration-reports/submodules-20261211/surefire-delivery
docker cp rvport-submodule-unit-delivery-20261211:/workspace/backend/target/site/jacoco backend/.migration-reports/submodules-20261211/jacoco-delivery
docker cp rvport-submodule-unit-delivery-20261211:/workspace/backend/target/jacoco.exec backend/.migration-reports/submodules-20261211/jacoco-delivery.exec
```

最终 `full-unit-delivery.log`：3066 项，失败 0、错误 0、跳过 26，退出 0，耗时 2 分 53 秒。跳过项为显式环境变量启用的数据库、公开样本、Compose 等验收；本 change 所需验收另行运行，不以跳过作为通过。容器默认执行 `clean verify`，JaCoCo 实际分析 1109 个 class，包含未加载自有源码；仅排除生成的 `cn/rvport/backend/jooq/**`。XML/HTML/exec 均非空，全部覆盖率规则通过；逐包原始计数另见 `java-delivery-coverage.csv`。

| 范围 | 行覆盖 | 分支覆盖 |
|---|---:|---:|
| Java 整体 | 31385/32530，96.480% | 15781/17183，91.841% |
| source | 735/777，94.595% | 187/207，90.338% |
| source.baseline | 1854/1886，98.303% | 1513/1660，91.145% |
| source.runtime | 391/411，95.134% | 180/196，91.837% |
| source.submodule | 242/252，96.032% | 246/253，97.233% |
| source.deploy | 581/604，96.192% | 223/242，92.149% |
| source.validation | 228/232，98.276% | 201/212，94.811% |
| worker | 1210/1249，96.878% | 452/484，93.388% |
| ai.migration（复用链路） | 2720/2891，94.085% | 1298/1440，90.139% |

后端自有 Python/脚本：332 项全部通过；行 1909/1946（98.10%），分支 852/886（96.16%）；逐文件亦均达到 90%。统计包含 `agent-cli`、`src/main/resources/{analysis,bitcode,agentruntime}` 共 10 个自有可执行文件，工具 Python 目录仅作为测试依赖，不改变其他工具覆盖范围。

```powershell
docker exec -e PYTHONPATH=/workspace/tools/memory-order-analyzer/python rvport-submodule-unit-20261211 sh -c 'python3 -m coverage run --branch --source=src/main/resources/analysis,src/main/resources/bitcode,src/main/resources/agentruntime,agent-cli -m pytest src/test/python; test_status=$?; python3 -m coverage json -o /tmp/backend-python-coverage.json; python3 -m coverage report --fail-under=90; coverage_status=$?; if [ "$test_status" -ne 0 ]; then exit "$test_status"; fi; exit "$coverage_status"'
```

`python-coverage.json` 单独核对每个文件及整体的 covered_lines/num_statements、covered_branches/num_branches；不以 coverage.py 的组合百分比替代行/分支指标。

JaCoCo 负向门禁：专属容器 `/tmp/submodule-coverage-gate` 内使用当前 pom 执行 `antrun:run@require-coverage-artifacts`。文件缺失、文件全空、exec 非空但 XML 空均退出 1，明确报 `Coverage execution data or XML report is missing or empty`；正常完整 verify 实际采集并通过。日志分别为 `coverage-gate-missing.log`、`coverage-gate-empty.log`、`coverage-gate-empty-xml.log`。未修改原有 90% 门槛或业务排除范围。

## 数据库和固定公开样本

使用专属 PostgreSQL 18.4 容器 `rvport-submodule-db-20261211`，每项数据库测试建立随机数据库，结束删除。仅使用本地测试凭据。

```powershell
docker exec -e RVPORT_SUBMODULE_DB_TEST=true -e RVPORT_SUBMODULE_PUBLIC_TEST=true -e RVPORT_VALIDATION_DB_TEST=true -e RVPORT_MIGRATION_TEST_JDBC_URL=jdbc:postgresql://rvport-submodule-db-20261211:5432/fixture -e RVPORT_MIGRATION_TEST_USERNAME=fixture -e RVPORT_MIGRATION_TEST_PASSWORD=fixture-local-only rvport-submodule-unit-20261211 mvn -B -s /opt/maven-cache/settings.xml '-Dmaven.repo.local=/opt/maven-cache/repository' '-Dtest=SubmoduleSourceMigrationTests,SubmodulePublicSourceTests,ValidationSourceMigrationTests' test
```

`database-public-5.log`：6 项通过。覆盖增量升级/重复迁移、旧 revision 空来源、检查点事务回滚、项目身份拒绝、来源不可变、首个 B、重复导入、同树新来源 B2、AI/人工/VERIFY_REPAIR/回滚来源继承、登记后 ref 失败恢复、平台验证选择已发布修复版本。AI 使用受控运行结果调用真实 `SourceAiPublicationService`，不调用真实模型。

公开样本实测：

- vectorscan O：`f87063ca94adccce8c1408e6426fb4407b3208c4`。
- SIMDe：`416091ebdb9e901b29d026633e73167d6353a0b0`，由父 gitlink 固定。
- 本次 B：`1024406c0ad00647da1dcc8dd0252877f13ccaba`。
- 展开树：`a49393cdf1a8a55a14c696558fa91476bfb18e2c`。
- 耗时 83.51 秒；实际获取、展开、物化超过 1000 个文件，检查无 gitlink 和 `.git`；来源清单保存在 `public-origin.json`。B 含 import 身份，不要求不同导入请求有同一 B；同一 import 恢复则固定。

## 完整独立 Compose

项目 `rvport-submodule-20261211`，专用网络 `rvport-submodule-20261211-infra`，数据卷同前缀。backend/frontend 端口 29480/29481，其他依赖端口 29432、29479、29472/29473、29490/29491；宿主执行器目录为 `/var/lib/rvport/submodule-20261211/workspaces`。解析结果保存在 `compose.resolved.json`，与用户环境无共同运行卷、端口或工作区。

从仓库根依次执行 backend、frontend、minio、ai-executor 的完整构建，Compose 并发为 1；API/worker 分别限制 2 GiB/4 GiB 和 2 CPU，其他服务各 256–768 MiB。构建器使用现有受限 `rvport-local-builder`，没有修改其配置。

```powershell
$env:BUILDX_BUILDER='rvport-local-builder'
$env:COMPOSE_PARALLEL_LIMIT='1'
docker compose --env-file backend/.migration-reports/submodules-20261211/compose.env -f docker-compose.yml -f backend/.migration-reports/submodules-20261211/compose.override.yml build backend
docker compose --env-file backend/.migration-reports/submodules-20261211/compose.env -f docker-compose.yml -f backend/.migration-reports/submodules-20261211/compose.override.yml build frontend
docker compose --env-file backend/.migration-reports/submodules-20261211/compose.env -f docker-compose.yml -f backend/.migration-reports/submodules-20261211/compose.override.yml build minio
docker compose --env-file backend/.migration-reports/submodules-20261211/compose.env -f docker-compose.yml -f backend/.migration-reports/submodules-20261211/compose.override.yml build ai-executor
docker compose --env-file backend/.migration-reports/submodules-20261211/compose.env -f docker-compose.yml -f backend/.migration-reports/submodules-20261211/compose.override.yml up -d --wait
```

全部默认服务启动成功，API、前端和基础服务健康，Worker 正常消费；ai-executor 自检 `Exited(0)`。Worker 服务本身没有 Compose healthcheck，其注册与任务消费由业务验收确认。

真实 API 流程（首次 `compose-http-2.log`、最终修补后 `compose-http-monitor.log`，均通过）：

```powershell
docker exec -e RVPORT_SUBMODULE_COMPOSE_TEST=true -e RVPORT_ACCEPTANCE_PROJECT=rvport-submodule-20261211 -e RVPORT_ACCEPTANCE_PASSWORD=Submodule123! rvport-submodule-unit-20261211 mvn -B -s /opt/maven-cache/settings.xml '-Dmaven.repo.local=/opt/maven-cache/repository' '-Dtest=SubmoduleComposeAcceptanceTests' test
```

- 普通 Git 保持原 SHA/null 来源，压缩包仍创建项目 Git 基线。
- 嵌套模块导入 initial=baseline=head=B；源码 API 读取 `lib/lib/leaf.h`；重复导入只有一个 revision、基线代不变。
- 知识库扫描实际执行；普通评估报告和固定源码文件接口包含依赖。
- 人工同次修改主文件和依赖文件，产生一个 C，保留 B/O 来源；新源码待确认，历史报告仍读取旧树。
- 再次同步因本地修复返回 `SOURCE_IMPORT_DIVERGED`，不覆盖 C。
- 实测项目 `a45489db-f1ec-4b49-8566-6c27e84d7f3b`，报告 `b5fa289b-6d84-4ad3-9cb9-2b5fb86ce730`；仅存在本轮独立数据库。完整身份见 `compose-result.json`。
- 最终复验项目 `7444f660-77d9-449d-957b-78b463b1253e`，报告 `8611352f-d75d-428a-9c8d-d84554d28766`；O=`e37a7d6c907b765ec4111c47227585393a91a6e8`，B=`50b9378520f4f4e8580496767c9dcb9fdfc99fda`，C=`e239401eea109ac32586f77d4cd55f8dee259bfd`，见 `compose-monitor-result.json`。全部默认服务以一次 `up -d --wait` 再次启动通过，日志为 `compose-monitor-up.log`。
- 项目事件中仅一次 `source.commit.updated`（人工提交）、一次首次 `source.baseline.updated`；重复导入没有重复提交事件，overview 为 `BASELINE_PENDING`。

动态执行器与下游边界：额外启动实际 executor 镜像，沿用 input/baseline/source/output/prompt 五个挂载、baseline/input 只读、cap-drop、no-new-privileges、CPU/内存/PID 限额，关闭网络；以受控命令替代模型入口。读取真实导入的依赖，修改隔离 source 的主文件和依赖后实际编译、运行测试程序；原 baseline 不变且无 `.git`/Docker socket。`dynamic-executor.log` 为 `DYNAMIC_EXECUTOR_DEPENDENCY_BUILD_TEST_OK`。这验证容器及内容边界，不宣称调用了真实模型。

平台部署与自动化测试的版本选择由默认单测及真实数据库 `ValidationSourceMigrationTests` 验证：固定修复 revision、构建身份/部署目录继承不变；新增部署归档断言实际读取 tar 中嵌套依赖正文，快照验证拒绝依赖内容被改写。独立执行器中的编译/运行证明展开后依赖可消费；没有连接或测试真实 SSH 主机，也没有改变 AI 内部验证规则。

重启/取消验收：专属 Worker 停止时创建任务，确认 QUEUED 后重启，同一任务自动成功且仅一个 revision。受控 HTTP Git 在获取中暂停，取消后任务为 CANCELLED、源码版本数 0、工作区 UNINITIALIZED；导入意图行保留用于审计，执行终态以任务为准。首次日志暴露取消被普通失败 catch 包装的问题，已添加显式取消透传与单测。最终 `restart-cancel-final.log` 与 `restart-final-result.json` 为 PASS：重启任务 `73e410c1-d035-43ba-915b-cd28cf8e84fc`，取消任务 `f2a5e1fd-08f1-4219-81dd-b2819c50d0cd`；Worker 日志不再出现中断线程数据库回滚异常，没有候选目录泄漏。

预算巡检修补后再次复验：`restart-cancel-monitor.log`、`restart-monitor-result.json` 为 PASS；重启任务 `b0609ce6-a9a4-427d-bcf1-7793a2c3c5c4`，取消任务 `6456d3d1-5c52-4e9d-8f34-e87c78230cb3`。`worker-monitor.log` 无 `CACHE_UNREADABLE`、数据库中断或任务执行失败。受控 HTTP 服务器的 BrokenPipe 是客户端被取消后断开的预期记录，任务及发布断言全部通过。

## 排错记录与证据边界

- 初期覆盖率不足按真实未覆盖分支补充断言，没有降低门槛。
- 重试分支审计测试最初未传入 `main` 却断言 main，修正测试输入；实现保留用户原引用，实际重试仍取已冻结 O。
- 独立 API 夹具首次改密密码超过既有 16 字符限制，改为合法专用密码后通过；未调整账号策略。
- 新增取消异常透传，防止中断线程继续数据库收尾；定向测试、默认全量测试和真实 Worker 取消复验均通过。
- 对输出在脱敏后再次限制字节数，防止短密钥替换为掩码时输出膨胀；同时保留截断标志。新增真实断言，定向 29 项全部通过，最终默认全量验收另行记录。
- `compose-http-delivery.log` 曾在重复导入时复现 `CACHE_UNREADABLE`：磁盘采样碰到 Git 正常移除/替换的临时路径。改用文件树 visitor，只忽略 `NoSuchFileException`，权限等真实读取失败和实际超额仍失败，并补充断言。巡检只读取本地取消标志，执行线程继续承担真实 attempt 围栏；停止巡检不再中断数据库事务。该失败日志保留，最终复验另行记录。
- 首次/重复导入、非法路径/URL、跨来源凭据、对象缺失、循环、预算、原子事务和迟到 attempt 等分别由真实 Git/HTTP 单测、数据库测试与 Compose 流程覆盖；集成结果不代替单元测试。

## 最终结果与清理

最终 backend 镜像 `sha256:56f3c2f35925f14ace1cb02bb21301421100cc799397819d32a6207d62815583`，unit-test 镜像 `sha256:ba38ddcfc0c7b772b70e87abf043fe4cb6282284dcdf613dcc823576bfc01c07`。构建记录为 `compose-backend-monitor-build.log`、`unit-monitor-build.log`；完成后已按要求删除临时标签及不再使用的本轮镜像，不保留验收部署。

最终默认 Java 3066 项、Python 332 项及上述数据库/公开样本/Compose/动态执行器验收通过；整体及受影响模块行、分支均达到 90%。OpenSpec 在 backend 根执行 `openspec validate flatten-git-submodules-for-source-baseline --strict` 通过。

清理命令为本轮专属 Compose 的 `down --volumes --remove-orphans`，随后仅删除明确命名的单测/数据库容器、两条专用网络和本轮镜像；动态执行器用后自动删除。执行器宿主目录 `/var/lib/rvport/submodule-20261211` 在专属 helper 中校验绝对路径和子目录归属后删除。没有全局 prune，也没有删除共享构建缓存或其他服务资源。清理日志为 `cleanup-{compose,workspace,fixtures,images}.log`，最终 `cleanup-final.json` 中本轮容器、网络、卷和镜像列表均为空。

上述实施验收期间，用户 API、Worker、frontend 的容器 ID、镜像及 StartedAt 与实施前一致；未连接远程环境。仅保留忽略目录内的验收证据。工作分支为 dev，全部源码和规划文档变更限定 backend；当时未执行 commit/push、规范同步或归档。

## 2026-12-14 同步、归档与提交前复核

三个主能力 `git-submodule-flattening`、`source-git-baseline-management`、`source-repair-publication` 已同步，change 及三个主规范严格校验通过。44/44 项任务完成，归档到当前目录；另一个未完成 change `add-ai-migration-verification` 未改动。

从实际暂存内容生成 Git tree `e612974024efbaafbb3bed1a428221c5a81cca9c`，使用单次 `core.autocrlf=false` 的 `git archive` 生成 Docker 构建上下文。Windows tar 解包遇到中文路径编码问题，因此未使用宿主解包结果，直接将同一 tar 输入 Docker；此准备问题没有修改项目文件或影响后续测试。镜像内 backend/src、pom、agent-cli 及单测实际加载的工具依赖共 2920 个文件与该 tree 的 Git blob 原始字节全部一致。测试后仅追加本文档，未改变代码、依赖或测试输入。

本轮独立镜像 `rvport-submodule-commit-unit:20261214`，镜像 ID `sha256:1e522def921473a6ec77766d2b5873fe184a4f66d2cf1c689ee6c2e3b4704c3c`；容器 `rvport-submodule-commit-unit-20261214` 使用 6 GiB、2 CPU、`MAVEN_OPTS=-Xmx1536m`，不挂载用户数据或 Docker socket。以下命令从仓库根执行，默认测试耗时 2 分 56 秒：

```powershell
cmd /d /c "docker buildx build --builder rvport-local-builder --load --target unit-test -t rvport-submodule-commit-unit:20261214 -f backend/Dockerfile - < .migration-reports\commit-submodules-20261214\candidate.tar"
docker exec rvport-submodule-commit-unit-20261214 mvn -B -s /opt/maven-cache/settings.xml '-Dmaven.repo.local=/opt/maven-cache/repository' clean verify
docker exec -e PYTHONPATH=/workspace/tools/memory-order-analyzer/python rvport-submodule-commit-unit-20261214 python3 -m coverage run --branch --source=src/main/resources/analysis,src/main/resources/bitcode,src/main/resources/agentruntime,agent-cli -m pytest src/test/python
docker exec rvport-submodule-commit-unit-20261214 python3 -m coverage report --fail-under=90
```

Java：3066 项，失败 0、错误 0、条件跳过 26；实际采集 JaCoCo、非空报告门禁及覆盖率规则全部通过。统计包含未加载自有源码，仅排除生成的 jOOQ。Python：332 项全部通过，10 个自有文件及整体分别核对行/分支均达到 90%。

| 范围 | 行覆盖率 | 分支覆盖率 |
|---|---:|---:|
| Java 整体 | 31385/32530（96.480%） | 15780/17183（91.835%） |
| source | 735/777（94.595%） | 187/207（90.338%） |
| source.baseline | 1854/1886（98.303%） | 1513/1660（91.145%） |
| source.runtime | 391/411（95.134%） | 180/196（91.837%） |
| source.submodule | 242/252（96.032%） | 246/253（97.233%） |
| source.deploy | 581/604（96.192%） | 223/242（92.149%） |
| source.validation | 228/232（98.276%） | 201/212（94.811%） |
| worker | 1210/1249（96.878%） | 452/484（93.388%） |
| ai.migration（复用） | 2720/2891（94.085%） | 1297/1440（90.069%） |
| Python 整体 | 1909/1946（98.099%） | 852/886（96.163%） |

本轮报告保存在仓库根忽略目录 `.migration-reports/commit-submodules-20261214/`：`unit-build.log`、`unit-verify.log`、`python-verify.log`、`source-identity.json`、`coverage-summary.json`、Surefire、JaCoCo XML/HTML/exec 和 Python JSON。完整 Compose、公开样本与重启/取消验收仍以上文 12 月 11 日实施记录为准，本次提交操作未重跑集成流程。导出报告后删除本轮专属单测容器与镜像标签，没有清理共享缓存或调整当前用户环境。
