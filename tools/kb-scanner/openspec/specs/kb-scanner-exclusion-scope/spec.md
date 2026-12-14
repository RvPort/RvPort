## Purpose

定义 KB Scanner 目录名与根相对路径排除的统一匹配、发现剪枝、编译及构建目标授权边界，确保范围统计真实有界，并规定单元覆盖率和规模验收要求。

## Requirements

### Requirement: 工具必须使用统一版本化排除策略
Scanner SHALL 使用 kb-exclusion-v1 统一源码、构建和各语言范围，保留 --exclude 的目录名语义及 --exclude-path 的根相对精确语义。目录名 SHALL 匹配任意层级目录段而非普通文件，精确路径 SHALL 匹配文件或目录子树，大小写敏感且不自动更换根。

#### Scenario: 目录名与路径不同
- **WHEN** 项目包含 drivers/a.c、nested/drivers/a.c、drivers_extra/a.c 和普通文件 drivers
- **THEN** 目录名 drivers SHALL 排除前两个目录的文件但不匹配普通文件；精确路径 drivers SHALL 只匹配根下目标及其后代

#### Scenario: 归一化与缺省
- **WHEN** 使用 ./vendor/simd/、反斜杠或重复内部斜杠的合法路径
- **THEN** 源码及构建输入 SHALL 使用同一规范化结果；CLI 缺省 .git,build 及显式空 --exclude 语义 SHALL 保持

### Requirement: 非法排除规则必须明确失败
Scanner SHALL 在开始扫描前拒绝 ..、绝对/UNC/盘符、控制字符、空/整根、glob *?[]、逗号多路径串和非单段目录名。最终 CLI 集合 SHALL 有 4096 条与 128 KiB UTF-8 上限，并执行名字 255/路径 4096 字节限制；不得静默截断。

#### Scenario: glob 不是字面成功
- **WHEN** --exclude-path 为 drivers/**
- **THEN** SHALL 非零退出，沿用有界诊断协议提供稳定非法规则原因及安全说明，不生成新的成功结果

#### Scenario: 输入超限
- **WHEN** 最终 CLI 规则数量或字节超限
- **THEN** SHALL 确定性失败，不遗漏末尾规则继续扫描，也不记录原始超长输入

### Requirement: 发现器必须在子树入口剪枝并共享清单
Scanner SHALL 共享一次源码/构建发现，排除目录不得被递归枚举、逐子文件 stat/read 或排序收集。每个未剪枝目录 SHALL 仅列举一次；所有语言及内部单文件入口 SHALL 遵守同一授权集合。

#### Scenario: 排除大型目录
- **WHEN** 固定 1000 个授权文件，排除子树分别含 1000、10000、100000 文件
- **THEN** SHALL 保持授权集合与发现结论一致，并证明扫描发现阶段没有进入排除子树

#### Scenario: 源码与构建一致
- **WHEN** ./drivers 指向同时有 .c 与 CMakeLists.txt 的目录
- **THEN** 两类文件 SHALL 同时被排除，不执行第二次全树遍历补入构建文件

#### Scenario: 内部单文件调用
- **WHEN** 非 CLI 的单文件收集入口命中排除
- **THEN** SHALL 返回空授权集合，不读取该文件绕过策略

### Requirement: 排除不得放松路径安全与失效诊断
Scanner SHALL 保留根边界和不可读输入的真实诊断，不跟随目录链接递归；允许的根内文件链接 SHALL 同时校验词法与解析路径的排除。MUST NOT 执行项目脚本或访问任意宿主文件。

#### Scenario: 链接别名试图绕过排除
- **WHEN** 未排除别名指向排除目标或根外文件
- **THEN** SHALL 不作为扫描目标；根外/不可读错误 SHALL 保留安全诊断，不发布完整安全结论

#### Scenario: 子树被规则剪枝
- **WHEN** 子树已在入口排除
- **THEN** SHALL 不读取内部链接或文件来计算数量，亦不改变上游源码快照完整性责任

### Requirement: 编译上下文与构建引用不得复活排除目标
workspace 授权集合 SHALL 约束源码前端、构建前端和 compile database entry；排除 TU 不得触发独立解析或命令发现，亦不得用其定义污染范围内目标。必要安全依赖上下文 SHALL 与目标区分。

#### Scenario: 数据库引用排除 TU
- **WHEN** 显式或自动发现的 compile database 同时含授权和排除文件
- **THEN** SHALL 只对授权 TU 发起富化/生成命令发现，独立 findings 主位置不得指向排除文件

#### Scenario: 保留目标包含排除头
- **WHEN** 范围内源码包含排除目录中的头
- **THEN** 已有安全解析允许使用必要依赖上下文，但 SHALL 标明依赖角色，不将该头计为已扫描目标；缺失证据 SHALL 保持 unknown

#### Scenario: 构建及架构家族引用
- **WHEN** 范围内构建文件引用被排除源码或家族成员
- **THEN** SHALL 保留原引用事实及 scope 限制，不据此断言该目标不存在、已分析或已支持目标架构

### Requirement: 结果协议必须保留真实有界范围事实
Scanner SHALL 保持 scan-result.json 现有 1.0/2.0 合同及固定制品名，通过已有 summary 扩展容器的可选范围命名空间 表达版本、最终规范化规则摘要及数量、发现/执行计数与双语限制。完整规则 MUST NOT 为统计而重复展开超出有界对象；知识集与检测结论规则 SHALL 保持不变。

#### Scenario: 剪枝后的未知数量
- **WHEN** 有目录被剪枝
- **THEN** excludedDescendantFileCount SHALL 为 null；目录计数不得代替文件数，无法可靠采集的 execution 数量 SHALL 为 null 且 executionKnown=false

#### Scenario: 空授权范围
- **WHEN** 所有可扫描文件均被用户排除
- **THEN** SHALL 产出合法零发现并记录 EMPTY_SCAN_SCOPE，不宣称全项目安全；用户主动排除本身不强制 PARTIAL

#### Scenario: 统计有界
- **WHEN** 排除或未观察到命中的规则较多
- **THEN** SHALL 限制示例最多 32 个和对象 32 KiB，记录 omittedExampleCount，不能截断数字/规则或逐子文件刷日志；未观察到命中不等于路径不存在

### Requirement: 工具必须通过独立单元覆盖与规模验收
工具 SHALL 为每个新增/修改自有模块登记隔离单测，统计未加载源码，整体及受影响模块行/分支至少 90%。真实 CLI、共享语义向量、1.0/2.0 投影及完整独立 Compose SHALL 单独验收。

#### Scenario: 交付证据
- **WHEN** 申请完成工具实施
- **THEN** SHALL 提交单元/组件分离结果、覆盖率、确定性剪枝断言、至少三次同资源真实耗时/RSS 对照和清理记录，不以旧镜像、旧报告或仅 wall time 宣称修复
