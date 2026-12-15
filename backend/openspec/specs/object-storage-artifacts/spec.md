## Purpose

定义 RvPort 后端输出制品对象存储能力。该能力只覆盖报告、扫描输出、日志归档、项目归档等后端运行产生的输出制品，不覆盖源码包、源码工作副本或 Git checkout 等源码输入制品。

## Requirements

### Requirement: 后端必须提供对象存储客户端抽象
后端 SHALL 提供 S3 兼容对象存储客户端抽象，用于保存和读取后端运行产生的输出制品。

#### Scenario: 上传对象
- **WHEN** 业务模块需要保存报告、扫描输出、日志归档或归档包
- **THEN** 后端 SHALL 通过统一对象存储服务上传对象
- **AND** 对象 SHALL 保存到配置指定的 bucket
- **AND** 上传结果 SHALL 包含 bucket、object key、content type、size bytes 和 sha256

#### Scenario: 读取对象
- **WHEN** 业务下载接口需要返回已保存制品
- **THEN** 后端 SHALL 通过统一对象存储服务读取对象内容
- **AND** 后端 SHALL 在业务权限校验通过后才读取对象

#### Scenario: 对象不存在
- **WHEN** 元数据存在但对象存储中对象不存在
- **THEN** 后端 SHALL 返回安全业务错误
- **AND** 后端 MUST NOT 暴露 bucket 内部结构、secret key 或底层异常细节

### Requirement: 后端生成制品必须保存统一元数据
后端 SHALL 使用统一元数据记录描述后端运行产生的输出制品，使数据库无需保存大文件内容。

#### Scenario: 保存输出制品元数据
- **WHEN** 后端成功保存一个输出制品到对象存储
- **THEN** 后端 SHALL 写入 `stored_artifacts` 或等效元数据记录
- **AND** 元数据 SHALL 包含 `project_id`、`task_id`、`owner_type`、`owner_id`、`artifact_type`、`bucket`、`object_key`、`content_type`、`size_bytes`、`sha256`、`summary` 和 `created_at`
- **AND** API 响应 MUST NOT 返回 `bucket`、`object_key` 或服务器真实路径

#### Scenario: 限制制品归属类型
- **WHEN** 后端写入输出制品元数据
- **THEN** `owner_type` SHALL 使用稳定枚举值
- **AND** `owner_type` SHALL 至少支持 `KB_SCAN`、`SBOM_ANALYSIS`、`MIGRATION_REPORT` 和 `ARCHIVE`
- **AND** 后端 MUST NOT 将源码包、源码工作副本或 Git checkout 作为 `stored_artifacts` 记录保存

#### Scenario: 防止重复制品
- **WHEN** 同一业务 owner 下同一 artifact type 不应重复
- **THEN** 数据库 SHALL 能通过 `owner_type + owner_id + artifact_type` 或等效约束防止不可解释的重复成功记录

#### Scenario: 保存迁移评估报告输出制品
- **WHEN** 迁移评估报告生成 HTML 或 JSON 输出
- **THEN** 后端 SHALL 使用 `stored_artifacts` 或等效元数据记录保存报告输出制品元数据
- **AND** `owner_type` SHALL 为 `MIGRATION_REPORT`
- **AND** `owner_id` SHALL 为 `reports.id`
- **AND** `artifact_type` SHALL 区分 HTML 报告和 JSON 报告
- **AND** API 响应 MUST NOT 返回 `bucket`、`object_key` 或服务器真实路径

### Requirement: 对象 key 必须安全构造
后端 SHALL 使用安全规则构造对象存储 key，避免泄露服务器路径或用户提交的路径片段。

#### Scenario: 生成对象 key
- **WHEN** 后端为输出制品生成 object key
- **THEN** object key SHALL 基于项目 ID、owner type、owner ID、artifact type 和 artifact ID 构造
- **AND** object key MUST NOT 包含服务器绝对路径
- **AND** object key MUST NOT 直接拼接用户提交的路径字符串

#### Scenario: 下载文件名
- **WHEN** 后端通过业务接口下载对象存储中的制品
- **THEN** 响应文件名 SHALL 使用业务层生成的安全文件名
- **AND** 响应头 MUST NOT 暴露 object key

### Requirement: 对象存储写入必须保持元数据一致性
后端 SHALL 避免写入指向不存在对象的成功元数据，并 SHALL 对事务失败后的对象执行尽力清理。

#### Scenario: 对象上传失败
- **WHEN** 对象存储上传失败
- **THEN** 后端 MUST NOT 写入成功态 artifact 元数据
- **AND** 调用方 SHALL 收到可处理的业务异常

#### Scenario: 元数据写入失败
- **WHEN** 对象上传成功但数据库元数据写入失败
- **THEN** 后端 SHALL 尽力删除刚上传的对象
- **AND** 后端 SHALL 将本次保存视为失败

