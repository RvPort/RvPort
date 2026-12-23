## Purpose

定义不可变报告事实、持久复核草稿和不可变确认清单的职责，覆盖统一单次及批量处置、框选源码人工新增、完整集合统计、空清单和下游确认版本消费。

## Requirements

### Requirement: 报告事实草稿和确认快照必须分离
后端 SHALL 固定原始报告及 AI 结果，独立持久化草稿、追加操作审计与不可变确认；新扫描项按本次模式与 AI 结论初始化，最终清单由用户提交。

#### Scenario: AI 判断存在问题
- **WHEN** AI 返回 CONFIRMED_ISSUE
- **THEN** SHALL 在无可继承人工决定时初始化为 TO_FIX，草稿待修复计数相应增加。即使待复核数为零，也须等用户提交才创建最终清单。

#### Scenario: 复核结论不确定或使用普通模式
- **WHEN** 无可继承人工决定，AI 返回 SUSPECTED_FALSE_POSITIVE 或 INSUFFICIENT_EVIDENCE，或选择普通模式
- **THEN** SHALL 初始化为 PENDING_REVIEW，保留扫描事实，不自动排除。

#### Scenario: 刷新恢复
- **WHEN** 用户修改草稿后刷新或重新进入
- **THEN** SHALL 读取服务端同一报告最新草稿及全局计数；原始报告下载不被改写。

#### Scenario: 人工新增
- **WHEN** 用户显式框选并提交待修复项
- **THEN** SHALL 标记 MANUAL、TO_FIX，记录 actor 和原始文本，不写成扫描器 Finding。

### Requirement: 复核必须使用统一原子单次批量处置
后端 SHALL 用同一 PATCH items 数组处理 INCLUDE、EXCLUDE、RESTORE，携带 expectedVersion 与幂等标识，完整校验后一次提交。

#### Scenario: 单次与批量
- **WHEN** items 为 1 条或多条
- **THEN** SHALL 使用相同校验与响应，重复 ID/非法项或跨报告项使整批失败，无部分写入；一次有效批次仅增加一个草稿版本。

#### Scenario: 恢复排除
- **WHEN** 执行 RESTORE
- **THEN** SHALL 恢复最近有效排除前状态，无法确定则 PENDING_REVIEW；保留审计，不复活旧确认资格。

#### Scenario: 并发冲突
- **WHEN** 基于旧版本修改或确认
- **THEN** SHALL 返回 409 与安全当前版本，且不写任何状态或确认快照。

### Requirement: 框选新增必须绑定已知源码和服务端片段
后端 SHALL 支持报告固定版本已知文件（含零发现文件）的框选新增，校验 fileKey、内容 hash、范围、描述和修复原因，服务端提取片段。

#### Scenario: 合法多行选区
- **WHEN** 提交 1-based 行与 UTF-16 列、终点不含的非空选区
- **THEN** SHALL 保存相对路径、range、内容/片段 hash、片段、说明和 actor；新增为人工待修复。

#### Scenario: 伪造或失效选区
- **WHEN** hash 不一致、越界、空选区、非法 UTF-16 边界、文件不属报告或源码不可用
- **THEN** SHALL 拒绝，无人工项写入，不接受客户端代码替代源码。

#### Scenario: 人工项移除
- **WHEN** 用户排除人工新增项
- **THEN** SHALL 保留条目和操作审计，并允许统一接口恢复，不物理删除证据。

### Requirement: 文件筛选与完整清单必须独立
后端 SHALL 仅把绑定版本 manifest 中已知源码放入文件树，完整问题列表包含依赖和未定位项；服务端统计完整集合。文件树 SHALL 从报告固定源码轻量索引及条目标量聚合读取，不加载完整报告 manifest 或复核正文；复核列表 SHALL 在数据库过滤、排序及分页后只物化当前页正文。

#### Scenario: 未知路径与无位置依赖
- **WHEN** 问题无法映射已知源码
- **THEN** SHALL 出现在全局列表并返回定位原因/依赖证据，不伪造树节点。

#### Scenario: 零发现文件
- **WHEN** 浏览已知文件且无扫描问题
- **THEN** SHALL 可读取合法区间并新增人工项。

