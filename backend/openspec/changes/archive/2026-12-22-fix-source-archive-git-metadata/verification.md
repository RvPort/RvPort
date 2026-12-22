# 源码压缩包导入验收记录

本轮在 `codex/optimize-kb-result-and-report-storage` 进行。执行位置为仓库根，OpenSpec 操作在 `backend`。使用本轮工作树，包括原有未提交内容。未切换分支，未连接用户部署、外部 Git 服务或真实 SSH 设备。下列命令记录本次运行，专用配置和一次性凭据在验收后销毁。

## Docker 单元测试

旧实现配合新增的 `ArchiveMetadataTests`，根级、包装目录和非法包三个用例均失败。新实现三项通过。第一次全量测试无失败，但 `source` 分支为 188/209，未达到 90%。补测上传准备异常、登记失败和缺省路径，补充 ZIP 中央目录链接识别及测试，重新执行全量测试。没有更改门槛。

```powershell
docker build --target unit-test -t arc1222:verify -f backend/Dockerfile .
docker run --network arc1222 --name arc1222-check2 --memory=6g --cpus=3 arc1222:verify
docker cp arc1222-check2:/workspace/backend/target/jacoco.exec backend/.migration-reports/arc1222/jacoco.exec2
docker cp arc1222-check2:/workspace/backend/target/site/jacoco backend/.migration-reports/arc1222/jacoco2
docker cp arc1222-check2:/workspace/backend/target/surefire-reports backend/.migration-reports/arc1222/surefire-reports2
```

镜像默认 Maven `clean verify` 耗时 4 分 29 秒。3284 项，3257 通过，27 按条件跳过，0 失败，0 错误。JaCoCo 0.8.14 报告及 check 均分析 1160 个类，按编译后的自有代码统计，含未加载类，沿用项目对生成的 `cn/rvport/backend/jooq/**` 的排除。未更改 Maven 统计范围。另用独立容器执行 `mvn -B -s /opt/maven-cache/settings.xml -Dmaven.repo.local=/opt/maven-cache/repository antrun:run@require-coverage-artifacts`，产物缺失和空文件两次均如期失败。

| 范围 | 行覆盖率 | 分支覆盖率 |
|---|---:|---:|
| 后端整体 | 96.498% | 91.608% |
| cn.rvport.backend.source | 95.322% | 91.388% |
| source.archive | 95.238% | 92.690% |
| source.baseline | 98.314% | 91.099% |
| source.submodule | 96.739% | 97.436% |

## 独立 Compose 与真实接口

```powershell
$r='backend/.migration-reports/arc1222'
$dc=@('compose','--env-file',"$r/isolated.env",'-f','docker-compose.yml','-f',"$r/isolated.yml",'-p','arc1222')
$env:BUILDX_BUILDER='rvport-local-builder'
$env:COMPOSE_PARALLEL_LIMIT='1'
docker @dc config --format json
docker @dc build
docker @dc up -d --wait --wait-timeout 300
docker @dc ps -a
docker @dc logs --no-color
docker @dc down -v --remove-orphans
```

使用独立镜像标签、内部网络 `arc1222-infra`、七个专用卷、临时账号和临时密钥，未映射宿主端口。唯一宿主绑定为只读 PostgreSQL 初始化脚本。未挂载 Docker socket。前端、API、PostgreSQL、Redis、RabbitMQ、MinIO 健康，Worker 正常消费，执行器镜像自检退出 0。日志检查未发现服务启动失败或 ERROR/FATAL。两端构建在专用 SSH 容器的不同目录运行，使用原生 GCC 13 验证传输、编译和运行，不代表真实 RISC-V 硬件验收。

- 通过隔离客户端使用 CSRF 与 multipart 真实上传普通包、含管理数据和本地修改的包。只向隔离 Git HTTP 镜像开放精确来源。依赖 dep 和 leaf 的分支均已到 B，父树锁定 A。核对首次提交无父提交，五个文件内容摘要与原包及锁定版本一致，无 Git 管理路径和被展开的声明。
- 只改上传配置后重复上传，提交、源码版本及基线代次不变。编辑租约会推进工作区并发版本。变更普通文件产生候选，显式确认后切换基线。仅含管理数据、路径逃逸、无锁定、规范化冲突、缺失相对基址、文件超限和请求不存在的锁定 SHA 都被拒绝，未污染当前源码。
- 项目 `e1b5b639-c084-4950-806f-c4a77af89139` 的 KB 扫描、普通报告、人工修改嵌套头文件及手动确认通过。编辑时并发上传返回 `SOURCE_WORKSPACE_EDITING`。两端部署均使用确认版本 `1f470638-7280-445a-8747-61e2643ae9b9`，构建脚本检查无管理文件、保留本地文件和修复内容，编译运行成功。再次读取首个提交并核对原始内容。项目事件包含 2 次提交更新、3 次基线更新，导入记录均有终态。
- Git 同步回归中，测试主库分支 B 因生成夹具时删除了 gitlink 并保留声明，按预期被拒绝。将本地夹具分支 pinned 指向含 gitlink 的父提交 A 后同步成功，访问记录覆盖三层，登记了 Git 来源。没有放宽原校验。

## 证据位置

本机 `backend/.migration-reports/arc1222/` 下保留 `red2.log`、`verify2.log`、`gate.log`、`jacoco.exec2`、`jacoco2/jacoco.xml`、`jacoco2/index.html`、`surefire-reports2/`、`compose-v2.log`、`up.log`、`health.txt`、`api-new4.log`、`api-kb.log`、`api-flow.log`、`api-sync.log`、`fixture-access.log`、`source-events.txt`、`down.log` 和 `removed.log`。这些本地证据不进入公开源码。
