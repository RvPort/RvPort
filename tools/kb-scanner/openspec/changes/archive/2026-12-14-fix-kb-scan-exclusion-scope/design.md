## Context

本文路径均相对仓库根。生产 CLI 由 StagedContextFactory 和 ProjectWorkspaceCollector 装配；源码收集与构建补充各一次 rglob/sorted 全量遍历。两个匹配器对 ./ 前缀不一致。正确 --exclude-path 在真实 CLI 中能把五个目录的 25 条发现缩减为一个文件的 5 条，但仍遍历排除目录；不能将所有性能问题归结于匹配失效。
后端同名 change 保持既有字段和任务身份，仅修清单剪枝；本工具根负责真正的遍历/目标集合/结果事实。源码有多语言正式前端，均应沿用同一 workspace 选择。

## Goals / Non-Goals

目标：单一排除语义、单次发现、进入子树前剪枝、编译上下文不复活目标、有界可追溯统计。
非目标：不改变检测/分类规则、Clang/GCC 知识集、编译器宏假定或资源上限；不分析 OS/内核/驱动迁移，不新增跨项目编排或外部服务，不重构整个分析内存结构。

## Decisions

### 1. kb-exclusion-v1 与跨语言规则向量

--exclude 继续表示逗号分隔目录名，--exclude-path 可重复传精确路径；--exclude 缺省 .git,build 保持不变，后端显式空值仍关闭这些缺省项。不新增隐式忽略目录。
目录名匹配任意层级目录段，大小写敏感，不匹配文件名；精确路径只从输入根匹配文件或目录子树。根目录自身不因名字匹配而被剪枝。
工具 CLI 规范化：trim、反斜杠转 /、移除开头 ./、合并重复内部 /、去末尾 /；拒绝 ..、绝对/UNC/盘符、控制字符、空或整根规则、glob *?[]、逗号拼接路径。目录名单段且不含逗号。后端 HTTP 校验不变，本工具按下述 CLI 限额执行。名字 255 字节、路径 4096 字节。CLI 空 --exclude 表示空集合；空白的 --exclude-path 是非法显式规则。
后端 PATHS 目录补集沿用现有参数；最终 CLI 集合最多 4096 条、128 KiB UTF-8，不截断。此总量包括 --exclude 内容与各 --exclude-path。
使用共享语义 JSON 向量而非共享运行时依赖；向量在两个独立根各保留一份并以内容 hash 校验相同。覆盖正反例、类型和参数编码。拒绝 glob，避免因 glob 引擎/平台差异引入未审计范围变化。

### 2. 共用可剪枝发现

引入纯策略对象与发现器，ProjectWorkspaceCollector 和 CppWorkspaceCollector 共用，不再为了构建输入第二次全树遍历。发现只在未剪枝目录中枚举条目；对子目录先按规范化相对路径匹配再进入。每个未剪枝目录只枚举一次，排序限于已见条目/授权清单，不累计排除子树内容。
同名目录排除、精确排除、范围外选择在后端的优先级一致；工具只消费后端派生路径补集，不新增 --include 入口。所有已支持语言、无扩展名已知头、构建文件、ASM 及隐藏目录均通过同一发现策略。
内部单文件入口也应用相同规则，不能绕过排除；CLI 目录输入约束保持现状。内部入口返回空授权集合时按空范围处理，不读取文件。
保留 stat/读取异常的真实阶段与降级规则。使用非跟随目录链接策略；不向链接目录递归。现有允许的根内文件链接需要同时检查词法路径和解析后的相对路径，任一命中排除则不得扫描，且不能越过根边界。根外路径诊断继续脱敏；发现/读取间文件变化应再次校验，不能将排除作为放宽安全规则的理由。
不采用全量 rglob 后过滤，也不通过删结果实现排除。保留 .git/build 当前 CLI 缺省与显式覆盖语义。

### 3. 授权扫描目标与依赖上下文分离

workspace.files 是唯一独立扫描目标清单。C/C++、构建及其他语言前端均从该清单路由；compile_contexts 可先读取固定数据库，但只能为授权 TU 发起解析与命令发现，不能使用排除 TU 的宏/编译参数污染其他目标。
编译数据库同时存在显式 --compile-commands 和源码内自动发现时使用同一目标过滤；数据库本身被当作外部增强输入不等于所有 entry 均获准扫描。源码目录中的编译数据库构建事实也必须按 entry 对应目标筛选。
允许范围内 TU 的解析器读取必要依赖头（项目根内安全文件及既有受控工具链头）；依赖-only 文件不成为独立扫描目标，不以它为主位置生成 findings，不纳入已扫描文件计数。关联证据可引用真实依赖位置且标明角色；没有依赖字节或可靠关系时保留 unknown，不把排除当作 RISC-V 支持证明。
不新建全量依赖扫描：现有解析器能够提供的依赖事实才统计，无法完整观察的依赖读取数量为 null。禁止任意宿主文件读取、远端请求或执行项目脚本。大规模依赖解析成本不属于本次内存架构优化。
构建脚本仍可保留指向排除文件的引用，但不能因该文件不在 workspace 就报它不存在或平台替代文件缺失；架构家族/selector 需显式保留范围限制。先在生产链审计调用点，只有实际违反边界的路径才修改。

### 4. 原协议中的范围投影