#### Scenario: 分页过滤
- **WHEN** 使用来源、文件、状态或搜索条件
- **THEN** SHALL 返回稳定分页和 filteredTotal/全局摘要各自语义，确认不得只检查当前页或过滤结果。
- **AND** total/filteredSummary SHALL 基于完整匹配集合，draftSummary 保持全局口径，空页仍返回准确总数和版本；请求小页 MUST NOT 先加载全报告条目正文。

#### Scenario: 文件树层级和搜索
- **WHEN** 查询 parentKey、路径关键词或指定页
- **THEN** SHALL 保持目录键、已知文件范围、路径排序和四类计数；无关键词返回父级直接子节点，有关键词搜索全部已知节点路径，非法 parentKey 仍拒绝；零发现/不可读文件保留且不读取源码正文。

### Requirement: 清单确认必须不可变且支持零项
后端 SHALL 原子验证当前报告/Context、草稿版本和全局待复核数，固定确认快照；同报告同草稿版本确认幂等。

#### Scenario: 仍有待复核
- **WHEN** 任何页存在 PENDING_REVIEW
- **THEN** SHALL 拒绝确认并返回数量，不创建确认记录。

#### Scenario: 空清单确认
- **WHEN** 没有待复核且 TO_FIX 为零
- **THEN** SHALL 保存 CONFIRMED_EMPTY，明确无需修复，与 UNCONFIRMED 区分。

#### Scenario: 确认后修改
- **WHEN** 已确认草稿实际发生变化
- **THEN** SHALL currentConfirmationId 清空并返回 NEEDS_CONFIRMATION，原快照/时间/操作者保留，必须重新确认。

### Requirement: 下游必须消费明确有效的确认版本
后端 SHALL 通过统一 resolver 供工作流和修复相关执行使用确认 ID，不以原报告问题数、旧 references 或浏览器数据代替。

#### Scenario: 当前未确认或已过期
- **WHEN** 查询或创建依赖清单的后续流程
- **THEN** SHALL 返回原因并阻止以无效清单创建执行，不能回退旧确认；通用源码上传及独立构建测试不被无条件禁用。

#### Scenario: 任务使用清单
- **WHEN** 后续任务创建后草稿或源码改变
- **THEN** SHALL 任务记录固定确认引用，启动前重新校验有效性；历史结果仍可追溯但不冒充当前结果。

#### Scenario: 空清单与验证链
- **WHEN** 当前确认为空
- **THEN** SHALL 表达无需清单修复，但不能把构建/测试/比较标为已完成。

### Requirement: 问题关键词搜索必须覆盖公开展示正文
后端 SHALL 按白名单提取标题、中英文原始证据说明、AI 依据、人工说明/修复原因、当前排除说明与公开相对路径，使用大小写无关字面搜索；MUST NOT 搜索隐藏 ID、哈希、凭据或内部元数据。数据库检索投影 SHALL 保持原提取器的字段、嵌套/深度及字符归一化语义，不将全部 JSON 或跨字段拼接文本作为替代搜索正文。

#### Scenario: 仅正文命中
- **WHEN** 关键词只出现在 originalSnapshot、aiReview 或 manualDetails 的任一展示正文字段
- **THEN** SHALL 返回相应条目，英文大小写不影响匹配；null 或未知结构安全忽略，不通过整个 JSON 字符串化扩大范围。

#### Scenario: 分页及统计一致
- **WHEN** 关键词结合状态/来源/文件过滤或跨页
- **THEN** SHALL 先对完整集合过滤再排序分页，filteredTotal/filteredSummary 与匹配集合一致，globalSummary 不受影响，空白关键词等同无筛选，超长关键词返回 400。

#### Scenario: 预览与复核区共享查询
- **WHEN** 生成前预览复用搜索逻辑
- **THEN** SHALL 搜索实际存在的扫描展示正文，不伪造 AI/人工字段，不因为 DTO 投影遗漏使同一扫描正文无法命中。

