# source-artifact-management Specification

## Purpose

定义当前有效源码的查看、压缩包导入、Git 更新、来源锁定及分析基线确认。当前源码事实遵循 project-overview-current-context。

## Requirements

### Requirement: 当前源码与来源展示

源码 Drawer SHALL 从 overview 的 `currentContext.activeSourceRevision` 读取当前源码，展示版本、来源、文件或仓库、Git 分支/Commit 和更新时间。

#### Scenario: 查看当前源码

- **WHEN** 当前源码存在
- **THEN** 页面 SHALL 展示可追溯信息和更新入口，仓库地址可跳转
- **AND** 无其他下钻入口的信息 SHALL 完整展示，必要时换行

#### Scenario: 尚无有效源码

- **WHEN** 当前源码为空且没有刚提交的导入任务
- **THEN** 页面 SHALL 展示可用导入表单，不从源码历史列表推断当前版本

### Requirement: 导入方式保持一致

项目源码导入方式 SHALL 以项目配置、已保存源码类型或本次成功提交的来源确定；未确定来源前允许选择压缩包或 Git。

#### Scenario: 更新已有来源

- **WHEN** 项目已确定 ARCHIVE 或 GIT 来源
- **THEN** 后续更新 SHALL 使用该来源，不允许通过切换表单更改来源类型

### Requirement: 上传源码压缩包

页面 SHALL 接收 `.zip` 文件，通过 multipart/form-data 上传源码。

#### Scenario: 首次上传建立基线

- **WHEN** 无当前源码的项目首次上传成功，服务端建立初始分析基线
- **THEN** 页面 SHALL 刷新 overview 和源码历史，读取服务端返回的当前源码与初始基线，并清空表单、反馈成功

#### Scenario: 已托管项目上传成功

- **WHEN** 已托管项目上传成功
- **THEN** 页面 SHALL 刷新 overview 和源码历史，清空表单并反馈结果
- **AND** 有新提交时 SHALL 提示待确认分析基线，保持原基线作为当前源码直至显式确认
- **AND** 源码内容无变化时 SHALL 提示未新增提交

#### Scenario: 上传失败

- **WHEN** 文件格式不合法或服务端拒绝上传
- **THEN** 页面 SHALL 展示错误，不把失败上传显示为当前源码

### Requirement: Git 更新与凭据保护

页面 SHALL 接收仓库地址、Ref 和可选用户名/Access Token，并将 Git 更新作为服务端任务提交。

#### Scenario: 提交 Git 更新

- **WHEN** 用户提交合法 Git 配置且创建请求成功
- **THEN** 页面 SHALL 提示任务已提交，清除 Access Token，并由项目事件刷新任务状态和源码工作区
- **AND** 请求成功 SHALL 不被当作源码拉取已经完成

#### Scenario: Git 同步发布源码

- **WHEN** Git 同步完成且服务端发布源码
- **THEN** 首次导入 SHALL 展示服务端建立的初始基线；已托管项目的新提交 SHALL 显示为待确认并保留原基线

#### Scenario: Git 更新失败

- **WHEN** 提交失败或任务失败
- **THEN** 系统 SHALL 提供失败反馈，不以待导入版本覆盖有效源码
- **AND** Access Token SHALL 不进入读取模型、浏览器持久化数据或日志

### Requirement: 更新源码后显式执行分析

上传或 Git 同步 SHALL 不自动启动扫描、依赖分析或构建。已托管项目 SHALL 依据服务端状态提供「确认最新提交为基线」，确认目标 SHALL 为最新提交。

#### Scenario: 确认或保留当前基线

- **WHEN** 已托管项目存在待确认提交
- **THEN** 页面 SHALL 保留当前分析基线，并依据服务端门禁展示下游阶段是否可以执行
- **AND** 服务端允许确认时，页面 SHALL 默认提供「仅确认基线」，也允许用户显式选择执行知识库扫描并生成普通或 AI 增强报告

#### Scenario: 确认成功后继续工作

- **WHEN** 服务端确认新分析基线
- **THEN** 页面 SHALL 刷新当前源码、提交历史和下游门禁，并依据服务端 Context 与 freshness 表达现有结果是否仍有效
- **AND** 仅确认时 SHALL 保持后续分析由用户主动发起；选择扫描并生成报告时 SHALL 展示服务端返回的分析链进度及结果
- **AND** 页面 SHALL 不伪造后续分析完成状态

### Requirement: 源码包格式与后端解包能力一致

文件选择、拖拽校验和格式提示 SHALL 支持后端已支持的 .zip、.tar.gz、.tgz、.tar.xz、.7z、.rar、.gz 和 .gzip，扩展名校验不区分大小写。后端解包结果仍为内容是否有效的依据；损坏、加密或不支持的源码包 SHALL 提供可操作的错误原因。

#### Scenario: 上传常见格式

- **WHEN** 用户选择 .TGZ 或 .tar.xz 源码包
- **THEN** 前端 SHALL 允许提交，由后端校验并解包

#### Scenario: 上传加密源码包

- **WHEN** 后端检测到密码保护
- **THEN** 页面 SHALL 显示解除密码保护后重新上传的提示
