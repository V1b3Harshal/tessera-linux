#!/usr/bin/env node
/**
 * Minimal MCP server for Camoufox (daijro/camoufox), built directly on the
 * official launcher. No camofox-browser, no camoufox-js.
 *
 * Transport: stdio, newline-delimited JSON-RPC 2.0.
 * State: one browser + one page per server process, launched lazily.
 */
import { Camoufox } from "/opt/camoufox-official/node_modules/camoufox/dist/index.js";
import { generateFingerprint } from "/opt/camoufox-official/node_modules/camoufox/dist/fingerprints.js";
import { execFile } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const IDLE_MS = Number(process.env.CAMOUFOX_IDLE_MS || 10 * 60 * 1000);
const MAX_TEXT = Number(process.env.CAMOUFOX_MAX_TEXT || 12000);

// By default let Camoufox draw the locale from its fingerprint, like every other
// identity field. Set CAMOUFOX_LOCALE=en-US to force one when you need stable
// page language.
const LOCALE = process.env.CAMOUFOX_LOCALE || "auto";

// The visible desktop belongs to Tessera: display.start/stop/status over the
// agent bridge (Xvfb + x11vnc on loopback, viewed in AVNC). This server only
// launches the browser onto that screen. Tessera allocates the X display and
// the VNC port at start; nothing here assumes either, and every display call
// carries the id the bridge returned.
const TESSERA_CLI = process.env.TESSERA_MCP || "/run/tessera/tessera-mcp";

// Named stores for the opt-in session modes. Nothing below is used unless a
// caller asks for it: the default launch is still a throwaway context with a
// freshly drawn identity.
const DATA_DIR = path.join(os.homedir(), ".config", "camoufox");
const PROFILE_DIR = path.join(DATA_DIR, "profiles");
const IDENTITY_DIR = path.join(DATA_DIR, "identities");
const IDENTITY_OS = new Set(["windows", "macos", "linux"]);
const NAME_RE = /^[a-z0-9][a-z0-9._-]{0,39}$/i;

let browser = null;
let page = null;
let idleTimer = null;
// What the running browser was launched as; null means the default behavior.
let session = { id: null, profile: null, identity: null, identityOs: null, mode: "headless", display: null, vnc: null, owned: false };

function log(...a) {
  process.stderr.write(`[camoufox-mcp] ${a.join(" ")}\n`);
}

function safeName(value, what) {
  const name = String(value ?? "").trim();
  if (!NAME_RE.test(name)) {
    throw new Error(
      `invalid ${what} name ${JSON.stringify(value)}: letters, digits, dot, dash or underscore, max 40`,
    );
  }
  return name;
}

function profilePath(name) {
  return path.join(PROFILE_DIR, safeName(name, "profile"));
}

function identityPath(name) {
  return path.join(IDENTITY_DIR, safeName(name, "identity") + ".json");
}

/** Read identity <name>, or null when it has not been created yet. */
function readIdentity(name) {
  const file = identityPath(name);
  if (!fs.existsSync(file)) return null;
  try {
    return JSON.parse(fs.readFileSync(file, "utf-8"));
  } catch (error) {
    throw new Error(`identity "${name}" is unreadable: ${error.message}`);
  }
}

/** Read identity <name>, generating and saving it from fpgen on first use. */
function ensureIdentity(name, identityOs) {
  const existing = readIdentity(name);
  if (existing) return existing;
  fs.mkdirSync(IDENTITY_DIR, { recursive: true, mode: 0o700 });
  const fp = generateFingerprint(identityOs ? { os: identityOs } : {});
  fs.writeFileSync(identityPath(name), JSON.stringify(fp, null, 2), { mode: 0o600 });
  log(`created identity "${name}" (${identityOs || "fpgen draw"})`);
  return fp;
}

async function closeBrowser() {
  if (!browser) return;
  try { await browser.close(); } catch {}
  browser = null;
  page = null;
}

