import http from "node:http";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import { spawn } from "node:child_process";
import readline from "node:readline";

const PORT = Number(process.env.GPT_GATEWAY_BRIDGE_PORT || 28911);
const HOST = "127.0.0.1";
const CODEX_BIN = process.env.CODEX_BIN || (process.platform === "win32" ? "codex.exe" : "codex");
const DATA_DIR = process.env.GPT_GATEWAY_BRIDGE_HOME ||
  path.join(process.env.APPDATA || path.join(os.homedir(), ".config"), "GPTGatewayBridge");
const CLIENTS_FILE = path.join(DATA_DIR, "paired-clients.json");
const THREADS_FILE = path.join(DATA_DIR, "threads.json");
const MAX_BODY = 64 * 1024;

fs.mkdirSync(DATA_DIR, { recursive: true });

const sha = (value) => crypto.createHash("sha256").update(value).digest("hex");
const safeEqual = (a, b) => {
  const aa = Buffer.from(String(a));
  const bb = Buffer.from(String(b));
  return aa.length === bb.length && crypto.timingSafeEqual(aa, bb);
};
const readJson = (file, fallback) => {
  try { return JSON.parse(fs.readFileSync(file, "utf8")); } catch { return fallback; }
};
const writeJson = (file, value) => {
  const temp = file + ".tmp";
  fs.writeFileSync(temp, JSON.stringify(value, null, 2), { encoding: "utf8" });
  fs.renameSync(temp, file);
};

class EventHub {
  constructor() { this.seq = 0; this.history = []; this.clients = new Set(); }
  publish(type, data) {
    const event = { id: ++this.seq, type, data, at: new Date().toISOString() };
    this.history.push(event);
    if (this.history.length > 250) this.history.shift();
    for (const res of this.clients) this.write(res, event);
  }
  write(res, event) {
    res.write(`id: ${event.id}\nevent: ${event.type}\ndata: ${JSON.stringify(event.data)}\n\n`);
  }
  subscribe(req, res) {
    res.writeHead(200, {
      "Content-Type": "text/event-stream; charset=utf-8",
      "Cache-Control": "no-cache, no-transform",
      "Connection": "keep-alive",
      "X-Accel-Buffering": "no"
    });
    res.write(": connected\n\n");
    const cursorHeader = req.headers["last-event-id"];
    if (cursorHeader !== undefined) {
      const last = Number(cursorHeader || 0);
      for (const event of this.history) if (event.id > last) this.write(res, event);
    }
    this.clients.add(res);
    const heartbeat = setInterval(() => {
      if (!res.destroyed && !res.writableEnded) res.write(": keep-alive\n\n");
    }, 25_000);
    const cleanup = () => {
      clearInterval(heartbeat);
      this.clients.delete(res);
    };
    res.once("close", cleanup);
  }
}

class CodexAppServer {
  constructor(events) {
    this.events = events;
    this.proc = null;
    this.ready = null;
    this.nextId = 1;
    this.pending = new Map();
    this.approvals = new Map();
  }

  async ensureStarted() {
    if (this.ready) return this.ready;
    this.ready = new Promise((resolve, reject) => {
      const proc = spawn(CODEX_BIN, ["app-server"], {
        stdio: ["pipe", "pipe", "pipe"],
        windowsHide: true,
        shell: process.platform === "win32"
      });
      this.proc = proc;
      const out = readline.createInterface({ input: proc.stdout });
      const err = readline.createInterface({ input: proc.stderr });
      out.on("line", (line) => this.onLine(line));
      err.on("line", () => {
        // Codex stderr can contain local paths or sensitive diagnostics; do not forward it.
      });
      proc.once("error", (error) => {
        this.ready = null;
        reject(new Error(`无法启动 Codex App Server（${CODEX_BIN}）：${error.message}`));
      });
      proc.once("exit", (code) => {
        this.proc = null;
        this.ready = null;
        this.events.publish("codex.disconnected", { code });
        for (const pending of this.pending.values()) pending.reject(new Error("Codex App Server 已退出。"));
        this.pending.clear();
      });
      this.request("initialize", {
        clientInfo: { name: "gpt_gateway_pc_bridge", title: "GPT Gateway PC Bridge", version: "0.3.0" }
      }, 30000).then(() => {
        this.notify("initialized", {});
        resolve(true);
        this.events.publish("codex.connected", { command: CODEX_BIN });
      }).catch(reject);
    });
    return this.ready;
  }

