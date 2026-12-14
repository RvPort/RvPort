# 验收计划与执行入口

实施及验收已完成，实际资源名称、命令与结果以 [实施验收记录](verification.md) 为准。以下保留提案时的验收方案，示例名称不替代实际执行证据。

计划创建于提案阶段；实际命令、通过结果及报告位置见 [实施验收记录](verification.md)。提案阶段只进行文档/JSON/OpenSpec 校验。以下命令为实施后的验证入口，不能据此标记测试已通过。两个根共 51 项任务：工具 24 项先完成协议，后端 27 项随后接入。

## 工作目录和资源

所有 Docker 命令从仓库根执行；两个 OpenSpec 命令分别在 backend 与 tools/kb-scanner 下执行。构建和测试依次按模块运行，使用受限 builder、容器 CPU/内存和专属 volume。不得连接既有用户数据库、真实 SSH 或远程环境。
验收配置、日志和报告使用 backend/.migration-reports/kb-exclusion/ 与 tools/kb-scanner/.migration-reports/kb-exclusion/；不提交凭据、运行数据或庞大报告。生成的辅助脚本如属自有执行代码，必须在所属根内登记并补单测。

## 工具默认验证入口

```powershell
docker build --target kb-scanner-test -t rvport-kb-exclusion-tool:local -f tools/kb-scanner/Dockerfile.test .
docker run --name rvport-kb-exclusion-tool-unit --network none --memory 6g --cpus 2 rvport-kb-exclusion-tool:local
```

沿用 tests/run_container_tests.py 的默认门禁，并实际执行全量独立单元覆盖入口 tests/run_source_chain_unit_tests.py（实施时核对其参数和统计范围）。导出模块门禁、全量 coverage JSON/XML、case 数和行/分支分子分母；不能只引用组件回归数。工具根可补充可重复入口，但不能在规划中声称尚不存在的脚本可直接运行。

## 后端默认验证入口

```powershell
docker build --target unit-test -t rvport-kb-exclusion-backend-unit:local -f backend/Dockerfile .
docker run --name rvport-kb-exclusion-backend-unit --network none --memory 6g --cpus 2 -e MAVEN_OPTS=-Xmx1536m rvport-kb-exclusion-backend-unit:local
docker cp rvport-kb-exclusion-backend-unit:/workspace/backend/target/surefire-reports backend/.migration-reports/kb-exclusion/surefire-reports
docker cp rvport-kb-exclusion-backend-unit:/workspace/backend/target/site/jacoco backend/.migration-reports/kb-exclusion/jacoco
docker cp rvport-kb-exclusion-backend-unit:/workspace/backend/target/jacoco.exec backend/.migration-reports/kb-exclusion/jacoco.exec
```

入口执行默认 Maven clean verify，不跳过失败的单测/门禁。若实际 Maven 离线依赖不全，只调整独立构建缓存/依赖准备，不改为跳过测试。
执行后端资源 Python 全量单测及覆盖率入口，若没有 Python 改动也不得把旧报告冒充本次默认验收。Java JaCoCo exec/XML 必须真实存在且包含自有类；删除报告的受控实验必须导致汇总门禁失败。

## 确定性与规模门禁

| 场景 | 必须满足 |
|---|---|
| 任意层级目录名 / 精确路径 | 与 contract-vectors.json 相同；两根 JSON hash 相同 |
| ./drivers 中源码和构建文件 | 同时排除，非法 glob 明确拒绝 |
| 包内顶层目录、大小写、前缀近似 | 不自动更换根、不扩大匹配 |
| PATHS 与排除重叠 | 排除优先，祖先可达，补集有界 |
| 隐藏目录、链接别名、根外路径 | 不越界，不因剪枝放松上游安全责任 |
| 编译数据库及依赖头 | 排除 TU 不调用 parser、不产生命令发现；依赖上下文不冒充独立扫描 |
| 1000 授权文件 + 1000/10000/100000 排除文件 | 授权集与发现稳定，发现阶段不触碰子树，未剪枝目录单次枚举 |
| 空范围 / 真实失败 | 零发现附范围限制；真实缺口不伪装完整成功 |
| 历史/自动链/重试 | 身份和范围固定，旧 JSON/摘要可读取，其他分析器不变 |

使用固定种子、内容 hash、当前源码版本和镜像 digest；生成夹具耗时与扫描耗时分开。真实 CLI 同 CPU/内存至少三次记录 elapsed、peak RSS、枚举与发现计数；测试 spy 的确定性访问断言为硬门禁，真实耗时只作补充证据。若新辅助脚本负责门禁，补成功、失败和缺报告单测。

## 完整独立 Compose

实施时先创建并审核专用 acceptance.env 和 compose.override.yml，包含全部基础服务的隔离卷/网络/端口、独立镜像名、源码/对象存储路径及有限资源。不得复用当前 .env 的凭据或卷；不得改根 Compose 源码。下列文件是实施任务产物，目前尚未创建：

```powershell
docker compose -p rvport-kb-exclusion-acceptance --env-file backend/.migration-reports/kb-exclusion/acceptance.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml config
docker compose -p rvport-kb-exclusion-acceptance --env-file backend/.migration-reports/kb-exclusion/acceptance.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml build
docker compose -p rvport-kb-exclusion-acceptance --env-file backend/.migration-reports/kb-exclusion/acceptance.env -f docker-compose.yml -f backend/.migration-reports/kb-exclusion/compose.override.yml up -d --wait
```

完整构建按服务顺序和资源限制执行，一次 up 启动全部默认服务。真实 API 运行合法/非法请求、工具两种规则、API 原精确路径及 PATHS、空范围、compile database、多语言、大子树、报告来源、任务/SSE、历史、恢复与跨账号拒绝。检查工具输出主位置、固定身份与后端统计一致；不连接真实模型/SSH，只用本地受控 fixture 覆盖 AI 输入限制传递。原请求行为与工具 CLI 两类语义分别验收，不把前端未改的事实隐藏掉。
导出日志/覆盖率/镜像/任务证据后，仅删除该前缀专属容器、网络、卷和无用镜像；按资源实际标签核对归属，不清共享缓存。记录测试前后用户容器 ID/镜像/卷未变化。

## 最终证据和规格验收

两个根各自新增 verification.md，逐项映射任务到执行证据。执行 openspec validate fix-kb-scan-exclusion-scope --type change --strict；分别检查变化根、接口字段、共同向量与相对链接。所有实现和质量验收通过才提示 sync/archive；本提案未授权自动进入实施阶段。