#### Scenario: 展示证据及字面边界
- **WHEN** 关键词仅出现在 displayEvidence 或当前排除说明，或包含百分号、下划线、反斜杠、中文及补充平面字符
- **THEN** SHALL 按既有公开字段及 Locale.ROOT 字面子串规则命中，保持文本片段边界；MUST NOT 将字符解释为 SQL 通配符/正则或制造跨字段命中。

### Requirement: 固定源码全文搜索必须有界且保持版本权限
后端 SHALL 提供固定报告单文件搜索，一次请求校验绑定制品内容后返回有限的字面匹配位置；继续保留 context 每次最多 500 行的浏览契约。

#### Scenario: 未加载行和多次命中
- **WHEN** 关键词位于前端未加载行、同一行多个位置或第 500/501 行边界之外
- **THEN** SHALL 按原文件绝对行号、1-based UTF-16 列返回稳定排序的非重叠匹配，结束列不含终点，截取预览不改变绝对坐标。

#### Scenario: 限制和截断
- **WHEN** 指定合法 limit 或实际命中超过上限
- **THEN** SHALL 返回不超过 limit 的 matches、returnedCount 与准确 truncated，限制片段长度且不截断代理对，不虚构完整命中数；非法、空白、跨行或超长查询及超范围 limit 返回 400 REPORT_REQUEST_INVALID，不支持正则。

#### Scenario: 无匹配和源码不可用
- **WHEN** 校验成功但无匹配，或制品缺失、内容变化、编码/大小不满足条件
- **THEN** SHALL 前者 available=true 且空结果，后者 available=false 且双语原因，不返回未经完整校验的部分命中或伪装无匹配。

#### Scenario: 越权或当前源码已变化
- **WHEN** fileKey 不属于报告、用户无访问权限或项目切换 active 源码
- **THEN** SHALL 越权按既有隐藏规则拒绝；合法历史查询只使用报告固定源码，不能读取当前工作目录或客户端指定路径。

### Requirement: 复核列表数据库分页必须保持现有顺序和响应
后端 SHALL 保持两个 GET 的路径、参数、默认值、页大小上限、响应字段和错误语义；数据库分页 SHALL 精确对应当前过滤及比较规则，展示证据按条定位，不能逐项从全报告大快照提取。

#### Scenario: 排序平局与空值
- **WHEN** 使用任一受支持排序字段和升降序，数据包含相同值、null、未知风险及 Unicode
- **THEN** SHALL 保持既有主排序与 UUID 字符串升序平局规则，行号空值、文本空值和风险等级顺序不变；不能由数据库默认 collation 改变顺序。

#### Scenario: 当前页详情完整
- **WHEN** 合法查询只返回部分条目
- **THEN** SHALL 仅补取该页正文并保持原始、AI、人工、displayEvidence、来源标识及 hasManualDecision 等已有字段；不能以省略正文或减少结果数获得性能。

#### Scenario: 非法与空页查询
- **WHEN** 参数非法、页超出总数或过滤无结果
- **THEN** SHALL 非法时按既有契约拒绝，合法空页返回准确 total/hasMore/摘要；SQL 只使用受控表达式和绑定参数，不接受动态 SQL 注入。

### Requirement: 查询投影必须保持固定事实和写入一致性
派生索引 SHALL 以 reportId/itemId 或固定 fileKey 关联、带版本及完整性判定，可从固定事实重建，MUST NOT 改写不可变 manifest、原始扫描事实或确认制品。

#### Scenario: 发布与人工处置
- **WHEN** 发布报告、人工新增、保留、排除、恢复或批量处置
- **THEN** SHALL 在现有事务/幂等/attempt 或草稿版本保护内同步必要投影；请求成功后新搜索、计数和当前页立即反映提交事实，失败不留部分投影。

#### Scenario: 迁移状态应用或回滚
- **WHEN** 现有 AI 迁移流程更新复核项中的相关展示或检索事实
- **THEN** SHALL 同步受影响投影或证明未改变投影输入；不能因遗漏非人工写入路径返回旧正文或旧搜索结果，不改变迁移本身业务规则。

#### Scenario: 既有报告补齐与重启
- **WHEN** 已有报告缺少新投影或投影版本过期，或补齐期间重启
- **THEN** SHALL 在受控迁移/就绪流程逐报告幂等补齐并校验完整性，失败保留可恢复事实；不清空数据、不要求重新生成报告、不在首次 GET 展开大快照补齐、不静默漏掉缺投影条目。