不替换 scan-result.json、scan-report.html、scan.log，不新增主输出。schema 2.0 为当前默认，1.0 兼容投影仍测试。summary.extensions[org.rvport.kb-scanner.scan-scope] 添加 version=kb-exclusion-v1、effectiveRulesDigest、两类最终规则数量与以下有界统计字段；既有 Entity/Evidence、稳定 ID 及知识集 generatedSet 引用保留。完整规则不在统计中重复展开。
发现统计采用扁平字段 visitedDirectoryCount、encounteredFileCount、prunedDirectoryCount、excludedFileCount、authorizedFileCount、excludedDescendantFileCount=null、discoveryComplete、unobservedRuleCount。prunedDirectoryExamples 最多 16 条，每条 512 字符，prunedExamplesOmittedCount 明确省略量。未观察命中不意味着不存在，可能被父规则遮蔽；不会为了统计进入子树。
execution 包含实际 attemptedFileCount、completedFileCount、failedFileCount、executionKnown，统计以相对文件去重；多语言和构建重复访问不能重复算文件。当前前端若不能可靠上报完成情况，相应值为 null 且 executionKnown=false，不复制 candidateFileCount 填充。
空授权目标允许合法零发现，limitations 表明 EMPTY_SCAN_SCOPE，不能解释为全项目无问题；用户明确缩小范围本身不强制 PARTIAL，但真正的枚举/解析缺口保持 PARTIAL/FAILED。
新统计只含范围事实，不把被剪枝内容包装为排除证明。Clang/GCC 生成知识事实不变，保留架构约束、未知宏和编译证据缺失语义。新的说明为双语，可复用已有文本渲染器。

### 5. 失败与限额

非法规则在扫描前失败，CLI 非零退出，通过既有 kb-diagnostic-v1 提供稳定原因 KB_SCAN_EXCLUSION_INVALID（不反射原始不可信字符串）；不得发布新成功制品。最终规则数量/字节超限同样确定性失败。
复用已有有界 stderr 协议和 fatal 预留，不逐文件刷排除日志。仅路径示例、计数和稳定原因对外公开，不能写宿主绝对路径/凭据/源代码。不改变默认 2 GiB/超时或把排除优化表述为解决所有 OOM。

### 6. 单测映射与规模验收

| 模块 | 隔离单元测试 | fake/mock 边界 |
|---|---|---|
| 排除策略、CLI/adapters/context | 两类规则、规范化、限制、缺省、坏输入、序列化 | argparse/context factory |
| 发现器、源码/构建 workspace | 每目录一次、剪枝零下探、授权集、单文件、异常/链接 | 文件枚举/stat/read seam |
| 编译数据库与前端路由 | 排除 TU 不调用 clang；所有语言同范围；依赖-only | fake libclang/parser |
| 构建引用/家族消费者实际受影响处 | scope-excluded 不冒充 missing、安全或已分析 | 固定图与 mock frontend |
| 统计/投影/诊断 | 真实计数、unknown、截断、空范围、双语、v1/v2 | fake stage results |
| 规模验收辅助脚本若新增 | oracle、失败状态、采集边界 | fake CLI/process/clock |

全部新改模块进入独立单元 inventory，统计包含未加载 kb_scanner/scripts/tools 自有代码；整体及受影响模块行/分支至少 90%，不放宽已有更严门槛。真实 parser/CLI 组件回归与单元分开记录。
规模夹具固定 1000 个授权文件，排除子树分别 1000/10000/100000 个文件；文件内容、种子和哈希固定。扫描阶段对剪枝子树目录枚举/文件 stat/read 为零，授权清单及 findings 稳定，每个访问目录仅枚举一次。注入文件访问计数作为确定性门禁；真实 CLI 同资源比较至少三次耗时/RSS，生成夹具成本不计入扫描时间。不能只用更快 wall time 代替功能或剪枝断言。
独立完整 Compose 联合验收由后端任务主导，工具保存引用和自身协议验证证据；绝不将根 Compose 构建通过替代工具隔离单测。

## Risks / Trade-offs

- [依赖头仍可被 parser 读取] → 对外说明排除独立目标与依赖上下文的区别，缺失时 unknown；不承诺编译器完全不触碰头。
- [链接/大小写导致跨平台差异] → 明确 POSIX 大小写敏感合同，词法+解析路径检查，Windows 输入仅归一分隔符。
- [改变范围统计口径] → 新对象版本化，既有历史 JSON 不重写，未知分母不补零。
- [旧前端输入混合] → 工具不猜测请求来源，后端保持精确路径；页面目录名框合并问题移出本轮。
- [目录数与真实扫描数混淆] → 分层统计、完整性标志、双语限制，fixture 检查导出与后端一致。

## Migration Plan

先发布工具测试和协议，接入同名后端 change 后同镜像联合验收。旧 --exclude/--exclude-path 合法语义保留，非法 glob 的显式拒绝属于校验收紧。不升级后端输入策略版本，工具范围信息通过现有可选扩展容器发布。
验收使用独立容器/网络/volume、CPU/内存上限，逐模块进行；保存日志和报告后清理临时资源，不清共享镜像缓存或其他工作负载。

## Open Questions

实际 DPDK 参数和根结构尚未验证，作为后续诊断证据而非实施前置。原生解析器无法完整统计依赖读取时采用 unknown，不能为观测而扩展解析器架构。
