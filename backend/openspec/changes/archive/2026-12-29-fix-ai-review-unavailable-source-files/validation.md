# AI 复核不可浏览源码验收记录

## 验证范围

在 `dev` 的后端目录实施 [任务清单](tasks.md)，Kiri 本地独立项目 `ars91-int`。验证用四组同路径合成字节及独立 Git 仓库，不读取故障环境的项目或凭据，不声称得知实际编码。没有改前端、工具、公共 Compose 配置、数据库结构、历史报告和浏览协议。

## 输入及故障边界

- 旧版加混合输入的红灯用例在 `ReportAiReviewRuntime.runViaExecutor` 第 86 行重现空 ID 下载。模拟服务返回空资源引发空指针，故障环境是实际服务的 `ARTIFACT_NOT_FOUND`。修复后的同场景断言只打开一份有效制品且模型收到全部投影项。
- 仅在不可浏览的 `INVALID_UTF8`、`BINARY_FILE` 上恢复固定对象。已知二进制签名优先，随后检查最前 8192 字节。宽字符需偶数文件长度、严格解码且无非法控制字符。无 BOM 时至少 1/6 的样本字节位于同一奇偶侧的 NUL，另一侧无 NUL，至少两个可打印 ASCII 字符。短二进制字典样本能偶然解码，故不能只依赖解码成功。其余非空样本异常控制字节超过 2% 判二进制，可打印 ASCII 与常用空白合计至少 20% 视作可能文本，余者记不确定。阈值用于轻量判型，无法保证纯非 ASCII 文本和任意二进制的精确识别。空文件允许交付。
- 单文件 10 MiB 含边界，流读取另设上限加一字节。原样提供文件并登记摘要，保留 BOM 和换行。既有浏览制品校验项目、版本、文件键、类别、字节数和 SHA-256。特殊文件的明确结论要求引用可与原锚点严格解码文本或独立固定扫描正文比对的证据，短于 4 个字符或包含替换符的引用不单独采信。不能核验时仍保留原发现。模型漏项、重复、非法枚举及执行器失败均不得作为复核成功发布。
- 只有报告模式传入可信只读用途，强制使用共享工作目录对应的宿主路径，禁止挂载源覆盖。首次实测发现通用执行器实时日志包含模型工具事件，已为报告任务关闭该原始流的文件及日志转发，保留准备统计、实际退出结果和错误码。迁移与独立增强保持原有行为。

## Docker 验证

在仓库根运行。下列命令记录本次专用资源名，项目清理后需要重新创建独立网络和测试环境变量。所有运行数据和凭据均排除在公开源码外。

```powershell
$o = (Resolve-Path backend/.migration-reports/ars91).Path
docker network create ars91-unit
docker buildx build --builder rvport-local-builder --load --target unit-test -t ars91-final:local -f backend/Dockerfile .
docker run --name ars91-final --network ars91-unit --memory=6g --cpus=3 ars91-final:local
docker cp ars91-final:/workspace/backend/target/surefire-reports "$o/"
docker cp ars91-final:/workspace/backend/target/site/jacoco "$o/"
docker cp ars91-final:/workspace/backend/target/jacoco.exec "$o/"
docker network create --internal ars91-int-infra
docker network create --internal ars91-model
$d = @('--env-file',"$o/check.env",'-p','ars91-int','-f','docker-compose.yml','-f',"$o/check.yml")
docker compose @d build --builder rvport-local-builder
docker compose @d up -d --wait --wait-timeout 240
docker compose @d ps -a
```

镜像默认入口执行 `mvn -B -s /opt/maven-cache/settings.xml -Dmaven.repo.local=/opt/maven-cache/repository clean verify`。默认独立测试不传外部数据库等可选验收变量。JaCoCo 0.8.14 校验完整产物目录，含未加载的自有生产代码，排除既有 jOOQ 生成类，第三方 JAR 不计入。未改 pom 或降低已有包及类门槛。另在独立 PostgreSQL 上启用 `RVPORT_REPORT_REVIEW_DB_TEST=true`，提供本次专用连接的三个 `RVPORT_MIGRATION_TEST_*` 变量，在测试镜像执行 `mvn -B -o -s /cache/settings.xml -Dmaven.repo.local=/cache/repository -Dtest=ReportReviewDatabaseTests,ReportQueryDatabaseTests test`，6 项通过。附加测试不并入默认覆盖率。

最终默认单测共 3455 项，3428 项通过，失败和错误均为 0。27 项由环境条件跳过，包含上述另行执行的 6 项数据库测试。实际加载非空 jacoco.exec（818278 字节），报告及检查均分析 1188 个类。以下为默认测试的包级覆盖率，未将附加验收合并进来。

| 范围 | 行 | 分支 |
|---|---:|---:|
| 后端整体 | 35015/36378（96.25%） | 18170/19837（91.60%） |
| report.review | 2635/2789（94.48%） | 2127/2354（90.36%） |
| ai.enhancement | 446/455（98.02%） | 227/248（91.53%） |
| ai.migration.executor | 414/451（91.80%） | 261/288（90.63%） |
| artifact | 409/446（91.70%） | 147/162（90.74%） |
| kb | 1394/1444（96.54%） | 829/916（90.50%） |
| worker | 1252/1291（96.98%） | 474/506（93.68%） |

门槛按项目整体、包和 pom 指定类验收。单个文件仍有未覆盖分支，例如 ReportAiReviewRuntime.java 为 29/34，ReportEvidenceCheck.java 为 62/69。

## 独立业务验收

