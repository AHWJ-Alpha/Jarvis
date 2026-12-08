import { html, useState } from "../../vendor/preact-htm.mjs";
import { loginWithToken, pairWithCode } from "../store.mjs";

export function AuthGate() {
  const [mode, setMode] = useState("pair");
  const [code, setCode] = useState("");
  const [token, setToken] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function onSubmit(e) {
    e.preventDefault();
    setError("");
    setBusy(true);
    try {
      if (mode === "pair") {
        await pairWithCode(code.trim());
      } else {
        await loginWithToken(token.trim());
      }
    } catch (err) {
      setError(err?.message || "验证失败，请检查配对码或令牌");
    } finally {
      setBusy(false);
    }
  }

  return html`
    <div class="auth-center">
      <form class="card auth-card" onSubmit=${onSubmit}>
        <div class="card-title">
          <span>连接 Jarvis 控制台</span>
          <span class="chip accent">:18790</span>
        </div>
        <div class="muted">
          手机端应用壳会自动完成本机免密验证；从电脑浏览器访问时，请输入手机端生成的 6 位一次性配对码或 Bearer 令牌。
        </div>
        <div class="row">
          <button type="button" class="btn sm ${mode === "pair" ? "primary" : ""}" onClick=${() => setMode("pair")}>6 位配对码</button>
          <button type="button" class="btn sm ${mode === "token" ? "primary" : ""}" onClick=${() => setMode("token")}>Daemon Token</button>
        </div>
        ${mode === "pair" ? html`
          <input
            class="input"
            type="text"
            inputMode="numeric"
            maxLength="6"
            placeholder="输入手机端显示的 6 位配对码"
            value=${code}
            onInput=${(e) => setCode(e.target.value)}
            required
          />
        ` : html`
          <input
            class="input"
            type="password"
            placeholder="输入 daemon.token"
            value=${token}
            onInput=${(e) => setToken(e.target.value)}
            required
          />
        `}
        ${error ? html`<div class="banner warn">${error}</div>` : null}
        <button class="btn primary" type="submit" disabled=${busy}>
          ${busy ? "正在连接..." : "验证并进入控制台"}
        </button>
      </form>
    </div>
  `;
}