/** Launch (or reuse) a browser for the requested profile/identity pair. */
async function launchSession(next, mode = "headless") {
  const same =
    browser &&
    session.profile === next.profile &&
    session.identity === next.identity &&
    session.mode === mode &&
    (mode !== "display" || session.display === next.display);
  if (same) return;

  if (browser) {
    log("session changed, closing the running browser");
    await closeBrowser();
  }
  session = { ...next, mode, display: next.display ?? session.display, vnc: next.vnc ?? session.vnc };

  const opts = { headless: mode !== "display" };
  if (mode === "display") {
    if (!session.display) throw new Error("no Tessera display: call browser_display start first");
    // Render into Tessera's existing Xvfb instead of letting Camoufox start
    // its own. env is passed through to the browser process.
    opts.env = {
      ...process.env,
      DISPLAY: session.display,
      GDK_BACKEND: "x11",
      MOZ_ENABLE_WAYLAND: "0",
    };
    delete opts.env.WAYLAND_DISPLAY;
    if (!session.identity) {
      // Bound the drawn identity to the desktop we actually show. Without this
      // the fingerprint picks its own screen (often taller than the display)
      // and the browser window hangs off the bottom of the view.
      const [w, h] = String(process.env.CAMOUFOX_DISPLAY_SIZE || "1280x800x24")
        .split("x")
        .map(Number);
      opts.screen = { minWidth: w, maxWidth: w, minHeight: h, maxHeight: h };
      opts.window = [w, Math.max(600, h - 40)];
    }
  }
  if (LOCALE && LOCALE !== "auto") {
    opts.locale = LOCALE.includes("-") ? [LOCALE, LOCALE.split("-")[0]] : [LOCALE];
  }
  if (session.profile) {
    const dir = profilePath(session.profile);
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    opts.user_data_dir = dir;
    opts.persistent_context = true;
  }
  if (session.identity) {
    opts.fingerprint = ensureIdentity(session.identity, session.identityOs);
    // A saved identity is a deliberate choice; silence the custom-fingerprint warning.
    opts.i_know_what_im_doing = true;
  }

  log(
    `launching camoufox (${mode === "display" ? `headed on ${session.display}` : "headless"}, ` +
      `profile=${session.profile || "throwaway"}, ` +
      `identity=${session.identity || "drawn"})`,
  );
  browser = await Camoufox(opts);
}

/** Call one Tessera bridge tool and return its parsed JSON result. */
function runBridge(tool, args = {}) {
  return new Promise((resolve, reject) => {
    execFile(
      TESSERA_CLI,
      ["call", tool, JSON.stringify(args)],
      { timeout: 60000 },
      (error, stdout, stderr) => {
        if (error) {
          const detail = (stderr || stdout || error.message).trim();
          reject(new Error(`tessera ${tool}: ${detail}`));
          return;
        }
        const text = (stdout || "").trim();
        try {
          resolve(JSON.parse(text));
        } catch {
          reject(new Error(`tessera ${tool}: unexpected output: ${text.slice(0, 300)}`));
        }
      },
    );
  });
}

/** Close the browser, and the display too when it only existed for that browser. */
async function closeAll() {
  const wasDisplay = session.mode === "display";
  const id = session.owned ? session.id : null;
  await closeBrowser();
  if (wasDisplay) {
    session.mode = "headless";
    session.display = null;
    session.vnc = null;
    session.id = null;
    session.owned = false;
    // Stop only the display this session started. A reused screen stays up:
    // closing a browser must never kill a screen the user opened.
    if (id) {
      try { await runBridge("display.stop", { id }); }
      catch (error) { log(error.message); }
    }
  }
  return wasDisplay;
}

function touch() {
  if (idleTimer) clearTimeout(idleTimer);
  idleTimer = setTimeout(async () => {
    if (browser) {
      log("idle timeout, closing browser");
      await closeAll();
    }
  }, IDLE_MS);
  idleTimer.unref?.();
}

async function getPage() {
  if (page && !page.isClosed()) { touch(); return page; }
  if (!browser) await launchSession(session, session.mode || "headless");
  // A persistent context usually opens with one blank tab already.
  if (typeof browser.pages === "function") {
    const open = browser.pages().find((p) => !p.isClosed());
    if (open) { page = open; touch(); return page; }
  }
  page = await browser.newPage();
  touch();
  return page;
}

/** Tag interactive elements with stable refs and read them back. */
async function collectRefs(p) {
  return p.evaluate(() => {
    const SEL = "a[href],button,input,select,textarea,[role=button],[role=link],[role=textbox],[contenteditable=true]";
    window.__cfxSeq = window.__cfxSeq || 0;
    const out = [];
    for (const el of document.querySelectorAll(SEL)) {
      if (!el.dataset.cfxRef) el.dataset.cfxRef = "e" + (++window.__cfxSeq);
      const rect = el.getBoundingClientRect();
      if (rect.width === 0 && rect.height === 0) continue;
      out.push({
        ref: el.dataset.cfxRef,
        tag: el.tagName.toLowerCase(),
        type: el.getAttribute("type") || "",
        text: (el.innerText || el.value || el.placeholder || el.getAttribute("aria-label") || "").trim().replace(/\s+/g, " ").slice(0, 90),
      });
    }
    return out;
  });
}

