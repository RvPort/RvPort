# 联合验收记录（2026-12-14）

## 结论与范围

仅修改 backend 与 tools/kb-scanner 的失败诊断链路，保持 dev。未修改前端、其他工具、远程或当前用户测试部署；内存优化、扫描算法、排除规则、结果分页和资源上限调整留待后续。没有 DPDK 原始运行数据，不能把本轮结论解释为 DPDK 性能问题已经修复。

证据根目录为仓库根下 `.migration-reports/kb-diagnostics-20261214/`，仅本地保存，不提交日志、运行数据、Compose 凭据及测试账户。本文中的工具测试证据也由工具独立 change 引用。

## 单元测试与覆盖率

| 范围 | 行覆盖率 | 分支覆盖率 | 结果 |
|---|---:|---:|---|
| 后端 Java 整体 | 96.505% | 91.867% | 默认 clean verify 成功；3,098 项、0 失败、0 错误、26 项既有可选数据库/外部环境测试跳过 |
| kb.runtime | 97.622% | 93.015% | 通过 |
| kb | 97.265% | 91.845% | 通过 |
| task | 97.782% | 92.857% | 通过 |
| worker | 97.109% | 93.775% | 通过 |
| 后端资源 Python 整体 | 98.099% | 96.163% | 332 项通过，既有逐文件门禁通过 |
| KB Scanner 自有源码整体 | 98.865% | 96.418% | 1,147 项隔离单元测试、336 项完整回归通过；全部既有独立模块门禁通过 |

Java 纳入未加载自有类，沿用生成 jOOQ 等既有排除，不新增业务排除。Python 纳入 agent-cli、agentruntime、analysis、bitcode 全量自有资源。工具 `--source=kb_scanner --branch` 纳入未加载模块；沿用已有 92 行 pragma/type-checking 等排除，本轮不新增排除。受影响工具模块明细见工具侧验收记录。

实际执行的主要命令（均在根目录调用 Docker，按模块顺序执行）：

```powershell
docker buildx build --builder rvport-local-builder --load --target unit-test -t rvport-kb-diagnostics-backend-unit-final:20261214 -f backend/Dockerfile .
docker run --name rvport-kb-diagnostics-backend-final-20261214 --memory=6g --cpus=2 -e MAVEN_OPTS=-Xmx1536m rvport-kb-diagnostics-backend-unit-final:20261214
# 镜像默认入口：mvn -B -s /opt/maven-cache/settings.xml -Dmaven.repo.local=/opt/maven-cache/repository clean verify
docker exec -e PYTHONPATH=/workspace/tools/memory-order-analyzer/python:/workspace/tools/kb-scanner rvport-kb-diagnostics-backend-unit-20261214 sh -c 'python3 -m coverage run --branch --source=agent-cli,src/main/resources/agentruntime,src/main/resources/analysis,src/main/resources/bitcode -m pytest src/test/python && python3 -m coverage json -o /tmp/backend-python-coverage.json && python3 -m coverage xml -o /tmp/backend-python-coverage.xml && python3 src/test/fixtures/check_python_coverage.py /tmp/backend-python-coverage.json'
```

最终保存点修复将当前 4 个 Java 文件复制到独立单测容器后，以 `docker start -a rvport-kb-diagnostics-backend-final-20261214` 再次执行默认 clean verify；当前源码 unit-test 镜像随后也重新构建。没有使用旧源码的报告证明最终修复。首次 Maven 依赖下载过慢，停止专属容器后复制另一独立单测容器的依赖缓存重跑；源码和门禁未改变。

最终报告：`backend-savepoint-verified.log`、`backend-savepoint-surefire/`、`backend-savepoint-jacoco.exec`、`backend-savepoint-jacoco/{jacoco.xml,index.html}`、`backend-coverage-summary.json`、`backend-python.log`、`backend-python-coverage.{json,xml}`。JaCoCo 实际 exec/XML 非空及整体/包级门禁均通过。

## 独立完整 Compose

专属项目 `rvport-kbdiagnostics-20261214`，专属 infra 网络、6 个数据卷及测试账号。API 29580、前端 29581，数据库和其他基础服务也使用独立端口。工作区仅使用 `/var/lib/rvport/kbdiagnostics-20261214/workspaces`。单测 2 CPU，后端 6 GiB/堆 1536 MiB，工具 5 GiB；运行服务按私有 override 设置 CPU/内存上限。未连接真实 SSH。

从根目录按 backend、frontend、minio、ai-executor 顺序执行完整构建，然后一次启动全部默认服务：

```powershell
docker compose -p rvport-kbdiagnostics-20261214 --env-file .migration-reports/kb-diagnostics-20261214/compose.env -f docker-compose.yml -f .migration-reports/kb-diagnostics-20261214/compose.override.yml build --builder rvport-local-builder backend
# 对 frontend、minio、ai-executor 分别执行同一 build 命令；最终后端修正后再次构建 backend。
docker compose -p rvport-kbdiagnostics-20261214 --env-file .migration-reports/kb-diagnostics-20261214/compose.env -f docker-compose.yml -f .migration-reports/kb-diagnostics-20261214/compose.override.yml up -d --wait --wait-timeout 240
```

