# KB 扫描阶段进度联验

## 范围与单元测试

仅修改 KB Scanner 和后端，公共任务进度接口保留旧调用。页面对接、独立长任务配置和回退见[对接说明](../../../../docs/kb-scan-progress.md)。工具协议及 V2/V3 对照见[工具验收记录](../../../../../tools/kb-scanner/openspec/changes/archive/2026-12-22-add-kb-scan-progress-and-timeout-handling/verification.md)。

| 生产模块 | 主要单测和验证点 |
|---|---|
| kb | KbScanServiceTests 校验任务输入与时限配置 |
| kb.runtime | KbProgressTests 校验共享协议、丢弃、分段进度、节流和预警，KbScratchTests 验证跨进程锁、截止、慢写、排空、恢复与隔离，KbScanRuntimeServiceTests 验证执行、发布和异常 |
| worker | DefaultTaskExecutionContextTests 校验进度、日志、执行身份、取消和迟到事件 |
| task | TaskServiceTests 校验取消时的领域终态，TaskEventRepositoryTests、TaskEventServiceTests 与既有 SSE 控制器测试校验双语持久化、提交后广播、权限和游标 |

从仓库根目录执行。最后一次构建期间调整的 KbScratch 源码和测试在 Maven 编译前通过 docker cp 同步到隔离容器，运行记录含 10 项 KbScratchTests。复跑时镜像直接包含最终工作树。没有添加测试过滤或修改质量门槛。

```powershell
docker build --target unit-test -f backend/Dockerfile -t kbp22-backend:unit .
docker network create kbp22-unet
docker run --name kbp22-unitb --network kbp22-unet --cpus 2 --memory=6g kbp22-backend:unit
```

最终运行 3303 项，3276 通过，0 失败，0 错误，27 项因未启用数据库、外部来源或独立集成环境而跳过。JaCoCo 实际采集通过，报告存在性门禁通过。统计全部编译后的自有生产类，包含未加载类，按 pom 排除自动生成的 `cn/rvport/backend/jooq/**`，第三方依赖和测试类不属于生产输出。行、分支分别按包统计，均达到 90%。

| 范围 | 行 | 分支 |
|---|---:|---:|
| RvPort Backend | 33974 / 35199（96.52%） | 17545 / 19137（91.68%） |
| kb | 1388 / 1438（96.52%） | 830 / 918（90.41%） |
| kb.runtime | 1537 / 1566（98.15%） | 1174 / 1275（92.08%） |
| task | 2134 / 2176（98.07%） | 762 / 820（92.93%） |
| worker | 1248 / 1287（96.97%） | 469 / 500（93.80%） |

报告保存在后端本地忽略目录 `.migration-reports/kbp22/`。verify2.log 为最终门禁，bcov.csv、bcov.xml、jacoco.exec 为 JaCoCo 结果，final-surefire 目录含 Surefire 原始报告。较早的调试和定向测试日志不计入上述结果。

## 独立 Compose 联验

从仓库根执行。下列为本次实测命令，专用环境文件和覆盖文件随环境销毁。重建同类环境时应重新准备独立配置。使用 kbp22-infra 内部网络及项目专属卷和账号，不映射宿主端口、现有工作目录或 Docker 套接字。API 和 Worker 均设置 RVPORT_KB_SCAN_TIMEOUT_SECONDS=10800、扫描协议 3.0，并发上限为 2。为缩短失联演练，仅在独立 API 将失联巡检周期设为 15 秒。临时进程入口在真实场景直接执行镜像内的 Scanner，在故障场景模拟无响应及不响应 TERM 的子进程。

```powershell
$r = 'backend/.migration-reports/kbp22'
$env:COMPOSE_PROJECT_NAME = 'kbp22'
$env:COMPOSE_PARALLEL_LIMIT = '1'
$cf = @('compose','--env-file',"$r/kbp.env",'-p','kbp22','-f','docker-compose.yml','-f',"$r/isolated.yml")
docker @cf build
docker @cf up -d --wait --wait-timeout 300
docker @cf ps -a
docker @cf logs --no-color
docker @cf down -v --remove-orphans
```

下载 LLVM 时首次 DNS 超时，重试通过版本和摘要校验。全部四个镜像构建成功。最终环境一次启动成功，API、前端、PostgreSQL、RabbitMQ、Redis 和 MinIO 健康，前端首页 HTTP 200，Worker 消费正常，执行器准备容器退出码 0。服务日志包含故障注入预期的超时与失联记录，未观察到进度写入或目录回收告警。

| 场景 | 实测与结论 |
|---|---|
| 真实扫描 | 120 个含 AVX 调用的 C++ 文件，任务运行 53.57 秒，产出 9,542,718 字节，发布 2,040 条发现。实时 SSE 到达时刷新任务详情得到 RUNNING、16%、加载知识库和 RSS。共 47 条进度，35% 先后显示分析证据、证据图、建立索引和完成索引，未提前宣告父阶段完成。 |
| 日志与重连 | 日志分页返回 50 条，日志流 51 条含 terminal。用第 9 条进度和第 7 条日志各自的数字游标补发，与完整事件的剩余部分逐条一致。其他账号读取任务、项目流、日志、日志流均返回 404。 |
| 入库与终态 | 以首个任务事件为零点，8.635 秒开始导入，53.237 秒保存制品，53.484 秒发布，53.662 秒确认已导入，53.689 秒成功。75% 到 85% 相隔 44.602 秒，导入阶段只有里程碑，本次未优化耗时。 |
| 兼容 | 移除进度及托管目录变量，再执行真实 CLI，只有 5、10、15、75、85、92、95 和成功 100，耗时 2.59 秒。未伪造工具阶段。 |
| 截止与强杀 | 新任务预算为 10,800 秒。暂停独立 Worker，在隔离数据库将一条排队任务快照设为 4 秒后恢复，17% 时预警一次，最近阶段为 frontend。子进程忽略 TERM，宽限 5 秒后强杀，实测 9,003 毫秒、退出码 137、KB_SCAN_TIMEOUT，无重试、无结果。缺失和非法预算的回退由单测覆盖。 |
| 取消和隔离 | 两个任务各持有一个私有目录。无进度的任务在 30 秒时显示等待反馈。取消后只清理自身目录，另一任务保持运行。单独取消排队任务也通过。两者任务与扫描记录都立即为 CANCELLED。 |
| 进程失联 | 强杀独立 Worker 并将其测试心跳置为过期，巡检后任务 FAILED、原因 WORKER_LOST。确认失租后启动 Worker，启动检查时目录已回收，重投不重复领取。重启后真实扫描再次成功。 |
| 存活但失租 | 暂停独立 Worker 并使测试心跳过期，确认失租后恢复。任务保持 FAILED、17%，旧进程在下次写入校验时停止，约在判定失联后 24 秒回收，未追加迟到进度，最终目录为空。 |

联验中修复了取消后领域记录延迟、父阶段提前完成和容器重挂载导致设备号变化时的目录误保留。仅在当前挂载内比较设备号，跨重启校验私有根、执行目录和标记文件的 inode、名称、权限、锁、进程和数据库租约。身份不明时保留目录。未使用真实业务项目或远程数据，未进行性能对照。

同一报告目录中的 built.txt、release-up.log、health.txt、health-log.txt、real.log、timeline.txt、auth.log、legacy.log、timeout.log、cancel.log、orphan-status.log、restart.log、lease.log、tasks.txt、empty.txt 和 teardown.log 记录联验结果。已移除本次专用容器、网络、卷、镜像、测试脚本及临时配置。
