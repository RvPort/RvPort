# 实施验收记录

日期：2026-12-14。dev 分支，变更前提交 56bae5b。联合实施后端与 KB Scanner 同名 change，两个 OpenSpec 根分别验证。当前用户容器、前端、其他工具与远程环境不在修改范围。

## 完成范围与发现

- 保持现有 HTTP 请求、队列输入、inputPlan 和摘要版本；`excludePaths` 仍是根相对精确路径。工具目录名语义仅通过既有 `--exclude` 提供，不增加后端目录名 API。
- 后端清单在目录入口剪枝，PATHS 补集按目录压缩；Scanner 统一源码、构建和编译数据库的目标范围。必要依赖读取不等于独立扫描，导入及完整源码物化的安全检查不变。
- 范围计数通过已有可扩展对象返回；排除后代数及实际解析数未知，不以 PLANNED 冒充已分析。只有构建文件时也不能声称范围为空。
- 实际 API 发现非法路径的旧解析异常会变成 500；仅在创建扫描的解析边界映射为 `400 KB_SCAN_OPTIONS_INVALID`，不改变合法输入或基线确认的错误语义，不写入任务。
- 空扫描没有逐条 `report_inputs`，固定报告来源仍保存范围证据；验收通过下载报告的 `sources` 核对，不要求虚构空发现条目。

## 默认 Docker 单元和覆盖率

从仓库根构建 `backend/Dockerfile` 的 `unit-test` 目标。使用独立容器 `rvport-kb-exclusion-backend-final`，6 GiB、2 CPU，专用镜像 `rvport-kb-exclusion-backend-unit-final:local`。最终源码修正通过 `docker cp` 同步进该独立容器后重新执行完整 clean verify；没有复用旧 classes 或旧报告。

实际容器入口保留在 `backend/.migration-reports/kb-exclusion/run-unit.sh`，核心命令如下：

```sh
python3 src/main/resources/analysis/coverage_gate.py start --receipt /tmp/kb-exclusion-receipt.json
mvn -B -s /opt/maven-cache/settings.xml -Dmaven.repo.local=/opt/maven-cache/repository clean verify
PYTHONPATH=/workspace/tools/memory-order-analyzer/python python3 -m coverage run --branch --source=src/main/resources/analysis,src/main/resources/bitcode,src/main/resources/agentruntime,agent-cli -m pytest -q src/test/python
python3 -m coverage json -o /tmp/backend-python-coverage.json
python3 src/test/fixtures/check_python_coverage.py /tmp/backend-python-coverage.json
python3 src/main/resources/analysis/coverage_gate.py verify --receipt /tmp/kb-exclusion-receipt.json --python-json /tmp/backend-python-coverage.json
PYTHONPATH=/workspace/backend/src/test/fixtures python3 -m coverage run --data-file=/tmp/helper.coverage --branch --source=kb_exclusion_acceptance -m pytest -q src/test/python/test_kb_exclusion_acceptance.py
```

结果：3106 项 Java 测试，0 failure、0 error，26 项按既有条件跳过的数据库/容器集成测试；336 项默认 Python 测试通过；HTTP 验收辅助模块另有 4 项隔离单测通过。默认 Maven JaCoCo 包级门禁全部通过。人为移走 JaCoCo XML 后门禁按“报告缺失”拒绝，随后恢复；日志含 `MISSING_REPORT_GATE_OK`。

| 统计范围 | 行覆盖率 | 分支覆盖率 |
|---|---:|---:|
| Java 整体 | 31627/32770，96.51% | 15966/17379，91.87% |
| cn.rvport.backend.kb | 893/918，97.28% | 428/466，91.85% |
| cn.rvport.backend.kb.runtime | 813/832，97.72% | 562/605，92.89% |
| 后端自有 Python 整体 | 1909/1946，98.10% | 852/886，96.16% |
| kb_exclusion_acceptance.py 辅助模块 | 89/90，98.89% | 18/20，90.00% |

Java 纳入未加载的自有可执行类，仅按既有配置排除生成的 jOOQ 代码；Python 覆盖 10 个自有生产文件及上述辅助模块，第三方 node_modules 不作为自有分母。未降低门槛或扩大排除。覆盖门禁记录当前生产源码摘要 `5e82964da39ce29b4307741f8d1717cb662e1a83af3397e4c5d0922c731f97c1`。

