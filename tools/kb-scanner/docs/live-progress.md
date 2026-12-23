# KB 扫描实时进度

默认 CLI 没有进度输出。托管调用设置 KB_SCANNER_PROGRESS_VERSION=1 和合法的 KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID 后，按 stderr 中 RVPORT_KB_PROGRESS 前缀读取 UTF-8 单行记录。示例见 [共享夹具](../tests/fixtures/kb-progress-v1.json)。每行至多 2048 字节，按 attemptId 和 seq 去重。start、pulse、finish 表示步骤开始、更新与结束。Analyzer 和证据图进入子步骤后由子步骤接管，父级不提前发送 finish。平台负责最终状态。步骤顺序与字段见同名变更的两端协议。

elapsedMs 和 stageElapsedMs 使用单调时钟。files 表示完成的解析单元，records 表示归一化处理的输入记录，entities、relations 表示写入操作数，允许覆盖同一标识。findings 表示投影条数，bytes 表示已写入的制品字节。未知分母省略，不把解析次数当成去重文件数。rssBytes 不可用时省略。30 秒内合并计数，原生调用可能没有新观测。管道繁忙可丢失进度，失败诊断配额独立。

KB_SCANNER_SCRATCH_PARENT 只能指向当前执行专属的 0700 绝对目录，需与输入、规则及输出隔离。调用方在确认进程退出后负责回收父目录。独立调用仍按过期和锁规则回收。进度不进入报告、不改变性能策略。

模块隔离测试由 tests/large-project-performance-test-inventory.json 映射，协议及托管目录见 tests/unit/test_live_progress.py，双版本和终止联验见 tests/test_live_progress_cli.py。