function fmtRefs(refs) {
  if (!refs.length) return "(no interactive elements)";
  return refs.map(r => `[${r.ref}] ${r.tag}${r.type ? "[" + r.type + "]" : ""} ${JSON.stringify(r.text)}`).join("\n");
}

async function describe(p, { includeText = true } = {}) {
  const refs = await collectRefs(p);
  const title = await p.title().catch(() => "");
  let text = "";
  if (includeText) {
    text = await p.evaluate(() => document.body ? document.body.innerText : "").catch(() => "");
    if (text.length > MAX_TEXT) text = text.slice(0, MAX_TEXT) + "\n…[truncated]";
  }
  return [
    `url: ${p.url()}`,
    `title: ${title}`,
    "",
    "interactive:",
    fmtRefs(refs),
    ...(includeText ? ["", "text:", text] : []),
  ].join("\n");
}

function refSel(ref) {
  if (!/^e\d+$/.test(String(ref))) throw new Error(`bad ref: ${ref}`);
  return `[data-cfx-ref="${ref}"]`;
}

// ---------- opt-in session modes ----------

function fmtSize(bytes) {
  if (bytes >= 1 << 30) return (bytes / (1 << 30)).toFixed(1) + " GB";
  if (bytes >= 1 << 20) return Math.round(bytes / (1 << 20)) + " MB";
  if (bytes >= 1 << 10) return Math.round(bytes / (1 << 10)) + " KB";
  return bytes + " B";
}

function dirSize(dir) {
  let total = 0;
  try {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const p = path.join(dir, entry.name);
      if (entry.isDirectory()) total += dirSize(p);
      else if (entry.isFile()) total += fs.statSync(p).size;
    }
  } catch {}
  return total;
}

function describeSession() {
  const lines = [
    `browser      : ${browser ? "running" : "not running (starts on next call)"}`,
    `mode         : ${session.mode === "display" ? `headed on ${session.display}` : "headless"}`,
    `profile      : ${session.profile || "throwaway (deleted on close)"}`,
    `identity     : ${session.identity ? `${session.identity} (pinned)` : "drawn fresh each launch"}`,
  ];
  if (session.profile) lines.push(`profile dir  : ${profilePath(session.profile)}`);
  if (session.identity) lines.push(`identity file: ${identityPath(session.identity)}`);
  if (session.mode === "display" && session.vnc) {
    lines.push(`view         : vnc://127.0.0.1:${session.vnc} in AVNC (com.gaurav.avnc)`);
  }
  return lines.join("\n");
}

function listProfiles() {
  const profiles = fs.existsSync(PROFILE_DIR)
    ? fs.readdirSync(PROFILE_DIR, { withFileTypes: true })
        .filter((e) => e.isDirectory())
        .sort((a, b) => a.name.localeCompare(b.name))
    : [];
  const identities = fs.existsSync(IDENTITY_DIR)
    ? fs.readdirSync(IDENTITY_DIR).filter((n) => n.endsWith(".json")).sort()
    : [];

  const lines = [`profiles (${profiles.length}) in ${PROFILE_DIR}`];
  if (!profiles.length) lines.push("  (none)");
  for (const entry of profiles) {
    const p = path.join(PROFILE_DIR, entry.name);
    const used = fs.statSync(p).mtime.toISOString().slice(0, 16).replace("T", " ");
    lines.push(`  ${entry.name.padEnd(20)} ${fmtSize(dirSize(p)).padStart(8)}  last used ${used}`);
  }

  lines.push("", `identities (${identities.length}) in ${IDENTITY_DIR}`);
  if (!identities.length) lines.push("  (none)");
  for (const file of identities) lines.push(`  ${file.replace(/\.json$/, "")}`);
  return lines.join("\n");
}

