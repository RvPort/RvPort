# Git 软链接验收记录

对应后端 OpenSpec 变更 `support-git-source-symlinks`。操作在 `dev` 工作区、独立 Docker 资源中完成。[功能说明](git-source-symlinks.zh-CN.md) 包含用户可见行为及失败处理。

## 输入、失败复现与往返结果

- 使用 hnswlib 的真实镜像，固定 commit `ca426729609b3221563047ceb269cc1213e0d376`、tree `3ad7781b057e2758baf7507ba2fce4561417e4e1`。线上失败任务没有提供 commit，不能断言部署使用同一版本。所有业务验收仅从隔离网络内的 Git 镜像拉取。
- `python_bindings/setup.py` 是 `120000`，blob 为 `f8f80fc25438ba8cc37ac8d42b532ab2bdf88997`，目标原文为 `../setup.py`。原版镜像只加入新回归测试，复现 `ManagedSourceGit.entries` 拒绝对象。最终镜像以相同提交成功导入并原样物化，重新写树无差异，只改根 `setup.py` 时 diff 只有真实文件。通过 API 读取链接上下文也只得到目标原文。
- 合成夹具覆盖 4,000 个共享别名、300 层链的预算拒绝、缺失目标变为间接越界、环与未消费后缀、重复挂载、同内容不同目标、类型和权限、控制文件、目录替换、临时切换失败恢复。真实 tar 解包后逐条比对 readlink，再写入 Git，树不变。外部哨兵内容未写入补丁，越界链接检查在读取目标前失败。
- 结果目录为后端根下 `.migration-reports/syg01/`，仅本地保存。原始身份见 `hns.txt`，复现见 `before2.log`，最终固定版本及合成测试见 `final-real.log`，35 项全部通过。早期调试日志与最终门禁分开保存。

## 实际执行命令

从仓库根使用 PowerShell 调用 Docker。以下是本次命令的关键参数，省略重定向。独立网络、镜像卷、临时配置及密钥仅在验收期间存在，复跑需重新准备隔离资源。所有 Maven 编译、测试、Python 测试和覆盖率解析在容器内完成。

```powershell
$o = (Resolve-Path backend/.migration-reports/syg01).Path
docker buildx build --builder rvport-local-builder --load --target unit-test -t syg01-final:local -f backend/Dockerfile .
docker run --name syg01-final --network syg01-test --cpus 4 --memory 6g -v syg01-mvn:/opt/maven-cache syg01-final:local
docker cp syg01-final:/workspace/backend/target/site/jacoco "$o/final-jacoco"
docker cp syg01-final:/workspace/backend/target/surefire-reports "$o/final-surefire"
docker cp syg01-final:/workspace/backend/target/jacoco.exec "$o/jacoco.exec"
docker run --rm --network none --cpus 2 --memory 2g -v syg01-mvn:/opt/maven-cache syg01-final:local mvn -o -B -s /opt/maven-cache/settings.xml "-Dmaven.repo.local=/opt/maven-cache/repository" antrun:run@require-coverage-artifacts
docker run --rm --network none --cpus 3 --memory 4g -v syg01-mvn:/opt/maven-cache -v syg01-git:/data:ro -e RVPORT_TEST_HNSWLIB_SHA=ca426729609b3221563047ceb269cc1213e0d376 syg01-final:local mvn -o -B -s /opt/maven-cache/settings.xml "-Dmaven.repo.local=/opt/maven-cache/repository" "-Dtest=GitLinkImportTests,SourceLinksTests,SubmoduleTreeTests,SourceDeployExecutorTests" test
```

默认镜像入口执行 Maven `clean verify`。3,438 项，失败 0、错误 0、跳过 27。详见 `final.log` 和 `final-surefire/` 中 486 份 XML。JaCoCo 0.8.14 分析 1,183 个类，`jacoco.exec` 817,274 字节，`final-jacoco/jacoco.xml` 4,802,183 字节，HTML 入口 `final-jacoco/index.html`。在没有本次采集文件的独立容器中直接执行报告门禁，按预期非零退出并提示执行数据或 XML 缺失，见 `missing.log`。

统计采用 Maven 现有整体及 PACKAGE 门禁，包含未加载业务类，仅排除自动生成的 jOOQ 目录，第三方依赖不属于后端编译输出。按 JaCoCo 的 LINE、BRANCH 计数分别统计，未按单个文件或差异行计算门禁。

| Java 范围 | 行 | 分支 |
|---|---:|---:|
| 后端整体 | 34668/36023 (96.24%) | 17842/19469 (91.64%) |
| source.baseline | 2036/2077 (98.03%) | 1651/1816 (90.91%) |
| source.submodule | 270/280 (96.43%) | 269/277 (97.11%) |
| source.runtime | 391/411 (95.13%) | 180/196 (91.84%) |
| source.deploy | 565/583 (96.91%) | 216/232 (93.10%) |
| source.validation | 234/238 (98.32%) | 209/220 (95.00%) |
| ai.migration | 3238/3530 (91.73%) | 1466/1626 (90.16%) |
| kb.runtime | 1549/1578 (98.16%) | 1170/1271 (92.05%) |

