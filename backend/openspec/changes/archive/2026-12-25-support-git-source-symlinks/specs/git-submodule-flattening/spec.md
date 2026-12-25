## MODIFIED Requirements

### Requirement: 展开树必须由顶层Git完整管理
后端 SHALL 按固定 tree/blob 将全部 gitlink 替换为普通目录，移除子模块引用及 Git 元数据，保留文件字节、可执行位、许可证及合法的 Git 软链接对象。MUST NOT 执行 hooks/filter 或应用 export-ignore/export-subst 改写输入。链接按最终项目内挂载路径检查，不将链接当作 gitlink 或进一步展开其目标。

#### Scenario: 首次展开提交
- **WHEN** 含子模块源码完整获取并转换成功
- **THEN** SHALL 创建以主提交 O 为单父的托管提交 B，initial=baseline=head=B；O 保留为来源事实，不登记为完整平台源码版本。

#### Scenario: 清理元数据
- **WHEN** 每层 `.gitmodules` 包含已展开声明或其他非子模块内容
- **THEN** SHALL 删除子模块配置，无剩余内容时删除文件，否则保留其余配置/注释；输出树不得残留 gitlink 或 `.git` 文件/目录。

#### Scenario: 子模块包含不支持对象
- **WHEN** 主树或依赖树含越界或不可安全保存的软链接、LFS 指针或其他不支持的特殊对象
- **THEN** SHALL 明确路径和类型并拒绝完整发布，不静默跳过，不放宽其他对象或控制文件限制。

#### Scenario: 同一子提交在不同位置包含软链接
- **WHEN** 固定依赖有多个挂载位置，或主仓库通过软链接引用已展开的依赖内容
- **THEN** SHALL 分别按每个挂载的最终路径检查完整树，合法链接在 B 中保持模式和目标字节，不能因某一挂载安全而放行另一个越界挂载
- **AND** 不因软链接额外创建提交，原始 SHA、清单、幂等、后续同步和本地修复保护语义均保持