async function sessionTool(args = {}) {
  const action = args.action || "status";
  if (action === "status") return describeSession();
  if (action === "list") return listProfiles();

  if (action === "use") {
    const next = {
      profile: args.profile ? safeName(args.profile, "profile") : null,
      identity: args.identity ? safeName(args.identity, "identity") : null,
      identityOs: args.identity_os || null,
    };
    if (next.identityOs && !next.identity) throw new Error("identity_os needs an identity name");
    if (next.identityOs && !IDENTITY_OS.has(next.identityOs)) {
      throw new Error(`identity_os must be one of: ${[...IDENTITY_OS].join(", ")}`);
    }
    await launchSession(next, "headless");
    touch();
    return "session set\n" + describeSession();
  }

  if (action === "delete") {
    const target = args.target || "profile";
    if (target === "profile") {
      const name = safeName(args.profile, "profile");
      if (session.profile === name && browser) await closeBrowser();
      const dir = profilePath(name);
      if (!fs.existsSync(dir)) throw new Error(`no profile named "${name}"`);
      const size = fmtSize(dirSize(dir));
      fs.rmSync(dir, { recursive: true, force: true });
      if (session.profile === name) session.profile = null;
      return `deleted profile "${name}" (${size})`;
    }
    if (target === "identity") {
      const name = safeName(args.identity, "identity");
      const file = identityPath(name);
      if (!fs.existsSync(file)) throw new Error(`no identity named "${name}"`);
      fs.rmSync(file, { force: true });
      if (session.identity === name) session.identity = null;
      return `deleted identity "${name}"`;
    }
    throw new Error(`unknown target: ${target}`);
  }

  throw new Error(`unknown action: ${action}`);
}

async function displayTool(args = {}) {
  const action = args.action || "status";

  if (action === "status") {
    let info;
    try { info = await runBridge("display.status"); }
    catch (error) { info = { error: error.message }; }
    return `${JSON.stringify(info, null, 2)}\n\n${describeSession()}`;
  }

  if (action === "stop") {
    const id = args.id || session.id;
    if (!id) throw new Error("no display id: pass id from browser_display status");
    await closeBrowser();
    session.mode = "headless";
    session.display = null;
    session.vnc = null;
    session.id = null;
    session.owned = false;
    try { return JSON.stringify(await runBridge("display.stop", { id }), null, 2); }
    catch (error) { return error.message; }
  }

  if (action === "start") {
    if (args.identity_os && !IDENTITY_OS.has(args.identity_os)) {
      throw new Error(`identity_os must be one of: ${[...IDENTITY_OS].join(", ")}`);
    }
    // Reuse a running display when there is one; only start one when the phone
    // has no screen up. The bridge returns the id, display and ports it chose.
    let info;
    const live = await runBridge("display.status").catch(() => ({ displays: [] }));
    const displays = Array.isArray(live.displays) ? live.displays : [];
    const ready = displays.find((d) => d.ready) || displays[0];
    if (ready) {
      info = ready;
    } else {
      info = await runBridge("display.start");
    }
    const next = {
      id: info.id,
      profile: args.profile ? safeName(args.profile, "profile") : session.profile,
      identity: args.identity ? safeName(args.identity, "identity") : session.identity,
      identityOs: args.identity_os || session.identityOs,
      display: info.display,
      vnc: info.vnc,
      // Only a screen this server starts may be stopped when the browser closes.
      owned: session.id === info.id ? session.owned : !ready,
    };
    await launchSession(next, "display");
    // Hand the screen to AVNC, the phone's VNC viewer.
    let opened = "";
    try {
      const shown = await runBridge("display.open", { id: info.id });
      if (shown && shown.opened) opened = `opened in AVNC: ${shown.url}`;
    } catch (error) { log(error.message); }
    const lines = [
      `display ${info.display} on vnc://127.0.0.1:${info.vnc}`,
      `viewer: AVNC (com.gaurav.avnc); display.install opens its store page if missing`,
      ...(opened ? [opened] : []),
    ];
    if (args.url) {
      const p = await getPage();
      await p.goto(args.url, { waitUntil: "domcontentloaded", timeout: 60000 });
      lines.push(`page: ${await p.title().catch(() => args.url)}`);
    }
    lines.push("", describeSession());
    return lines.join("\n");
  }

  throw new Error(`unknown action: ${action}`);
}