#### Scenario: 无复核数据的历史报告
- **WHEN** 历史报告原本没有可用复核工作区
- **THEN** SHALL 保持既有历史读取及不可用语义，不伪造草稿、人工决定或当前清单。

### Requirement: 查询响应必须保持一致快照及访问隔离
两个接口 SHALL 沿用既有报告项目访问守卫和固定源码版本，查询必须绑定 reportId；单次列表的草稿版本、条目页及全局/过滤统计 SHALL 来自一致读取快照。

#### Scenario: 并发修改期间分页
- **WHEN** 人工处置与列表读取并发
- **THEN** SHALL 返回同一读取快照的版本、条目和统计，携带已过期 draftVersion 的后续请求按既有冲突语义拒绝；不同请求可观察新版本，不伪造跨请求锁定视图。

#### Scenario: 跨报告和历史读取
- **WHEN** 用户查询无权项目或使用其他报告 itemId/fileKey，或历史报告对应项目已有新源码
- **THEN** SHALL 维持既有隐藏/拒绝规则，授权后才读取正文；合法历史读取只使用报告固定索引，不读取当前工作区，详情、日志及下载不新增旁路。

### Requirement: 报告工作区查询性能必须通过可重复大数据验收
本 change SHALL 在独立本地 Docker 对至少800个唯一条目、100个文件及未压缩快照文本至少38MB和约53MB的夹具验证查询与完整HTTP响应，保留相同输入及输出语义。

#### Scenario: 主接口冷热及并发读取
- **WHEN** 在设计规定资源、无其他测试负载下测量两个主请求
- **THEN** SHALL 各预热1次后测10次，p95不超过2秒且相较同数据旧实现中位数改善至少90%；应用冷启动首次请求不超过5秒；代表关键词/过滤/深页p95不超过3秒；同时读取两个接口5轮各请求不超过5秒。
- **AND** SHALL 记录准确数据量/摘要、资源、SQL计划与BUFFERS、响应字节、实际查询及物化范围，不把轻量SQL时间冒充完整接口时间。

#### Scenario: 结构性性能回归
- **WHEN** 增大同报告条目数或证据正文而保持小页请求
- **THEN** SHALL 不加载所有条目正文、不逐项读取整份manifest、不为每个树节点重扫全量正文，查询次数不得随条目数线性增长；完整统计可扫描轻量投影。

#### Scenario: 默认单测与完整验收
- **WHEN** 交付实施
- **THEN** SHALL 运行默认独立单元测试，整体与所有受影响完整模块行/分支各至少90%，包含未加载源码及新增自有脚本；数据库与性能测试仅补充，不替代单测覆盖率。
- **AND** SHALL 验证本轮JaCoCo实际采集及报告缺失门禁，从仓库根完整构建默认Compose服务并一次up --wait，检查健康、日志和代表性流程；不修改前端、工具源码或远程环境，未通过不标记完成。

### Requirement: 拆分后的工作区必须保持固定报告语义
后端 SHALL 以轻量投影完成 readiness、统计、检索和继承预览，以当前页关联读取正文。下载与确认 SHALL 按固定版本分段输出，不组装全量 JSONB 参数。

#### Scenario: 证据与人工继承
- **WHEN** 同源码同证据重新生成或发生证据变化、身份歧义、跨版本变更
- **THEN** SHALL 维持已有身份与证据哈希口径、人工新增与排除继承及重新核对规则，不能因布局变化改变资格、搜索结果和计数。

#### Scenario: 确认和后续修改
- **WHEN** 用户提交空或非空清单，随后修改草稿或下载历史版本
- **THEN** SHALL 保留既有待复核门禁、幂等和确认时的完整处置、人工说明、展示证据及下载内容，旧版不随新决定改变。

#### Scenario: 查询投影修复与升级并发
- **WHEN** 启动修复与数据回填同时访问同一报告
- **THEN** SHALL 串行校验版本，仅读取完整可用的投影。不得改变草稿、原始证据和历史下载，保留既有性能门禁。