使用专用测试账号及个人 REPORT_AI_REVIEW 绑定，执行器镜像由同次 Compose 构建并通过启动自检。真实 Worker 通过 Docker 创建一次性执行器，实际运行 pi 并加载镜像自带技能，模型端为隔离网络内 OpenAI 兼容测试服务，调用 bash 工具在容器中用 Python 3 验证最终提示、各挂载的只读标志、真实写入被拒绝、输入摘要、解码及逐项返回。可控模型返回 uncertain，用于核对调用与发布链路，没有调用真实外部模型或验证其判断质量。所有入口均有一份可扫描的 main.c。

| 同类项目 | 特殊文件 | 验证结果 |
|---|---|---|
| pffft | greenffts/tests/TimingCode/fftTiming.c | GB18030 注释原字节，容器内读到“计时” |
| concurrentqueue | tests/relacy/relacy/relacy/stdlib/windows.hpp | Windows-1252 注释原字节，读到 café |
| lz4 | tests/data/goldenSamples/dictID.bin | 非法 UTF-8 二进制跳过 |
| libdivide | test/divlu_fuzz_inputs/seed0 | 无后缀二进制跳过 |
| 混合 Git | 上述四项加文件链接、目录链接、断链和循环链接 | 9 项中普通制品 1、原文 2、跳过二进制 2、跳过链接 4 |

四组样本使用 ZIP 上传，混合组来自独立网络内的 Git HTTP 服务。每个项目只运行一次 KB_SCAN。首次普通报告和增强报告均生成成功。更新日志处理后，以相同 Compose 项目执行完整构建及一次 `up -d --wait`，复用五份已入库快照再生成五组普通和增强报告，每份 5 项，10 次任务均成功，新的增强任务全部 0 重试。对比 `source_revision_manifests` 的内容摘要保持一致。逐份回查历史和复核条目，任务日志中工具事件、内部挂载路径和测试凭据的命中数均为零。

在 Git 夹具首次搭建时，静态 HTTP 服务指向了非裸工作树，Git info/refs 返回 404。改为独立裸仓并执行 `git update-server-info` 后导入成功。仅为本次本地夹具修正。六个配置健康检查的服务均 healthy，Worker 无独立 healthcheck，以容器 running、启动日志及实际消费验证，执行器自检退出码 0。

- 仅对独立测试库的普通源码制品临时设置不存在的对象键并还原。结果 ARTIFACT_OBJECT_NOT_FOUND，SOURCE_PREPARE，1 次执行，0 重试，无发布。单测另覆盖缺 ID、缺记录、越权、摘要不一致、来源不可验证、取消及失租。
- 隔离对象存储代理仅对源码 GET 注入 HTTP 503。首次 4 个 SDK 请求失败，Worker 第 2 次执行成功。持续失败时共 3 次执行，2 次重试，以 REPORT_SOURCE_STORAGE_FAILED 终止。通过 task_runtime_handles 核对实际尝试次数。取消、失败均 NOT_PUBLISHED，保留先前报告。普通报告、旧版固定清单复用无需再次扫描。
- 在执行器运行中请求取消，任务实际停止且未发布。此时 Worker 出现一条 RabbitMQ `Stopping container from aborted consumer` 日志。未重启 Worker，之后的暂时故障复试任务成功，持续故障的任务按上限结束。检查时当前 Worker 的取消队列及默认任务队列各有 1 个消费者，积压和死信为 0。旧 Worker 的专用取消队列为空。该日志的触发机制尚未单独定位，本次没有修改 RabbitMQ 监听器。
- 验收记录位于本机 `backend/.migration-reports/ars91/`，包括 `red-actual.log`、`focus3.log`、`final.log`、`surefire-reports/`、`jacoco.exec`、`jacoco/index.html`、`coverage.txt`、`dbtest.log`、`compose-final.log`、`up-final.log`、`rerun.log`、`audit-final.txt` 及脱敏统计。测试环境使用独立标签、卷和内部网络，无宿主端口映射。测试后执行 `docker compose @d down -v --remove-orphans`，按名称清理临时资源和测试凭据。

## 追加验收记录（分批复核与输出上限）

本轮同步更新了根目录 Compose 的后端配置及环境变量示例。原有源码准备验收记录对应追加配置前的实现。两次追加验收均使用独立 Kiri 项目、真实执行器和本地可控模型，未调用外部模型。

- `batopt74-int` 在分批关闭时一次复核 80 条。改为每批 64 条并关闭输入软阈值后分成 64 条和 16 条。第二批缺少输出触发重试，首批从已验证检查点恢复，最终 80 条全部发布。
- `batout256-int` 从仓库根目录执行 `docker compose build` 和 `docker compose up -d --wait`。readiness 返回分批关闭、输出上限 268435456 字节。模拟模型驱动执行器写出 50074001 字节，80 条单批报告发布为 CURRENT。这项测试复现了 hnswlib 的文件大小，不代表真实模型对原项目的判定。
- Docker 的 `unit-test` 目标执行 `mvn -B clean verify`，3463 项测试，27 项跳过，0 失败、0 错误。单测独立覆盖 218 条约 48 MiB 的单批输出、等于上限与超出 1 字节。JaCoCo 行和分支覆盖率分别为后端整体 96.27% 和 91.64%，报告复核 94.85% 和 90.72%，配置 100% 和 94.55%。
- 本机记录在 `backend/.migration-reports/batopt74/ai-progress.log` 和 `backend/.migration-reports/batout256/` 下的 `final.log`、`jacoco/index.html`、`flow0.log`、`model.log`。独立资源已清理。另按用户要求更新本地 API 和 Worker，保留本地分批关闭，仓库默认开启。