Python 使用同一 unit-test 镜像创建隔离容器 `syg01-py`，无网络，2 CPU、2 GiB，设置 `PYTHONPATH=/workspace/tools/memory-order-analyzer/python`。容器内执行如下命令。

```sh
python3 -m coverage run --branch --source=src/main/resources/analysis,src/main/resources/bitcode,src/main/resources/agentruntime,agent-cli -m pytest -q src/test/python
python3 -m coverage json -o /tmp/coverage.json
python3 -m coverage report
python3 src/test/fixtures/check_python_coverage.py /tmp/coverage.json
```

342 项全部通过。生产 Python 整体行 1914/1950（98.15%），分支 857/890（96.29%）。受影响的 agentruntime 行 666/675（98.67%），分支 323/332（97.29%）。其中 report_review_sandbox.py 行 125/127（98.43%），分支 48/50（96%）。详见 `py.log` 和 `python.json`。

## 独立 Compose 与 API

```powershell
$argsDc = @('--env-file',"$o/check.env",'-f','docker-compose.yml','-f',"$o/check.yml",'-p','syg01')
$env:COMPOSE_PARALLEL_LIMIT = '2'
docker compose @argsDc build --builder rvport-local-builder
docker compose @argsDc up -d --wait --wait-timeout 240
docker compose @argsDc ps -a
docker compose @argsDc logs --no-color --tail 140
```

最终版本四个构建目标全部成功，单次启动全部默认服务。六个有健康检查的服务均 healthy，Worker 正常消费，AI 执行器预检退出码 0。首次空库初始化出现一次锁表尚不存在的查询日志，Liquibase 随后成功完成 154 条记录，锁已释放。见 `compose4.log`、`compose4up.log`、`services.txt` 和 `healthsummary.log`。

- 本次独立项目使用内部网络、专用卷、不映射宿主端口、不挂载 Docker socket。临时服务提供 Git 镜像、确定性模型响应与 SSH 模拟目标。AI 走 process 模式，使用真实 Codex CLI 与本地模型替身，不代表外部模型性能或动态执行器实机验收。两套环境都指向隔离 Linux 夹具，验证固定提交、目录、链接及程序输出，不验证真实 RISC-V 指令执行。
- 真实导入任务 `ec92e448-7f24-4283-8d38-ae2514164ab4` 成功。间接越界任务 `c9c2f89f-68fa-468d-9473-38f6eee19b13` 返回 `SOURCE_OBJECT_UNSUPPORTED`，工具摘要含 `FLATTEN`、`SYMLINK_OUTSIDE_PROJECT`、`120000`、`bad` 和 `retryable=false`，版本表中该项目为 0 条。见 `negative-final.txt`。
- 合成项目原始基线 `3a6b39a77f957ea7139968a6618ff5b244aedf36`。联调期间先后发现后端 KB 清单拒绝链接、进程沙箱拒绝源码链接。修复后扫描任务 `52c03c7d-a977-4c6c-9515-352aac9a99a4` 和普通报告任务 `22f821c0-6603-4037-a94c-2de265d31689` 成功。此前失败的 AI 尝试未推进基线或 head，工作区回到 READY。用原报告重新发起 AI 任务 `2683dd1a-abd3-4b7d-bbec-9ef0d560bf22` 成功，提交 `6c4f675124fb47a1a69812400ce947d7e6b2720e`。恢复运行工作树并用相同幂等键重放，操作 `40cfd379-3deb-4e6d-b4e6-658f11a8051d` 完成，头提交未重复推进。
- 人工保存产生 `c0a75ecb7d3742088db20b4f265776555ba877af`，保留原确认基线及 BASELINE_PENDING。双端构建均绑定 revision `5bdf1cb2-5881-419e-87d2-84737edd676a`，通过 `gcc alias/main.c -o app` 经目录和文件链接读取修复版本。两个自动化测试分别继承成功构建，重复请求返回原任务，输出均为 AFTER。运行工作树和两个部署目录各保留六个链接，包括回指、互环和断链。历史和最新提交中的 alias blob 一致。见 `gitflow.log`、`flow.log`、`links.txt` 和 `ai-links.txt`。

清理使用 `docker compose @argsDc down --volumes --remove-orphans`，按本次资源名删除夹具、测试容器、专用镜像、临时 Git 与 Maven 数据卷、网络和临时环境密钥。后端独立根执行 `openspec validate support-git-source-symlinks --strict`。