const TOOLS = [
  {
    name: "browser_open",
    description: "Open a URL in the stealth browser (Camoufox). Returns page text and interactive element refs. Reuses the current tab.",
    inputSchema: {
      type: "object",
      properties: {
        url: { type: "string", description: "URL to open" },
        wait_until: { type: "string", enum: ["load", "domcontentloaded", "networkidle"], description: "Default domcontentloaded" },
      },
      required: ["url"],
    },
  },
  {
    name: "browser_snapshot",
    description: "Re-read the current page: URL, title, interactive element refs, and visible text.",
    inputSchema: {
      type: "object",
      properties: { include_text: { type: "boolean", description: "Include visible text (default true)" } },
    },
  },
  {
    name: "browser_click",
    description: "Click an element by its ref (e.g. e12) from browser_snapshot or browser_open.",
    inputSchema: {
      type: "object",
      properties: {
        ref: { type: "string", description: "Element ref like e12" },
        wait_ms: { type: "number", description: "Extra settle time after click" },
      },
      required: ["ref"],
    },
  },
  {
    name: "browser_type",
    description: "Fill an input/textarea by ref, optionally pressing Enter afterwards.",
    inputSchema: {
      type: "object",
      properties: {
        ref: { type: "string" },
        text: { type: "string" },
        submit: { type: "boolean", description: "Press Enter after filling" },
        clear: { type: "boolean", description: "Clear the field first (default true)" },
      },
      required: ["ref", "text"],
    },
  },
  {
    name: "browser_press",
    description: "Press a keyboard key on the page (Enter, Escape, Tab, PageDown, ...).",
    inputSchema: {
      type: "object",
      properties: { key: { type: "string" } },
      required: ["key"],
    },
  },
  {
    name: "browser_navigate",
    description: "Go back, forward, or reload the current tab.",
    inputSchema: {
      type: "object",
      properties: { action: { type: "string", enum: ["back", "forward", "reload"] } },
      required: ["action"],
    },
  },
  {
    name: "browser_screenshot",
    description: "Capture a PNG of the page (or one element) and return the file path.",
    inputSchema: {
      type: "object",
      properties: {
        path: { type: "string", description: "Output path (default: /tmp/camoufox-<ts>.png)" },
        ref: { type: "string", description: "Optional element ref to capture" },
        full_page: { type: "boolean" },
      },
    },
  },
  {
    name: "browser_evaluate",
    description: "Run JavaScript in the page and return the JSON result. Use for extraction or interaction Playwright can't express.",
    inputSchema: {
      type: "object",
      properties: { expression: { type: "string", description: "Expression or function body; may be async" } },
      required: ["expression"],
    },
  },
  {
    name: "browser_session",
    description:
      "Inspect or switch the browser's profile and identity. With nothing set (the default) every launch is a throwaway profile with a freshly drawn fingerprint. A named profile keeps cookies and logins on disk across restarts; a named identity freezes the device fingerprint (UA, screen, timezone, fonts). Both are opt-in and only apply when a call asks for them. 'use' with no names returns to the default mode. 'delete' removes stored data from disk.",
    inputSchema: {
      type: "object",
      properties: {
        action: {
          type: "string",
          enum: ["status", "list", "use", "delete"],
          description: "status (default) | list | use | delete",
        },
        profile: { type: "string", description: "Profile name (use/delete)" },
        identity: { type: "string", description: "Identity name (use/delete), created on first use" },
        identity_os: {
          type: "string",
          enum: ["windows", "macos", "linux"],
          description: "OS for a newly created identity; default lets fpgen draw one",
        },
        target: {
          type: "string",
          enum: ["profile", "identity"],
          description: "What delete removes (default profile)",
        },
      },
    },
  },
  {
    name: "browser_display",
    description:
      "Put the browser on Tessera's visible Linux display and open it in AVNC, the phone's VNC viewer. The screen is Xvfb + x11vnc on 127.0.0.1, loopback only; Tessera picks its display and VNC port. Use it when a human needs to watch, take over, or log in by hand. AVNC is com.gaurav.avnc; if it isn't installed, Tessera's display.viewer says so and display.install opens its store page. The display keeps running when AVNC closes; stop it with action=stop or browser_close. The browser continues headless with the same profile afterwards.",
    inputSchema: {
      type: "object",
      properties: {
        action: { type: "string", enum: ["start", "stop", "status"], description: "status (default) | start | stop" },
        url: { type: "string", description: "Page to open on start" },
        profile: { type: "string", description: "Profile to use (default: current session)" },
        identity: { type: "string", description: "Identity to use (default: current session)" },
        identity_os: {
          type: "string",
          enum: ["windows", "macos", "linux"],
          description: "OS for a newly created identity",
        },
      },
    },
  },
  {
    name: "browser_close",
    description: "Close the browser and free its memory. A named profile keeps its data on disk. If the visible desktop is up, it is stopped too.",
    inputSchema: { type: "object", properties: {} },
  },
];

