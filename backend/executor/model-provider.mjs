// OpenAI 兼容模型提供方扩展（pi 自定义 provider 注册）。
// 连接信息一律来自用户模型配置，由 worker 经容器环境注入：
//   BASE_URL / API_KEY / MODEL —— 本文件不含任何默认端点，
//   缺失时直接抛错（entrypoint 已先行快速失败，这里是第二道防线）。
//
// ★ 调试模式：PI_API_DEBUG=1 时拦截 fetch，将每轮发往网关的完整请求体
//   写入容器 stderr（docker logs 可见），用于观测上下文累积过程。
//   生产部署不设此变量则零开销。

export default function (pi) {
  const baseUrl = process.env.BASE_URL;
  const modelId = process.env.MODEL;
  if (!baseUrl || !modelId) {
    throw new Error(
      "BASE_URL / MODEL 未注入：请在平台的「模型配置」中补全 provider 连接信息",
    );
  }

  // ── fetch 拦截：记录发往网关的每轮请求体 ──
  if (process.env.PI_API_DEBUG === "1" && typeof globalThis.fetch === "function") {
    const origFetch = globalThis.fetch;
    let callSeq = 0;
    globalThis.fetch = async function (url, opts) {
      const seq = ++callSeq;
      const resp = await origFetch.apply(this, arguments);
      try {
        const bodyStr = opts?.body ? String(opts.body) : "";
        const ts = new Date().toISOString().slice(11, 23);
        const status = resp.status;
        if (bodyStr) {
          const parsed = JSON.parse(bodyStr);
          const msgs = parsed.messages || [];
          const msgCount = msgs.length;
          const lastMsg = msgs[msgs.length - 1];
          const lastRole = lastMsg?.role ?? "?";
          // 估算最后一条消息的内容长度
          const lastContent = lastMsg?.content;
          const lastLen = typeof lastContent === "string"
            ? lastContent.length
            : Array.isArray(lastContent)
              ? lastContent.map(c => (c.text || "").length).reduce((a, b) => a + b, 0)
              : 0;
          // 统计全部消息的总内容长度（累积上下文的直接度量）
          const totalContentLen = msgs.reduce((sum, m) => {
            if (typeof m.content === "string") return sum + m.content.length;
            if (Array.isArray(m.content)) return sum + m.content.map(c => (c.text || "").length).reduce((a, b) => a + b, 0);
            return sum;
          }, 0);
          console.error(
            `[PI-API #${seq} ${ts}] ${opts.method || "POST"} ${url}` +
            ` | status=${status}` +
            ` | msgs=${msgCount}` +
            ` | total_content=${totalContentLen}ch (~${Math.ceil(totalContentLen / 3)}tok)` +
            ` | body=${bodyStr.length}B` +
            ` | last=[${lastRole}:${lastLen}ch]`
          );
          // 打印最后一条消息的前 300 字符（看 agent 当前在做什么）
          if (lastContent) {
            const preview = typeof lastContent === "string"
              ? lastContent.substring(0, 300)
              : JSON.stringify(lastContent).substring(0, 300);
            console.error(`[PI-API #${seq} LAST_MSG] ${preview}`);
          }
          // 完整请求体写入文件：每轮一个序号文件 + 一个汇总索引（全部保留，不覆盖）
          try {
            const fs = await import("fs");
            const path = await import("path");
            const debugDir = "/app/debug/api-calls";
            fs.mkdirSync(debugDir, { recursive: true });
            // 每轮完整请求体 → 独立文件
            fs.writeFileSync(
              path.join(debugDir, `call-${String(seq).padStart(4, "0")}.json`),
              JSON.stringify({
                seq, ts, url: String(url), status,
                messages: msgs.map(m => ({
                  role: m.role,
                  content_preview: typeof m.content === "string"
                    ? m.content.substring(0, 500)
                    : JSON.stringify(m.content).substring(0, 500),
                  content_len: typeof m.content === "string"
                    ? m.content.length
                    : Array.isArray(m.content)
                      ? m.content.map(c => (c.text || "").length).reduce((a, b) => a + b, 0)
                      : 0,
                })),
                body_size: bodyStr.length,
                full_body: parsed,
              }, null, 2),
            );
            // 汇总索引（追加一行，方便 cat / tail 快速看趋势）
            const summaryLine = JSON.stringify({
              seq, ts, status,
              msgs: msgCount,
              total_content_chars: totalContentLen,
              est_tokens: Math.ceil(totalContentLen / 3),
              body_bytes: bodyStr.length,
              last_role: lastRole, last_len: lastLen,
            });
            fs.appendFileSync(path.join(debugDir, "summary.jsonl"), summaryLine + "\n");
          } catch (_) { /* 调试文件写入失败不影响主流程 */ }
        } else {
          console.error(`[PI-API #${seq} ${ts}] ${opts.method || "GET"} ${url} | status=${status} | (无请求体)`);
        }
      } catch (_) { /* 调试日志失败不影响主流程 */ }
      return resp;
    };
  }

  pi.registerProvider("model-provider", {
    name: "Model Provider",
    baseUrl: baseUrl,
    // pi 1.x：apiKey 支持 "$NAME" / "${NAME}" 环境插值、字面值与 "!command"；
    // 裸 "API_KEY" 会被当成字面密钥（0.73 的"环境变量名"语义已变，否则网关 401）。
    apiKey: "$API_KEY",
    api: "openai-completions",
    models: [
      {
        id: modelId,
        name: modelId,
        reasoning: false,
        input: ["text"],
        cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
        contextWindow: 131072,
        maxTokens: 16384,
      },
    ],
  });
}
