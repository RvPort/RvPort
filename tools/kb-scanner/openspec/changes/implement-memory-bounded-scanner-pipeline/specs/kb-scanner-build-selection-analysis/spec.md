## MODIFIED Requirements

### Requirement: 构建工作区必须安全且确定地发现受支持输入
正式 Build Workspace/Frontend SHALL 在 ScanContext 的输入和排除边界内发现 Make、Autoconf（包括 config.guess）、CMake 源码（CMakeLists.txt 与普通 .cmake）、Meson 源码（meson.build）、已有 CMake/Meson/CTest 机器产物、compilation database 与 RPM spec 输入，并 SHALL 按规范化项目相对路径和输入 kind 确定性排序；它 MUST NOT 跟随逃逸 workspace 的路径或执行发现到的文件。Scanner SHALL 仅复用现有输入目录和编译数据库；除可选 RV 参数外 MUST NOT 新增 manifest、传参或读取远端构建目录。CMake 源码 SHALL 路由到独立源码 adapter，不与机器 JSON 混淆。源码和构建收集 SHALL 共用 kb-exclusion-v1 与一次可剪枝发现，在进入排除子树前停止；任何构建/数据库关联 MUST NOT 重新引入排除的独立扫描目标。

#### Scenario: 项目包含多类构建输入
- **WHEN** workspace 同时包含 C/C++、Makefile、configure、config.guess/config.sub、CMakeLists.txt、普通 .cmake、CMake File API reply、Meson introspection 和 RPM spec
- **THEN** composite workspace/frontend SHALL 把各输入路由到对应正式 adapter
- **AND** C/C++ 文件 SHALL 继续由既有 C/C++ Frontend 处理

#### Scenario: 构建路径逃逸 workspace
- **WHEN** symlink、include 或机器产物绝对路径指向 workspace 外部
- **THEN** scanner SHALL 拒绝读取该目标并产生结构化 Diagnostic
- **AND** 稳定 Entity/Evidence identity MUST NOT 包含机器绝对路径

#### Scenario: 构建文件位于排除目录
- **WHEN** 目录名或规范化精确路径规则命中含 CMake/Make/RPM/数据库的子树
- **THEN** SHALL 在发现入口剪枝，不在补充构建清单时再次遍历；范围内文件的关联引用 SHALL 标记范围限制而非复活排除目标

#### Scenario: Meson 条件配置
- **WHEN** meson.build 为不同目标设置不同宏
- **THEN** SHALL 静态解析受支持的字面量和参数，保留目标与条件，动态值为未知，禁止跨目标污染或执行脚本

## ADDED Requirements

### Requirement: 独立工具可选 RV 输入
Scanner SHALL 支持可重复 --rv-arg，仅接受 RV64 的 -march= 与 -mabi=，按设计限制长度、数量和一致性。预留只读数据接口，不访问探测机器。
#### Scenario: 显式参数
- **WHEN** 指定 riscv64 和兼容参数
- **THEN** SHALL 归一化同值，标记外部来源并进入上下文身份，原始构建证据保持独立
#### Scenario: 缺省或非法输入
- **WHEN** 未提供参数或存在非法、冲突、越界参数
- **THEN** SHALL 在缺省时沿用原入口且不臆造目标特性，在非法时解析前安全拒绝