async function callTool(name, args = {}) {
  if (name === "browser_close") {
    return (await closeAll()) ? "closed (display stopped)" : "closed";
  }
  if (name === "browser_session") return sessionTool(args);
  if (name === "browser_display") return displayTool(args);
  const p = await getPage();
  switch (name) {
    case "browser_open": {
      const wait = args.wait_until || "domcontentloaded";
      await p.goto(args.url, { waitUntil: wait, timeout: 60000 });
      return describe(p);
    }
    case "browser_snapshot":
      return describe(p, { includeText: args.include_text !== false });
    case "browser_click": {
      await p.locator(refSel(args.ref)).first().click({ timeout: 20000 });
      if (args.wait_ms) await p.waitForTimeout(args.wait_ms);
      else await p.waitForLoadState("domcontentloaded", { timeout: 5000 }).catch(() => {});
      return describe(p);
    }
    case "browser_type": {
      const loc = p.locator(refSel(args.ref)).first();
      if (args.clear !== false) await loc.fill("", { timeout: 20000 }).catch(() => {});
      await loc.fill(args.text, { timeout: 20000 });
      if (args.submit) {
        await loc.press("Enter");
        await p.waitForLoadState("domcontentloaded", { timeout: 10000 }).catch(() => {});
      }
      return describe(p, { includeText: !!args.submit });
    }
    case "browser_press": {
      await p.keyboard.press(args.key);
      await p.waitForTimeout(300);
      return describe(p);
    }
    case "browser_navigate": {
      if (args.action === "back") await p.goBack({ timeout: 30000 });
      else if (args.action === "forward") await p.goForward({ timeout: 30000 });
      else await p.reload({ timeout: 30000 });
      return describe(p);
    }
    case "browser_screenshot": {
      const out = args.path || `/tmp/camoufox-${Date.now()}.png`;
      if (args.ref) await p.locator(refSel(args.ref)).first().screenshot({ path: out });
      else await p.screenshot({ path: out, fullPage: !!args.full_page });
      return `saved: ${out}`;
    }
    case "browser_evaluate": {
      const expr = args.expression;
      // Accept a bare expression, or fall back to a statement block whose
      // completion value (like eval) is returned.
      let fn;
      try {
        fn = new Function(`return (async () => (${expr}))()`);
      } catch {
        fn = new Function(`return (async () => (eval(${JSON.stringify(expr)})))()`);
      }
      const result = await p.evaluate(`(${fn.toString()})()`);
      return typeof result === "string" ? result : JSON.stringify(result, null, 2);
    }
    default:
      throw new Error(`unknown tool: ${name}`);
  }
}

// ---------- JSON-RPC plumbing ----------

function send(msg) {
  process.stdout.write(JSON.stringify(msg) + "\n");
}

async function handle(msg) {
  const { id, method, params } = msg;
  if (method === "initialize") {
    return send({
      jsonrpc: "2.0", id,
      result: {
        protocolVersion: params?.protocolVersion || "2025-06-18",
        capabilities: { tools: { listChanged: false } },
        serverInfo: { name: "camoufox", version: "1.0.0" },
      },
    });
  }
  if (method === "notifications/initialized" || method === "initialized") return;
  if (method === "ping") return send({ jsonrpc: "2.0", id, result: {} });
  if (method === "tools/list") return send({ jsonrpc: "2.0", id, result: { tools: TOOLS } });
  if (method === "tools/call") {
    const { name, arguments: args } = params || {};
    try {
      const text = await callTool(name, args || {});
      return send({ jsonrpc: "2.0", id, result: { content: [{ type: "text", text: String(text) }] } });
    } catch (err) {
      log(`tool ${name} failed: ${err.message}`);
      return send({
        jsonrpc: "2.0", id,
        result: { content: [{ type: "text", text: `Error: ${err.message}` }], isError: true },
      });
    }
  }
  if (id !== undefined) {
    send({ jsonrpc: "2.0", id, error: { code: -32601, message: `Method not found: ${method}` } });
  }
}

let buf = "";
process.stdin.setEncoding("utf8");
process.stdin.on("data", (chunk) => {
  buf += chunk;
  let nl;
  while ((nl = buf.indexOf("\n")) >= 0) {
    const line = buf.slice(0, nl).trim();
    buf = buf.slice(nl + 1);
    if (!line) continue;
    let msg;
    try { msg = JSON.parse(line); } catch (e) { log("bad json"); continue; }
    handle(msg).catch((e) => log("handler error", e.message));
  }
});

async function shutdown() {
  if (browser) await browser.close().catch(() => {});
  process.exit(0);
}
process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);
process.stdin.on("end", shutdown);