所有默认常驻服务健康，执行器初始化服务正常退出 0。镜像身份、服务状态和日志在 `compose-images.txt`、`compose-services.json`、`acceptance-*-service.log`。构建日志 `compose-final-build-*.log`、`compose-savepoint-build.log`，最终启动记录 `compose-up-savepoint.log`。

验收夹具仅在独立 Worker 挂接：正常模式委托真实当前 CLI，故障模式注入信号、洪泛、坏输出；内存模式在真实 CLI 限额应用后尝试 3 GiB 分配。超时仅在验收 override 缩短为 20 秒，生产默认 1800 秒/2048 MiB 不变。PyPI 网络慢时仅在私有 build override 使用镜像源，依赖锁版本不变。首次启动时测试配置将离线和丢失阈值均设为 30 秒，被现有校验拒绝；改为 30/45 秒后完整启动成功。

## 业务与故障验收

| 场景 | 结果及证据 |
|---|---|
| 真实 1000 文件 CLI / API | 最终镜像正常完成；CLI 2,917 ms、stderr 393 字节；峰值 RSS 71,652 KiB（驱动记录子进程累计高水位，非每阶段值）；重启后再次完成 1000 文件扫描 |
| 固定样本 | 1000 个确定性 C 函数；SHA-256 `4d455cc22bd85da27617eb7a6a2718ba0617b91fbd810b5132397326cf95c918`；不是 DPDK 规模性能基准 |
| 内存/超时/强杀 | 明确 MemoryError → ANALYSIS_MEMORY_BUDGET_EXCEEDED；真实定时器 → KB_SCAN_TIMEOUT；SIGKILL/137 → ANALYSIS_PROCESS_TERMINATED，绝不猜测 OOM；各一次执行 |
| 结果异常 | 缺失、坏 JSON 分别返回具体错误码，零 findings、报告不可生成；启动失败、超限、原生 124、旧协议、坏协议由真实子进程/隔离单测覆盖 |
| 输出洪泛 | 每流超过 2 MB、无换行、凭据诱饵；持续排空、标记截断，仅安全摘要进入任务、扫描、日志下载、增量及 SSE |
| 事务导入 | 真实 PostgreSQL 40001 注入一次，实际 retry_count=1、2 个 tool runs 后成功；原失败 attempt 的 retryScheduled=true 保留；23514 确定性导入失败不重试、findings 原子回滚 |
| 诊断写入失败 | scan summary 拒绝写入，任务仍保留 MemoryError 原因；最终诊断事件拒绝写入，保存点回滚，任务仍 FAILED，已有 retryScheduled=null 不虚构调度 |
| 权限/查询 | 普通其他用户读取任务、日志、下载、扫描及项目 SSE 均 404；失败 API 与 summary.failureDiagnostics 一致，SSE 关联实际 diagnosticId/attemptId |
| 生命周期 | 取消得到 CANCELLED；停 Worker 入队、重启 API 后启动 Worker 自动完成；同一完成消息重投两次仍仅一个 tool run；执行中强杀 Worker 后明确 WORKER_LOST，随后正常扫描成功 |
| 有界与脱敏 | 公开诊断最大 1,673 字节；数据库断言/API/日志下载/后端日志无凭据诱饵；PostgreSQL 故障注入自身的服务端 ERROR 日志不属于公开诊断，其触发器文本是测试输入 |

证据为 `tool-acceptance.json`、`api-*.log`、`api-results.json`、`database-acceptance.log`。故障驱动、数据库触发器和断言均保存在同一私有目录，以防测试配置进入生产。

首次联调发现新增事件使用 WARNING 而数据库约束接受 WARN，导致任务终态事务回滚；已改正并增加 NESTED 保存点和单测，随后上述全量门禁及业务用例重跑通过。初次失败记录保留，不混作最终通过证据。

## 清理与交接

导出证据后仅删除本 change 专属 Compose、容器、卷、网络及不用的镜像；最终结果见 `cleanup.log`、`user-environment-unchanged.txt`。不执行全局 prune，不删除共享 builder。验收通过后仅准备 sync/archive，未自动同步、归档、提交或推送。

实际已删除 12 个专属服务/测试容器、6 个卷、1 个专属网络及专属镜像，测试工作区绑定目录内容已清空。原用户容器 ID 和镜像引用逐项一致。删除已经自动移除的旧镜像 ID 时 Docker 返回 No such image，最终枚举确认无专属资源残留。宿主机私有 `maven-cache/` 目录的递归删除被自动审批以 blocked by policy 拦截，保留在证据目录中；未绕过限制。共享构建缓存和基础镜像保留。
