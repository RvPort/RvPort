# 扫描失败诊断

`scan` 的失败信息通过 stderr 独立输出，不依赖 `scan-result.json` 是否生成。每条以 `RVPORT_KB_DIAGNOSTIC ` 开头，随后是一行 `kb-diagnostic-v1` JSON。成功结果的 schema v1/v2、发现语义和制品发布方式保持不变。

## 可以判定的事实

| code | 含义 |
|---|---|
| pipeline.memory-budget-exceeded | 观察到 MemoryError，表示分配失败；不证明容器 OOM |
| input-invalid | 输入或预算配置不合法 |
| rules-invalid | 规则包或知识输入不可用 |
| frontend-failed | 源码解析阶段失败 |
| output-write-failed | 结果投影或写入失败 |
| internal-error | 工具内部失败，现有证据不足以继续细分 |
| memory-budget-unapplied / memory-budget-disabled | 限制未能应用 / 未设置新限制，属于警告 |
| scan-started | 启动观测，属于 INFO，不代表分析成功 |

`message`、`message_en` 来自稳定安全模板。`stage` 是最后可得的工具阶段；`lastObservedFile` 是项目相对路径，仅代表最后观察位置，不能据此认定该文件有错。文件计数不可得时省略，不重新遍历源码树。

`memory.configuredLimitMib` 是配置值；`applied` 和 `effectiveAddressSpaceLimitBytes` 表示实际地址空间限制应用事实，不是 RSS。默认 2048 MiB 及现有设置策略没有调整，性能和内存结构优化留待后续。

平台通过 `KB_SCANNER_DIAGNOSTIC_ATTEMPT_ID` 传入 UUID，工具回显合法值；独立 CLI 可以没有该值。平台仍需用服务器自己的执行身份校验，不信任工具提供的授权信息。

## 输出边界

- 单条至多 16 KiB、每次至多 32 条、累计至多 64 KiB，为最终 fatal 预留容量。
- 不输出逐文件事件、不序列化扫描图、源码正文、异常 repr、环境变量或任意 details。
- 在重型执行前预建最小失败记录；编码失败只尝试一次回退。写入已经开始后不能确认落盘字节数，不重复写入。
- SIGKILL、stderr 不可写或系统资源完全耗尽时可能没有记录；由后端保留外围进程事实，不能伪造根因。

两端共用的可公开协议样例见 [协议夹具](../tests/fixtures/failure-diagnostics/protocol.json)。工具单元门禁运行 `tests/run_container_tests.py`；构建与执行方法见 [开发说明](development.zh-CN.md)。后端对接见 [失败诊断接口说明](../../../backend/docs/kb-scan-failure-diagnostics.zh-CN.md)。