最后完整执行日志 `unit-verified-final3.log`；报告 `verified-coverage.json`、`surefire-verified/`、`jacoco-verified/`、`jacoco-verified.exec`、`python-coverage.json`、`helper-coverage.json` 均在 `.migration-reports/kb-exclusion/`。早期失败和旧轮次日志仅作诊断，不作为最终通过证据。依赖准备中 Ant 1.10.12 镜像下载已核对 Maven Central SHA-1 `be08c4f63e92e03bac761404cf77bc270928b6c5`，无生产依赖版本调整。

## 大子树与真实 Scanner

后端 `KbSourceInventoryTests.largePrunedTreesKeepManifestAndArgumentsConstant` 对 1000 个授权文件加 1000/10000/100000 个排除文件各检查 3 次：清单始终 1000、参数规则始终 1、进入目录始终 2、剪枝始终 1；小 manifest 预算不被排除后代消耗。正常、越界、符号链接、特殊对象和不可读异常另有单测。

工具真实 CLI 每组旧/新各 3 次，在 2 CPU / 4 GiB 下，10 万排除文件中位耗时 10.428s → 1.915s、峰值 RSS 107.65 → 70.11 MiB；全部 18 次发现 hash 一致。工具整体 97.77% 行 / 95.16% 分支，所有受影响模块达标。完整数据与具体调用在工具独立根的同名 `verification.md` 及 `tools/kb-scanner/.migration-reports/kb-exclusion/`。

共享 24 向量 SHA-256：`7f2d7383a75b045d62d2aa8a8d579d3bb0107a3cf6e060f542deec576a15be9f`。工具覆盖完整 CLI 语义，后端仅验证原 API 可表达的子集。外部 DPDK 完整项目未复现，不据合成性能宣称其全部 OOM、超时或排除配置问题已解决。

## 独立 Compose

独立项目 `rvport-kb-exclusion-1214`，网络 `rvport-kb-exclusion-1214-infra`，所有数据卷具有项目名前缀。专用端口为 29680/29681 等，专用随机主密钥只存在忽略目录的 env 文件；不复用真实 .env、模型、SSH 或用户数据库。worker 不挂载宿主 Docker socket，本轮只运行 KB 与普通报告任务；默认 ai-executor 仍参与构建并通过 self-check 退出 0。

实际根目录命令：

```powershell
docker compose -p rvport-kb-exclusion-1214 --env-file backend/.migration-reports/kb-exclusion/compose.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml config
docker compose -p rvport-kb-exclusion-1214 --env-file backend/.migration-reports/kb-exclusion/compose.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml build --builder rvport-local-builder backend
docker compose -p rvport-kb-exclusion-1214 --env-file backend/.migration-reports/kb-exclusion/compose.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml build --builder rvport-local-builder minio frontend ai-executor
docker compose -p rvport-kb-exclusion-1214 --env-file backend/.migration-reports/kb-exclusion/compose.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml up -d --wait --wait-timeout 240
```

实际构建按服务顺序分别执行，日志 `compose-build-{backend,minio,frontend,ai-executor}.log`。首次全部服务 up 成功，默认服务健康、worker 启动、executor self-check 退出 0。HTTP 边界修复后额外构建 backend 并只更新本独立项目的 API/worker，最终日志 `compose-build-backend-final-cached.log`。一次误用无缓存 builder 的中途构建已取消，没有使用其结果。

真实 API 通过 `src/test/fixtures/kb_exclusion_acceptance.py`，独立客户端容器 `rvport-kb-exclusion-api` 与测试网络相连。首次改密后的重复验收使用容器内已有专用会话，凭据未进入源码或输出。最终结果 `compose-results.json`、`api-verified-final.log`、`recovery-chain-verified.log`、`permissions.log`、`final-api-checks.log`。

| 场景 | 实际结果 |
|---|---|
| 精确排除 drivers | 3 个源码主路径、15 条发现；根 drivers 剪枝，lib/drivers 和 dpdk/drivers 保留 |
| PATHS=src/keep.c | 1 个源码主路径、5 条发现、3 个目录剪枝 |
| 全排除 src/drivers/lib/dpdk | 0 文件、0 发现、4 个目录剪枝，EMPTY_SCAN_SCOPE；普通报告成功且固定来源保留范围证据 |
| 非法 ../bad | 400 KB_SCAN_OPTIONS_INVALID，双语说明不回显路径，任务数量不增加 |
| SSE 和日志 | 最初 56 个事件追至 cursor 168；恢复/自动链后再次追到当前 cursor；任务只写一条有界双语 KB_SCAN_SCOPE 日志，无工作目录泄漏 |
| 取消 | 停 Worker 后创建并取消；最终 CANCELLED，tool_runs=0；后续正常任务仍完成 |
| 重启与重复消息 | 停 Worker 创建任务，向独立 RabbitMQ 重投完全相同消息，再重启 API、恢复 Worker；任务 SUCCEEDED，tool_runs=1 |
| 输入固定 | 恢复前后 input_snapshot MD5 均为 7a7639ad942638d38f7e8bf0fe40d3ba，excludePaths 始终 [drivers] |
| 自动基线链 | 人工保存新提交并确认 KB_STANDARD；同幂等键返回同确认结果；KB 与报告链 SUCCEEDED，固定排除参数和报告来源保留 |
| 历史 | 新基线后旧扫描 current=false，三份旧报告仍可读 |
| 横向权限 | 第二账号访问他人 latest、扫描详情、findings、报告、SSE 和发起扫描均 404；自身项目仍可访问 |

