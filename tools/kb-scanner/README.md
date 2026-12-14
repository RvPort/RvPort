# KB Scanner

English | [简体中文](README.zh-CN.md)

A static knowledge scanner for porting C/C++ projects from x86 to RISC-V. It reads source code, an optional compilation database, existing build metadata, and a versioned knowledge bundle. It does not build or test the scanned project.

## Run with Docker

Run from the repository root:

```powershell
docker compose -f tools/kb-scanner/compose.test.yml build kb-scanner-test
docker compose -f tools/kb-scanner/compose.test.yml run --rm kb-scanner-test -m kb_scanner --help
docker compose -f tools/kb-scanner/compose.test.yml run --rm kb-scanner-test
```

Run the scan inside the development container, with read-only inputs and a separate writable output directory:

```sh
python -m kb_scanner scan --input /input/project --rules rulesets/riscv-porting --output /tmp/scan --format json,html
```

The default output schema is 2.0; select `--schema-version 1.0` explicitly for V1. The scanner publishes `scan-result.json`, `scan-report.html`, and `scan.log` together. A version-specific failure never silently falls back to another version. `--exclude` accepts comma-separated directory names; repeat `--exclude-path` to exclude exact project-relative directories.

## Interpret results

Each Finding contains its own fact, conclusion, occurrences, and evidence chain. Missing inputs, ambiguous relationships, and exhausted budgets retain `unknown`/`partial` states. Readiness covers static inputs only: `staticScopeOnly=true`, `compiled=false`, and `testsExecuted=false`. Zero blockers does not mean the port has compiled successfully.

## Documentation

- [Documentation index](docs/README.md)
- [Capabilities and limitations](docs/analysis-capabilities.md)
- [Result contract](docs/schema-v2-design.md)
- [Knowledge maintenance](docs/knowledge.md)
- [Development and quality checks](docs/development.md)

Designs and changes are recorded in [OpenSpec](openspec).

## 排除目录与固定扫描范围

`--exclude drivers,doc` 按任意层级目录名剪枝；普通文件名不受该规则影响。
重复的 `--exclude-path drivers --exclude-path vendor/simd` 只排除输入根下对应的文件或目录子树，保留 `lib/drivers`。如果压缩包保留了顶层 `dpdk/`，精确路径应写为 `dpdk/drivers`；工具不会擅自切换输入根。
两种参数大小写敏感，不接受 glob、绝对路径或父目录跳转。`./drivers/` 和反斜杠在 CLI 统一规范化；显式空 `--exclude` 关闭默认的 `.git,build`。最多 4096 条、128 KiB UTF-8 规则，不会截断后继续扫描。

源码与构建输入使用同一次遍历，进入排除子树前停止。编译数据库仅增强授权目标；授权目标所需的依赖头仍可被解析器读取，不成为独立扫描目标。未读取的依赖不构成安全证明。

现有 schema 1.0/2.0 的 `summary.extensions["org.rvport.kb-scanner.scan-scope"]` 可选对象提供实际发现计数、剪枝例子及双语限制。后代总数与实际解析总数未知时返回 null/false；空范围标识 `EMPTY_SCAN_SCOPE`，不能视为全项目没有问题。旧消费者可忽略该扩展。

后端 HTTP API 沿用原有 `excludePaths` 精确路径，不新增目录名字段。页面目录名输入框若把名字合并到该数组，仍按精确路径解释，需在前端后续独立调整。

规模验证在独立测试容器中运行 `python tools/test_exclusion_scale.py generate /fixture --excluded 100000`，随后运行 `inspect /fixture` 验证只进入根和 src；使用 `measure /fixture --output /out/run1` 测量真实 CLI。夹具生成和扫描计时分开，不改变默认内存与超时限制。
