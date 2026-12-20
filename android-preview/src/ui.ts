import { GITHUB_REPO, type BuildSummary } from "./sandbox.js";

function esc(value: string | undefined | null): string {
  return (value ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#39;");
}

const BASE_CSS = `
:root {
  --bg: #0b0d10;
  --surface: #13171d;
  --surface-2: #1a2029;
  --border: #262f3d;
  --text: #e8edf5;
  --muted: #8b97a8;
  --accent: #facc15;
  --accent-ink: #111317;
  --green: #22c55e;
  --amber: #f59e0b;
  --red: #ef4444;
  --mono: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  --sans: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;
}
* { box-sizing: border-box; }
body {
  margin: 0;
  background: var(--bg);
  color: var(--text);
  font-family: var(--sans);
  line-height: 1.45;
  min-height: 100vh;
}
a { color: #93c5fd; text-decoration: none; }
a:hover { text-decoration: underline; }
.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 22px;
  border-bottom: 1px solid var(--border);
  background: var(--surface);
  flex-wrap: wrap;
}
.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  font-weight: 600;
  font-size: 15px;
  color: var(--text);
}
.brand:hover { text-decoration: none; }
.badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface-2);
  color: var(--muted);
  font-family: var(--mono);
}
.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--muted);
}
.dot.running { background: var(--green); box-shadow: 0 0 8px rgba(34,197,94,.6); }
.dot.booting { background: var(--amber); animation: pulse 1.2s infinite; }
.dot.error { background: var(--red); }
@keyframes pulse { 0%,100% { opacity: 1; } 50% { opacity: .35; } }
.btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 7px 12px;
  border-radius: 8px;
  border: 1px solid var(--border);
  background: var(--surface-2);
  color: var(--text);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background .12s, border-color .12s;
}
.btn:hover:not(:disabled) { background: #242c38; border-color: #3a4658; text-decoration: none; }
.btn:disabled { opacity: .5; cursor: not-allowed; }
.btn-primary {
  background: var(--accent);
  color: var(--accent-ink);
  border-color: var(--accent);
  font-weight: 600;
}
.btn-primary:hover:not(:disabled) { background: #fde047; border-color: #fde047; }
.btn-danger { color: #fca5a5; border-color: rgba(239,68,68,.35); }
.btn-danger:hover:not(:disabled) { background: rgba(239,68,68,.15); border-color: rgba(239,68,68,.6); }
.container { max-width: 1380px; margin: 0 auto; padding: 20px 22px; }
`;

export function renderIndexPage(builds: BuildSummary[]): string {
  const rows =
    builds.length === 0
      ? `<tr><td colspan="6" style="text-align:center;padding:40px;color:var(--muted);">No Android preview builds yet. Push a PR or run the Android Preview GitHub Action.</td></tr>`
      : builds
          .map((b) => {
            const sha = b.tags.sha ?? b.sandboxName.replace(/^bonni-/, "");
            const shortSha = sha.slice(0, 7);
            const branch = b.tags.branch ?? "—";
            const pr = b.tags.pr;
            const actor = b.tags.actor ?? "—";
            const isRunning = b.status === "running";
            const prCell = pr
              ? `<a href="https://github.com/${GITHUB_REPO}/pull/${esc(pr)}" target="_blank" rel="noopener">#${esc(pr)}</a>`
              : "—";
            return `<tr>
              <td><span class="badge"><span class="dot ${isRunning ? "running" : ""}"></span>${esc(b.status)}</span></td>
              <td><a href="https://github.com/${GITHUB_REPO}/commit/${esc(sha)}" target="_blank" rel="noopener" style="font-family:var(--mono)">${esc(shortSha)}</a></td>
              <td>${prCell}</td>
              <td style="font-family:var(--mono);font-size:12px;">${esc(branch)}</td>
              <td style="color:var(--muted);font-size:13px;">${esc(actor)} · ${esc(b.createdAt.replace("T", " ").slice(0, 16))}Z</td>
              <td style="text-align:right;"><a class="btn btn-primary" href="/builds/${encodeURIComponent(b.sandboxName)}">Open Preview</a></td>
            </tr>`;
          })
          .join("\n");

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Bonni Android Previews</title>
  <style>
    ${BASE_CSS}
    .card {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 12px;
      overflow: hidden;
    }
    table { width: 100%; border-collapse: collapse; }
    th, td { padding: 12px 16px; text-align: left; border-bottom: 1px solid var(--border); font-size: 14px; }
    th { color: var(--muted); font-size: 12px; text-transform: uppercase; letter-spacing: .04em; background: var(--surface-2); }
    tr:last-child td { border-bottom: none; }
  </style>
</head>
<body>
  <header class="topbar">
    <a class="brand" href="/">
      <span>Bonni Android Previews</span>
      <span class="badge">${esc(GITHUB_REPO)}</span>
    </a>
    <a class="btn" href="https://github.com/${GITHUB_REPO}/actions/workflows/android-preview.yml" target="_blank" rel="noopener">GitHub Actions</a>
  </header>
  <main class="container">
    <div class="card">
      <table>
        <thead>
          <tr>
            <th>Status</th>
            <th>Commit</th>
            <th>PR</th>
            <th>Branch</th>
            <th>Build</th>
            <th></th>
          </tr>
        </thead>
        <tbody>${rows}</tbody>
      </table>
    </div>
  </main>
</body>
</html>`;
}

export function renderBuildPage(input: {
  sandboxName: string;
  sha?: string;
  branch?: string;
  pr?: string;
  runId?: string;
  actor?: string;
  initialStatus: string;
}): string {
  const sha = input.sha ?? input.sandboxName.replace(/^bonni-/, "");
  const shortSha = sha.slice(0, 7);

  const metaPills = [
    `<a class="badge" href="https://github.com/${GITHUB_REPO}/commit/${esc(sha)}" target="_blank" rel="noopener">${esc(shortSha)}</a>`,
    input.pr
      ? `<a class="badge" href="https://github.com/${GITHUB_REPO}/pull/${esc(input.pr)}" target="_blank" rel="noopener">PR #${esc(input.pr)}</a>`
      : "",
    input.branch ? `<span class="badge">${esc(input.branch)}</span>` : "",
    input.runId
      ? `<a class="badge" href="https://github.com/${GITHUB_REPO}/actions/runs/${esc(input.runId)}" target="_blank" rel="noopener">Run #${esc(input.runId)}</a>`
      : "",
  ]
    .filter(Boolean)
    .join("");

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>Bonni Preview · ${esc(shortSha)}</title>
  <style>
    ${BASE_CSS}
    .grid {
      display: grid;
      grid-template-columns: 400px minmax(0, 1fr);
      gap: 20px;
      align-items: start;
    }
    @media (max-width: 960px) {
      .grid { grid-template-columns: 1fr; }
    }
    .phone-card {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 16px;
      padding: 12px;
      display: flex;
      flex-direction: column;
      gap: 10px;
    }
    .phone-stage {
      position: relative;
      width: 100%;
      aspect-ratio: 720 / 1520;
      max-height: 78vh;
      background: #050608;
      border-radius: 14px;
      overflow: hidden;
      border: 1px solid var(--border);
      display: flex;
      align-items: center;
      justify-content: center;
    }
    .phone-stage iframe {
      width: 100%;
      height: 100%;
      border: 0;
      display: none;
    }
    .phone-overlay {
      padding: 24px;
      text-align: center;
      color: var(--muted);
      font-size: 14px;
      max-width: 300px;
    }
    .panel {
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 14px;
      overflow: hidden;
      display: flex;
      flex-direction: column;
    }
    .panel-section {
      padding: 14px 16px;
      border-bottom: 1px solid var(--border);
    }
    .panel-section:last-child { border-bottom: none; }
    .panel-title {
      font-size: 12px;
      text-transform: uppercase;
      letter-spacing: .05em;
      color: var(--muted);
      margin: 0 0 10px;
    }
    .row { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
    .input {
      flex: 1;
      min-width: 180px;
      background: var(--bg);
      border: 1px solid var(--border);
      border-radius: 8px;
      color: var(--text);
      padding: 7px 10px;
      font-family: var(--mono);
      font-size: 12px;
    }
    .log-box {
      background: #07090c;
      font-family: var(--mono);
      font-size: 12px;
      line-height: 1.5;
      padding: 12px 14px;
      height: 520px;
      overflow: auto;
      white-space: pre-wrap;
      word-break: break-word;
      color: #cbd5e1;
      margin: 0;
    }
    .log-err { color: #f87171; }
    .log-warn { color: #fbbf24; }
    .pill-active {
      background: #273244;
      border-color: #60a5fa;
      color: #e0f2fe;
    }
    .meta-strip { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
    .commit-title { color: var(--muted); font-size: 13px; margin-top: 2px; }
    .status-note { font-size: 12px; color: var(--muted); font-family: var(--mono); }
  </style>
</head>
<body>
  <header class="topbar">
    <div>
      <div class="meta-strip">
        <a class="brand" href="/">← Bonni Previews</a>
        ${metaPills}
        <span class="badge" id="status-badge"><span class="dot booting" id="status-dot"></span><span id="status-text">${esc(input.initialStatus)}</span></span>
      </div>
      <div class="commit-title" id="commit-title"></div>
    </div>
    <div class="row">
      <a class="btn btn-primary" id="open-viewer-btn" href="#" target="_blank" rel="noopener" style="display:none;">Open Fullscreen Viewer ↗</a>
      <button class="btn" id="start-btn" type="button">Start / Reconnect</button>
      <button class="btn btn-danger" id="stop-btn" type="button" disabled>Stop Sandbox</button>
    </div>
  </header>

  <main class="container">
    <div class="grid">
      <section class="phone-card">
        <div class="phone-stage">
          <iframe id="phone-frame" allow="clipboard-read; clipboard-write; fullscreen"></iframe>
          <div class="phone-overlay" id="phone-overlay">
            <div style="font-weight:600;color:var(--text);margin-bottom:6px;" id="overlay-title">Starting Android 16…</div>
            <div id="overlay-msg">Resuming persistent sandbox and launching Bonni (~5s).</div>
          </div>
        </div>
        <div class="row" style="justify-content:space-between;">
          <span class="status-note" id="session-note">Sandbox: ${esc(input.sandboxName)}</span>
          <a class="status-note" id="screenshot-link" href="/api/builds/${encodeURIComponent(input.sandboxName)}/screenshot" target="_blank" rel="noopener">Screenshot PNG ↗</a>
        </div>
      </section>

      <section class="panel">
        <div class="panel-section">
          <h2 class="panel-title">App Controls</h2>
          <div class="row" style="margin-bottom:10px;">
            <button class="btn" id="relaunch-btn" type="button" disabled>Relaunch Bonni</button>
            <button class="btn" id="deeplink-cart-btn" type="button" disabled>Open bonni://cart</button>
            <button class="btn" id="reset-btn" type="button" disabled>Reset Phone &amp; Reinstall</button>
          </div>
          <form class="row" id="deeplink-form">
            <input class="input" id="deeplink-input" type="text" placeholder="bonni://cart" value="bonni://cart" />
            <button class="btn" id="deeplink-submit" type="submit" disabled>Send Deep Link</button>
          </form>
        </div>

        <div class="panel-section">
          <div class="row" style="justify-content:space-between;margin-bottom:10px;">
            <div class="row">
              <span class="panel-title" style="margin:0;">Logcat</span>
              <button class="btn pill-active" data-filter="attentive" type="button">Attentive + Bonni</button>
              <button class="btn" data-filter="errors" type="button">Errors</button>
              <button class="btn" data-filter="all" type="button">All</button>
            </div>
            <div class="row">
              <label style="font-size:12px;color:var(--muted);display:flex;align-items:center;gap:5px;">
                <input type="checkbox" id="auto-logs" checked /> Auto (3s)
              </label>
              <button class="btn" id="refresh-logs-btn" type="button">Refresh</button>
              <button class="btn" id="copy-logs-btn" type="button">Copy</button>
            </div>
          </div>
          <pre class="log-box" id="log-box">Waiting for Android sandbox…</pre>
        </div>
      </section>
    </div>
  </main>

  <script>
    const SANDBOX_NAME = ${JSON.stringify(input.sandboxName)};
    let currentFilter = "attentive";
    let isRunning = false;
    let logTimer = null;

    const statusDot = document.getElementById("status-dot");
    const statusText = document.getElementById("status-text");
    const commitTitle = document.getElementById("commit-title");
    const phoneFrame = document.getElementById("phone-frame");
    const phoneOverlay = document.getElementById("phone-overlay");
    const overlayTitle = document.getElementById("overlay-title");
    const overlayMsg = document.getElementById("overlay-msg");
    const openViewerBtn = document.getElementById("open-viewer-btn");
    const sessionNote = document.getElementById("session-note");
    const startBtn = document.getElementById("start-btn");
    const stopBtn = document.getElementById("stop-btn");
    const relaunchBtn = document.getElementById("relaunch-btn");
    const deeplinkCartBtn = document.getElementById("deeplink-cart-btn");
    const deeplinkSubmit = document.getElementById("deeplink-submit");
    const resetBtn = document.getElementById("reset-btn");
    const logBox = document.getElementById("log-box");
    const autoLogs = document.getElementById("auto-logs");

    function setControlsEnabled(running) {
      isRunning = running;
      stopBtn.disabled = !running;
      relaunchBtn.disabled = !running;
      deeplinkCartBtn.disabled = !running;
      deeplinkSubmit.disabled = !running;
      resetBtn.disabled = !running;
    }

    function setStatus(state, label) {
      statusDot.className = "dot " + state;
      statusText.textContent = label;
    }

    async function startSandbox(reset = false) {
      setStatus("booting", reset ? "resetting…" : "booting…");
      startBtn.disabled = true;
      setControlsEnabled(false);
      phoneFrame.style.display = "none";
      phoneOverlay.style.display = "block";
      overlayTitle.textContent = reset ? "Resetting Android 16…" : "Starting Android 16…";
      overlayMsg.textContent = "Resuming sandbox and launching Bonni (~5s).";

      try {
        const res = await fetch("/api/builds/" + encodeURIComponent(SANDBOX_NAME) + "/start", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ reset }),
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));

        setStatus("running", "running");
        setControlsEnabled(true);
        openViewerBtn.href = data.liveUrl;
        openViewerBtn.style.display = "inline-flex";
        phoneFrame.src = data.embedUrl || data.liveUrl;
        phoneFrame.style.display = "block";
        phoneOverlay.style.display = "none";

        const details = [];
        if (data.bootSeconds != null) details.push("booted in " + data.bootSeconds + "s");
        if (data.appPid) details.push("bonni pid " + data.appPid);
        if (data.expiresAt) details.push("auto-stops " + new Date(data.expiresAt).toLocaleTimeString());
        sessionNote.textContent = details.join(" · ") || ("Sandbox: " + SANDBOX_NAME);

        if (data.meta && data.meta.commitTitle) {
          commitTitle.textContent = data.meta.commitTitle;
        }

        await refreshLogs();
        scheduleLogPolling();
      } catch (err) {
        setStatus("error", "error");
        overlayTitle.textContent = "Could not start sandbox";
        overlayMsg.textContent = err.message;
      } finally {
        startBtn.disabled = false;
      }
    }

    async function stopSandbox() {
      stopBtn.disabled = true;
      setStatus("booting", "stopping…");
      try {
        const res = await fetch("/api/builds/" + encodeURIComponent(SANDBOX_NAME) + "/stop", { method: "POST" });
        const data = await res.json().catch(() => ({}));
        if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));
        setStatus("", "stopped");
        setControlsEnabled(false);
        clearInterval(logTimer);
        phoneFrame.src = "about:blank";
        phoneFrame.style.display = "none";
        phoneOverlay.style.display = "block";
        openViewerBtn.style.display = "none";
        overlayTitle.textContent = "Sandbox stopped";
        overlayMsg.textContent = "State is snapshotted. Click Start / Reconnect to resume (~5s).";
      } catch (err) {
        setStatus("error", "stop failed");
        stopBtn.disabled = false;
        sessionNote.textContent = "Stop failed: " + err.message;
      }
    }

    async function relaunch(deepLink) {
      const res = await fetch("/api/builds/" + encodeURIComponent(SANDBOX_NAME) + "/relaunch", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(deepLink ? { deepLink } : {}),
      });
      if (!res.ok) {
        const d = await res.json().catch(() => ({}));
        alert(d.error || "Relaunch failed");
        return;
      }
      setTimeout(refreshLogs, 800);
    }

    async function refreshLogs() {
      if (!isRunning) return;
      try {
        const res = await fetch("/api/builds/" + encodeURIComponent(SANDBOX_NAME) + "/logs?filter=" + encodeURIComponent(currentFilter));
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));
        if (data.status !== "running") {
          setStatus("", data.status);
          setControlsEnabled(false);
          return;
        }
        if (!data.lines || data.lines.length === 0) {
          logBox.textContent = "(no matching logcat lines yet)";
          return;
        }
        const atBottom = logBox.scrollHeight - logBox.scrollTop - logBox.clientHeight < 40;
        logBox.innerHTML = data.lines.map((line) => {
          const escaped = line.replaceAll("&","&amp;").replaceAll("<","&lt;").replaceAll(">","&gt;");
          if (/\\s[EF]\\/|AndroidRuntime|FATAL|Exception/.test(line)) return '<span class="log-err">' + escaped + '</span>';
          if (/\\sW\\//.test(line)) return '<span class="log-warn">' + escaped + '</span>';
          return escaped;
        }).join("\\n");
        if (atBottom) logBox.scrollTop = logBox.scrollHeight;
      } catch (err) {
        logBox.textContent = "Log fetch error: " + err.message;
      }
    }

    function scheduleLogPolling() {
      clearInterval(logTimer);
      logTimer = setInterval(() => {
        if (autoLogs.checked && isRunning) refreshLogs();
      }, 3000);
    }

    startBtn.addEventListener("click", () => startSandbox(false));
    stopBtn.addEventListener("click", stopSandbox);
    relaunchBtn.addEventListener("click", () => relaunch());
    deeplinkCartBtn.addEventListener("click", () => relaunch("bonni://cart"));
    resetBtn.addEventListener("click", () => {
      if (confirm("Reset phone storage and reinstall Bonni?")) startSandbox(true);
    });
    document.getElementById("deeplink-form").addEventListener("submit", (e) => {
      e.preventDefault();
      const val = document.getElementById("deeplink-input").value.trim();
      if (val) relaunch(val);
    });
    document.getElementById("refresh-logs-btn").addEventListener("click", refreshLogs);
    document.getElementById("copy-logs-btn").addEventListener("click", () => {
      navigator.clipboard.writeText(logBox.textContent || "");
    });
    document.querySelectorAll("[data-filter]").forEach((btn) => {
      btn.addEventListener("click", () => {
        currentFilter = btn.dataset.filter;
        document.querySelectorAll("[data-filter]").forEach((b) => b.classList.remove("pill-active"));
        btn.classList.add("pill-active");
        refreshLogs();
      });
    });

    startSandbox(false);
  </script>
</body>
</html>`;
}