  onLine(line) {
    let message;
    try { message = JSON.parse(line); } catch { return; }
    if (Object.hasOwn(message, "id") && Object.hasOwn(message, "method")) {
      const method = String(message.method);
      if (method === "item/commandExecution/requestApproval" ||
          method === "item/fileChange/requestApproval") {
        this.approvals.set(String(message.id), message);
        this.events.publish("approval.required", {
          requestId: String(message.id), method, params: message.params || {}
        });
      } else {
        this.proc.stdin.write(JSON.stringify({
          id: message.id,
          error: { code: -32601, message: "Unsupported Codex client request." }
        }) + "\n");
      }
      return;
    }
    if (Object.hasOwn(message, "id")) {
      const pending = this.pending.get(String(message.id));
      if (!pending) return;
      this.pending.delete(String(message.id));
      if (message.error) pending.reject(new Error(message.error.message || "Codex RPC error"));
      else pending.resolve(message.result);
      return;
    }
    if (message.method) {
      const data = message.params || {};
      if (message.method === "turn/completed") this.events.publish("turn.completed", data);
      else if (message.method === "item/agentMessage/delta") this.events.publish("message.delta", data);
      else if (message.method === "item/started") this.events.publish("item.started", data);
      else if (message.method === "item/completed") this.events.publish("item.completed", data);
      else this.events.publish("codex.event", { method: message.method, params: data });
    }
  }

  request(method, params = {}, timeoutMs = 30000) {
    if (!this.proc?.stdin?.writable) return Promise.reject(new Error("Codex App Server 尚未启动。"));
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(String(id));
        reject(new Error(`Codex 请求超时：${method}`));
      }, timeoutMs);
      this.pending.set(String(id), {
        resolve: (value) => { clearTimeout(timer); resolve(value); },
        reject: (error) => { clearTimeout(timer); reject(error); }
      });
      this.proc.stdin.write(JSON.stringify({ id, method, params }) + "\n");
    });
  }

  notify(method, params = {}) {
    if (this.proc?.stdin?.writable) this.proc.stdin.write(JSON.stringify({ method, params }) + "\n");
  }

  async answerApproval(requestId, result) {
    const request = this.approvals.get(String(requestId));
    if (!request) throw new Error("审批请求不存在或已过期。");
    const decision = result?.decision;
    const allowed = new Set(["accept", "acceptForSession", "decline", "cancel"]);
    if (!allowed.has(decision)) throw new Error("不支持的审批决定。");
    this.proc.stdin.write(JSON.stringify({ id: request.id, result: { decision } }) + "\n");
    this.approvals.delete(String(requestId));
    this.events.publish("approval.resolved", { requestId: String(requestId), decision });
  }
}

const events = new EventHub();
const codex = new CodexAppServer(events);
let pairCode = String(crypto.randomInt(100000, 1000000));
let pairAttempts = 0;
let pairLockedUntil = 0;
const clients = readJson(CLIENTS_FILE, []);
const threads = readJson(THREADS_FILE, []);