#### Scenario: 删除制品
- **WHEN** E2E 清理或业务清理删除某个输出制品
- **THEN** 后端 SHALL 删除对应元数据
- **AND** 后端 SHALL 尽力删除对象存储中的对象

#### Scenario: 迁移评估报告制品保存失败
- **WHEN** 迁移评估报告 HTML 或 JSON 对象上传、元数据写入或报告状态更新失败
- **THEN** 后端 SHALL 将报告生成视为失败
- **AND** 后端 SHALL 尽力删除本次已经上传的报告对象
- **AND** 后端 MUST NOT 留下指向不存在对象的成功报告元数据

### Requirement: 对象存储必须保存项目归档包
后端输出制品存储 SHALL 支持保存项目归档包，并 SHALL 通过归档业务接口提供下载。

#### Scenario: 保存归档包制品
- **WHEN** 归档任务成功生成压缩包
- **THEN** 后端 SHALL 将压缩包保存为 `stored_artifacts`
- **AND** `owner_type` SHALL 为 `ARCHIVE`
- **AND** `owner_id` SHALL 为 `archives.id`
- **AND** `artifact_type` SHALL 表达归档包格式

#### Scenario: 归档包制品摘要
- **WHEN** 后端保存归档包制品元数据
- **THEN** `summary` SHALL 包含归档项数量、包含格式、源码版本 ID、归档生成时间和安全文件名摘要
- **AND** `summary` MUST NOT 包含明文凭据、对象存储 object key、服务器真实路径、完整报告正文或完整日志正文

#### Scenario: 下载归档包
- **WHEN** 用户通过归档下载 API 下载归档包
- **THEN** 后端 SHALL 从对象存储读取对应 `ARCHIVE` 制品
- **AND** API 响应 MUST NOT 暴露 bucket、object key 或服务器真实路径

### Requirement: 对象存储必须支持构建上下文制品
后端输出制品存储 SHALL 支持保存构建验证产生的 compile database 构建上下文制品。

#### Scenario: 保存构建上下文制品
- **WHEN** 构建验证 worker 保存 `compile_commands.json`
- **THEN** 后端 SHALL 使用 `stored_artifacts` 保存制品元数据
- **AND** `owner_type` SHALL 支持 `BUILD_VALIDATION`
- **AND** `owner_id` SHALL 指向 `build_runs.id`
- **AND** `artifact_type` SHALL 使用稳定值表示 compile database JSON

#### Scenario: 构建上下文制品摘要安全
- **WHEN** 后端保存构建上下文制品元数据
- **THEN** `summary` SHALL 包含 sha256、size bytes、command count、source revision ID、environment ID 和 build scope
- **AND** `summary` MUST NOT 包含完整 `compile_commands.json`、服务器真实路径、远端工作目录、bucket、object key 或明文凭据

#### Scenario: 业务内读取构建上下文
- **WHEN** KB 扫描运行时需要读取构建上下文制品
- **THEN** 后端 SHALL 通过 stored artifact ID 在服务端内部读取对象内容
- **AND** 读取前 SHALL 校验构建运行和 KB 扫描属于同一项目和源码版本
- **AND** 后端 MUST NOT 提供绕过业务权限的通用 artifact 读取路径

### Requirement: AI 迁移产物必须保存统一元数据
后端 SHALL 以 ownerType `AI_MIGRATION` 保存迁移产物：`MIGRATION_DIFF`（统一 diff 补丁）与 `MIGRATION_RESULT`（条目终态 JSON）；每次运行每类型保留最新一份并登记归档候选。

#### Scenario: 产物入库与下载
- **WHEN** 迁移运行产出补丁与结果文件
- **THEN** SHALL 经对象存储服务入库（上传在任务 attempt 事务外）并可经统一下载链获取
- **AND** 归档候选 SHALL 包含两类产物节点

### Requirement: KB 压缩制品必须保持逻辑下载契约
后端 SHALL 对新脱敏扫描 JSON 流式 Gzip，分别记录编码、对象和逻辑内容的 SHA-256 与长度。已有未压缩制品 MUST 保留原字节。

#### Scenario: 下载和归档
- **WHEN** 用户通过制品 ID 或格式下载、或归档消费者读取新旧结果
- **THEN** SHALL 校验授权、归属和对应字节摘要，按既有约定输出原逻辑 JSON、文件类型和文件名，禁止二次解压或无界读取。

#### Scenario: 失效、损坏与回收
- **WHEN** 发生上传后事务失败、对象缺失、摘要不符、超量解压或清理并发
- **THEN** SHALL 拒绝不完整下载或发布，区分失败原因。仅在宽限期后复核无有效租约和历史、任务、确认、归档或下载引用时幂等回收孤立资源。
