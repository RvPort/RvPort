## MODIFIED Requirements

### Requirement: 压缩包源码上传必须自动解包到源码运行目录
后端 SHALL 在独立目录安全解包，隔离 Git 元数据并完成子模块处理，只有通过校验的普通源码树才可进入托管提交。后端 SHALL 将从固定托管提交物化的目录作为源码版本工作副本保存。

#### Scenario: 支持指定压缩包格式
- **WHEN** 用户上传源码压缩包
- **THEN** 后端 SHALL 支持 `zip`、`rar`、`7z`、`tar.gz`、`tgz`、`tar.xz` 和 `gzip`
- **AND** 后端 SHALL 对不支持的格式返回 `SOURCE_ARCHIVE_UNSUPPORTED_FORMAT`

#### Scenario: 解包到独立源码目录
- **WHEN** 源码压缩包格式有效且内容校验通过
- **THEN** 后端 SHALL 将源码解包到独立运行目录
- **AND** 运行目录 SHALL 与 `projectId` 和 `sourceRevisionId` 绑定
- **AND** `source_revisions.working_copy_path` SHALL 保存最终托管源码运行目录作为内部字段，禁止指向未清理的暂存区
- **AND** API 响应 MUST NOT 返回该服务器本地路径

#### Scenario: 保存原始压缩包和解包目录
- **WHEN** 压缩包源码上传成功
- **THEN** 后端 SHALL 保存原始上传包到受控上传目录
- **AND** `source_revisions.archive_path` SHALL 保存原始上传包路径作为内部字段
- **AND** `source_revisions.working_copy_path` SHALL 保存清理及展开后的源码工作副本路径。原包仅供既有受控留存用途，不得作为已托管版本的直接源码输入

#### Scenario: gzip 单文件压缩结构校验
- **WHEN** 用户上传单文件 `gzip` 源码包
- **THEN** 后端 SHALL 解压出单个文件
- **AND** 后端 SHALL 校验该文件或其所在目录满足源码输入最小结构要求
- **AND** 如果无法形成可用源码输入，后端 SHALL 返回 `SOURCE_ARCHIVE_UNSUPPORTED_STRUCTURE`

#### Scenario: 防止压缩包路径逃逸
- **WHEN** 压缩包 entry 包含绝对路径、`..` 路径段或 normalize 后逃逸目标目录的路径
- **THEN** 后端 SHALL 拒绝该压缩包并返回 `SOURCE_ARCHIVE_UNSAFE_PATH`
- **AND** 后端 MUST NOT 将逃逸文件写入目标目录之外
- **AND** 后端 MUST 尽力清理本次临时解包目录

#### Scenario: 拒绝空源码包
- **WHEN** 压缩包为空、只包含目录或解包后没有可用文件
- **THEN** 后端 SHALL 返回 `SOURCE_ARCHIVE_EMPTY`
- **AND** 后端 MUST NOT 创建成功态源码版本

#### Scenario: 修复后再次上传同来源源码
- **WHEN** 项目源码来源已锁定为 `ARCHIVE`
- **AND** 用户再次上传修复后的有效源码包且源码树发生变化
- **THEN** 后端 SHALL 创建新的 `ARCHIVE` 候选源码版本并保持基线不变；相同树返回 NO_CHANGES
- **AND** 后端 MUST NOT 覆盖旧源码版本记录或旧源码工作目录

#### Scenario: 修复后再次 Git 同步同来源源码
- **WHEN** 项目源码来源已锁定为 `GIT`
- **AND** 用户再次创建 Git 同步任务
- **THEN** 后端 SHALL 允许创建新的 Git 同步任务
- **AND** worker 成功后 SHALL 为不同的可接受快进提交创建新的 `GIT` 候选源码版本，保持基线不变；相同提交复用版本，非快进拒绝
- **AND** 后端 MUST NOT 覆盖旧源码版本记录或旧源码工作目录

#### Scenario: 安全剔除各层 Git 管理路径
- **WHEN** 任一支持格式包含根目录、顶层包装目录或更深层级的 `.git` 目录、后代条目、大小写变体或同名指针文件
- **THEN** 后端 SHALL 对每个条目先执行路径安全校验，再按完整路径段识别 Git 元数据，工作树与有效文件计数均排除这些条目
- **AND** SHALL 保留顶层布局、普通工作文件及 `.github`、`.gitignore`、`.gitattributes`、`.gitkeep` 等近似名称，`.gitmodules` 按子模块规则处理

#### Scenario: 过滤不能绕过安全校验
- **WHEN** 条目在 Git 元数据路径内包含绝对路径或逃逸段，或归档含链接、路径碰撞或文件目录冲突
- **THEN** 后端 SHALL 拒绝危险输入，不跟随链接、不覆盖已写入条目、不写出暂存区。路径逃逸保持 `SOURCE_ARCHIVE_UNSAFE_PATH`，结构冲突返回 `SOURCE_ARCHIVE_UNSUPPORTED_STRUCTURE`

#### Scenario: 过滤后没有源码
- **WHEN** 包中仅含 Git 管理路径、空目录或清理后无文件的已处理声明，且不存在尚未解决的依赖错误
- **THEN** 后端 SHALL 返回 `SOURCE_ARCHIVE_EMPTY`，不发布空版本。单文件 gzip 输出名为 `.git` 时同样适用

#### Scenario: 导入失败或离线重读
- **WHEN** 解包、依赖准备失败，或历史报告读取需要重新解包
- **THEN** 后端 SHALL 清理本次未发布的临时数据，不改写既有版本。历史读取 MUST NOT 触发依赖获取、执行上传的 Git 配置或创建新版本