function json(res, status, value) {
  const body = JSON.stringify(value);
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" });
  res.end(body);
}
function readBody(req) {
  return new Promise((resolve, reject) => {
    let body = "";
    req.on("data", chunk => {
      body += chunk;
      if (Buffer.byteLength(body) > MAX_BODY) {
        reject(new Error("请求正文超过 64 KiB。"));
        req.destroy();
      }
    });
    req.on("end", () => {
      try { resolve(body ? JSON.parse(body) : {}); }
      catch { reject(new Error("请求正文不是有效 JSON。")); }
    });
    req.on("error", reject);
  });
}
function authorized(req) {
  const token = (req.headers.authorization || "").replace(/^Bearer\s+/i, "");
  if (!token) return false;
  const digest = sha(token);
  return clients.some(client => safeEqual(client.tokenHash, digest) && client.revoked !== true);
}
function requireAuth(req, res) {
  if (authorized(req)) return true;
  json(res, 401, { error: { code: "unauthorized", message: "需要先完成设备配对。" } });
  return false;
}
function saveThreads() { writeJson(THREADS_FILE, threads.slice(-200)); }

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, `http://${HOST}:${PORT}`);
    if (req.method === "GET" && url.pathname === "/healthz") {
      return json(res, 200, { status: "ok", service: "gpt-gateway-pc-bridge", port: PORT });
    }
    if (req.method === "POST" && url.pathname === "/pair") {
      if (Date.now() < pairLockedUntil) return json(res, 429, { error: "配对尝试过多，请稍后重启 Bridge 后再试。" });
      const body = await readBody(req);
      if (!safeEqual(String(body.code || ""), pairCode)) {
        pairAttempts++;
        if (pairAttempts >= 5) pairLockedUntil = Date.now() + 5 * 60 * 1000;
        return json(res, 403, { error: "配对码无效。" });
      }
      pairAttempts = 0;
      pairCode = String(crypto.randomInt(100000, 1000000));
      const token = crypto.randomBytes(32).toString("base64url");
      clients.push({ id: crypto.randomUUID(), name: String(body.deviceName || "Mobile device").slice(0, 80), tokenHash: sha(token), createdAt: new Date().toISOString() });
      writeJson(CLIENTS_FILE, clients);
      return json(res, 200, { accessToken: token, tokenType: "Bearer", paired: true });
    }
    if (!url.pathname.startsWith("/v1/")) return json(res, 404, { error: "not_found" });
    if (!requireAuth(req, res)) return;
    if (req.method === "GET" && url.pathname === "/v1/status") {
      return json(res, 200, { status: codex.proc ? "connected" : "stopped", pairedDevices: clients.filter(c => !c.revoked).length, pendingApprovals: codex.approvals.size });
    }
    if (req.method === "GET" && url.pathname === "/v1/events") return events.subscribe(req, res);
    if (req.method === "GET" && url.pathname === "/v1/models") {
      await codex.ensureStarted();
      const result = await codex.request("model/list", {});
      return json(res, 200, result);
    }
    if (req.method === "GET" && url.pathname === "/v1/threads") {
      return json(res, 200, { data: threads });
    }
    if (req.method === "POST" && url.pathname === "/v1/threads") {
      const body = await readBody(req);
      await codex.ensureStarted();
      const params = {};
      if (typeof body.model === "string" && body.model.trim()) params.model = body.model.trim();
      const configuredCwd = process.env.CODEX_WORKDIR || process.cwd();
      params.cwd = configuredCwd;
      const result = await codex.request("thread/start", params);
      const thread = { id: result.thread.id, model: params.model || null, cwd: configuredCwd, createdAt: new Date().toISOString(), lastTurnId: null };
      threads.push(thread);
      saveThreads();
      return json(res, 201, { thread });
    }
    const resumeMatch = url.pathname.match(/^\/v1\/threads\/([^/]+)\/resume$/);
    if (req.method === "POST" && resumeMatch) {
      const thread = threads.find(item => item.id === decodeURIComponent(resumeMatch[1]));
      if (!thread) return json(res, 404, { error: "thread_not_found" });
      await codex.ensureStarted();
      const result = await codex.request("thread/resume", { threadId: thread.id, cwd: thread.cwd });
      return json(res, 200, result);
    }
    const turnMatch = url.pathname.match(/^\/v1\/threads\/([^/]+)\/turn$/);
    if (req.method === "POST" && turnMatch) {
      const body = await readBody(req);
      const thread = threads.find(item => item.id === decodeURIComponent(turnMatch[1]));
      if (!thread) return json(res, 404, { error: "thread_not_found" });
      if (typeof body.text !== "string" || !body.text.trim()) return json(res, 400, { error: "text_required" });
      await codex.ensureStarted();
      const result = await codex.request("turn/start", {
        threadId: thread.id,
        input: [{ type: "text", text: body.text.trim() }]
      });
      thread.lastTurnId = result.turn?.id || null;
      thread.updatedAt = new Date().toISOString();
      saveThreads();
      return json(res, 202, { turn: result.turn || null });
    }
    const interruptMatch = url.pathname.match(/^\/v1\/threads\/([^/]+)\/interrupt$/);
    if (req.method === "POST" && interruptMatch) {
      const thread = threads.find(item => item.id === decodeURIComponent(interruptMatch[1]));
      if (!thread || !thread.lastTurnId) return json(res, 404, { error: "active_turn_not_found" });
      await codex.ensureStarted();
      const result = await codex.request("turn/interrupt", { threadId: thread.id, turnId: thread.lastTurnId });
      return json(res, 200, result || { interrupted: true });
    }
    const approvalMatch = url.pathname.match(/^\/v1\/approvals\/([^/]+)$/);
    if (req.method === "POST" && approvalMatch) {
      const body = await readBody(req);
      await codex.answerApproval(decodeURIComponent(approvalMatch[1]), body);
      return json(res, 200, { resolved: true });
    }
    return json(res, 404, { error: "not_found" });
  } catch (error) {
    return json(res, 500, { error: { code: "bridge_error", message: String(error.message || error).slice(0, 500) } });
  }
});

server.listen(PORT, HOST, () => {
  console.log(`GPT Gateway PC Bridge listening on http://${HOST}:${PORT}`);
  console.log("One-time device pairing code:", pairCode);
  console.log("Remote access is intentionally not enabled by this process.");
  console.log("Use a private Tailnet HTTPS proxy only after reviewing the bridge security settings.");
});
process.on("SIGINT", () => { server.close(); codex.proc?.kill(); process.exit(0); });
process.on("SIGTERM", () => { server.close(); codex.proc?.kill(); process.exit(0); });