恢复任务 `1af9e861-12b3-4c84-8e99-59fa641af39c`；自动链 `67a799aa-1f12-4f58-9383-f0b7a475612a`。ID 只来自本次独立数据库。恢复后应读取既有 `currentResult`，兼容 `result` 可能仍表达另一条取消的历史执行；此处不改 latest 接口语义。验收脚本已据此修正，并重跑辅助单测及实际恢复/自动链结果检查。

最终生产镜像 `rvport-kb-exclusion-backend:local` ID 为 `sha256:daff858736df0369075d29ef4be860c787d9ee9118bda37e1d7b50d281d88773`；所有服务/工具镜像见 `image-identities.txt`，服务状态见 `compose-health-final.txt`。最终 API/worker 日志无应用 ERROR/异常堆栈；存在既有 JDK/Netty native-access 警告，不影响健康及任务执行。executor self-check 成功。受控瞬态失败、运行中取消与 attempt 丢失围栏以默认单元测试验证，不伪称全部在真实服务注入过。

验收后已执行专属 Compose `down --volumes --remove-orphans`，删除独立 HTTP/单元容器、规模卷、外部专用网络及 8 个专属镜像标签；未清理共享 builder 缓存或用户资源。`cleanup-verified.json` 确认本前缀容器/卷/网络/镜像均为空。`user-containers-before.txt` 与 `user-containers-after.txt` 比较确认原有 11 个容器 ID/名称/镜像引用均未变化；期间另有非本任务的 daily-intel-flyway 容器出现，未触碰。清理命令和输出见 `cleanup-*.log`，导出报告仍保留。

## 任务与证据映射

| 任务 | 证据 |
|---|---|
| 1.1–1.3 | dev、变更前提交、双根上下文、共享向量 hash；工具先实现并验证 |
| 2.1–2.4 | KbScanServiceTests、AnalysisInputPlanTests、SourceAnalysisChainServiceTests；DTO/语义金样/历史固定输入不变；坏路径无任务写入 |
| 3.1–3.4 | KbSourceInventoryTests；目录剪枝、PATHS、补集限额、链接/特殊对象/预算、参数固定 |
| 3.5、5.3 | 工具 test_exclusion_scope.py 及真实 CLI component；编译数据库 excluded TU、必要头、七语言、构建输入 |
| 4.1–4.3 | 清单统计单测；现有上下文/readiness/latest/报告回归；空范围和构建输入不能误标完成 |
| 4.4 | KbScanRuntimeServiceTests 的有界双语日志断言；API/SSE/横向权限真实验收 |
| 5.1–5.2 | 默认 clean verify、JaCoCo exec/XML 及缺报告拒绝；默认 Python 与辅助模块门禁 |
| 5.4 | 后端 3×3 清单规模断言、工具 18 次真实同资源对照 |
| 5.5 | KbScanRuntimeServiceTests 的取消、瞬态导入错误、失去 attempt 不发布；TaskRetryPolicy/TaskDeliveryRecovery/TaskAttempt/TaskWorker 单测；独立队列重启/重复投递实测 |
| 6.1–6.4 | 独立 Compose 配置、完整构建、API、队列恢复、自动链、历史及权限记录 |
| 6.5–6.6 | 正式对接文档、联调夹具、双根严格验证和专属资源清理 |

## 边界

前端没有修改，当前用户测试环境没有更新。前端若合并目录名和路径，仍需按既有 API 精确路径填写；本轮不承诺解决 UI 的语义合并。没有调整内存上限、超时、报告存储架构或重写历史结果。完成验收后下一步为两个根分别 sync、archive，需用户发起；不自动 commit 或 push。
