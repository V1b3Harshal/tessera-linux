#!/usr/bin/env node
/**
 * Tessera's optional guest browser helper.
 *
 * Owns one headless Chromium launched with --remote-debugging-pipe (fd 3 takes CDP commands,
 * fd 4 emits NUL-delimited CDP JSON) and exposes a loopback, token-authenticated JSON-line
 * control server to the app. The port is chosen by the kernel and the token is generated per
 * start; both are published in /run/tessera/browser.json (the app's private guest folder).
 *
 * Requests are serialized. Page snapshots are bounded, refs belong to the last snapshot and are
 * refused once gone, and page content is returned as data, never followed as instructions.
 */
import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";

const TESSERA_DIR = process.env.TESSERA_GUEST_DIR || "/run/tessera";
const REGISTRY = path.join(TESSERA_DIR, "browser.json");
const PROFILE = path.join(TESSERA_DIR, "browser-profile");
const MAX_REQUEST_BYTES = 1024 * 1024;
const MAX_CDP_BUFFER = 64 * 1024 * 1024;
const MAX_RESPONSE_BYTES = 24 * 1024 * 1024;
const MAX_TYPE_CHARS = 8000;
const MAX_SELECTOR_CHARS = 500;
const MAX_URL_CHARS = 8192;
const MAX_EVAL_CHARS = 20000;
const MAX_SNAPSHOT_TEXT = 50000;
const MAX_SNAPSHOT_ELEMENTS = 300;
const VIEWPORT = { width: 1280, height: 800 };
const IDLE_MS = 30 * 60 * 1000;
const CHROMIUM_CANDIDATES = [
  process.env.TESSERA_CHROMIUM,
  "/usr/lib/chromium/chromium",
  "/usr/bin/chromium",
  "/usr/bin/chromium-browser",
  "/usr/bin/google-chrome",
].filter(Boolean);
const KEY_DEFS = {
  enter: { key: "Enter", code: "Enter", vk: 13, text: "\r" },
  tab: { key: "Tab", code: "Tab", vk: 9 },
  escape: { key: "Escape", code: "Escape", vk: 27 },
  backspace: { key: "Backspace", code: "Backspace", vk: 8 },
  delete: { key: "Delete", code: "Delete", vk: 46 },
  arrowup: { key: "ArrowUp", code: "ArrowUp", vk: 38 },
  arrowdown: { key: "ArrowDown", code: "ArrowDown", vk: 40 },
  arrowleft: { key: "ArrowLeft", code: "ArrowLeft", vk: 37 },
  arrowright: { key: "ArrowRight", code: "ArrowRight", vk: 39 },
  home: { key: "Home", code: "Home", vk: 36 },
  end: { key: "End", code: "End", vk: 35 },
  pageup: { key: "PageUp", code: "PageUp", vk: 33 },
  pagedown: { key: "PageDown", code: "PageDown", vk: 34 },
  space: { key: " ", code: "Space", vk: 32, text: " " },
};

const TOKEN = crypto.randomBytes(24).toString("hex");
const startedAt = new Date().toISOString();
let serverPort = 0;
let shuttingDown = false;
let idleTimer = null;

const state = {
  cdp: null,
  child: null,
  targetId: null,
  sessionId: null,
  browserVersion: null,
  snapshotIssued: false,
};

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function clampInt(value, fallback, min, max, name) {
  if (value === undefined || value === null) return fallback;
  const n = Number(value);
  if (!Number.isInteger(n)) throw new Error(`${name} must be an integer`);
  if (n < min || n > max) throw new Error(`${name} must be ${min} to ${max}`);
  return n;
}

function normalizeKey(raw) {
  if (typeof raw !== "string" || !raw.trim()) throw new Error("key is required");
  const key = raw.trim().toLowerCase().replace(/[\s_-]+/g, "");
  if (!(key in KEY_DEFS)) throw new Error(`key must be one of ${Object.keys(KEY_DEFS).join(", ")}`);
  return key;
}

function checkUrl(raw) {
  if (typeof raw !== "string") throw new Error("url is required");
  const url = raw.trim();
  if (!url || url.length > MAX_URL_CHARS) throw new Error(`url must be 1 to ${MAX_URL_CHARS} characters`);
  if (/[\u0000-\u001f\u007f]/.test(url)) throw new Error("url cannot contain control characters");
  let parsed;
  try {
    parsed = new URL(url);
  } catch {
    throw new Error("url is not a valid URL");
  }
  if (!["http:", "https:", "file:", "about:", "data:"].includes(parsed.protocol)) {
    throw new Error("url scheme must be http, https, file, about or data");
  }
  return url;
}

function checkRefOrSelector(args) {
  const ref = typeof args.ref === "string" ? args.ref.trim() : "";
  const selector = typeof args.selector === "string" ? args.selector.trim() : "";
  if (ref && selector) throw new Error("pass either ref or selector, not both");
  if (!ref && !selector) throw new Error("ref or selector is required");
  if (ref && !/^e[1-9][0-9]{0,2}$/.test(ref)) throw new Error("ref must look like e1 (from browser.snapshot)");
  if (selector) {
    if (selector.length > MAX_SELECTOR_CHARS) throw new Error(`selector must be at most ${MAX_SELECTOR_CHARS} characters`);
    if (selector.includes("\u0000")) throw new Error("selector cannot contain NUL");
  }
  return ref ? { kind: "ref", value: ref } : { kind: "selector", value: selector };
}

class Cdp {
  constructor(child) {
    this.child = child;
    this.nextId = 1;
    this.pending = new Map();
    this.waiters = new Set();
    this.buf = Buffer.alloc(0);
    this.closed = false;
    this.stderr = "";
    this.closeReason = null;
    child.stderr.on("data", (chunk) => {
      this.stderr = (this.stderr + chunk.toString("utf8")).slice(-4000);
    });
    child.stdio[4].on("data", (chunk) => this.onData(chunk));
    child.stdio[4].on("error", () => {});
    child.stdio[3].on("error", () => {});
    child.on("error", (error) => this.fail(`Chromium failed to start: ${error.message}`));
    child.on("exit", (code, signal) => this.fail(`Chromium exited (${code ?? signal ?? "unknown"})`));
  }

  fail(reason) {
    if (this.closed) return;
    this.closed = true;
    this.closeReason = reason;
    for (const entry of this.pending.values()) {
      clearTimeout(entry.timer);
      entry.reject(new Error(reason));
    }
    this.pending.clear();
    for (const waiter of [...this.waiters]) waiter.settle(null);
  }

  onData(chunk) {
    this.buf = Buffer.concat([this.buf, chunk]);
    if (this.buf.length > MAX_CDP_BUFFER) {
      this.fail("CDP response exceeded the buffer cap");
      return;
    }
    let index;
    while ((index = this.buf.indexOf(0)) >= 0) {
      const raw = this.buf.subarray(0, index).toString("utf8");
      this.buf = this.buf.subarray(index + 1);
      if (!raw) continue;
      let message;
      try {
        message = JSON.parse(raw);
      } catch {
        continue;
      }
      if (message.id !== undefined && message.id !== null) {
        const entry = this.pending.get(message.id);
        if (!entry) continue;
        this.pending.delete(message.id);
        clearTimeout(entry.timer);
        if (message.error) {
          entry.reject(new Error(`${entry.method}: ${message.error.message || JSON.stringify(message.error)}`));
        } else {
          entry.resolve(message.result || {});
        }
      } else if (message.method) {
        for (const waiter of [...this.waiters]) {
          if (waiter.predicate(message)) waiter.settle(message);
        }
      }
    }
  }

  send(method, params = {}, sessionId, timeoutMs = 20000) {
    if (this.closed) return Promise.reject(new Error(this.closeReason || "CDP connection is closed"));
    const id = this.nextId++;
    const message = { id, method, params };
    if (sessionId) message.sessionId = sessionId;
    const payload = Buffer.from(JSON.stringify(message) + "\0", "utf8");
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.pending.delete(id)) reject(new Error(`${method} timed out after ${timeoutMs} ms`));
      }, Math.max(100, timeoutMs));
      this.pending.set(id, { resolve, reject, timer, method });
      try {
        this.child.stdio[3].write(payload);
      } catch (error) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(error);
      }
    });
  }

  expectEvent(predicate, timeoutMs) {
    let waiter;
    let timer;
    const promise = new Promise((resolve) => {
      waiter = {
        predicate,
        settle: (message) => {
          if (!this.waiters.delete(waiter)) return;
          clearTimeout(timer);
          resolve(message || null);
        },
      };
      this.waiters.add(waiter);
      timer = setTimeout(() => waiter.settle(null), Math.max(100, timeoutMs));
    });
    promise.cancel = () => waiter.settle(null);
    return promise;
  }
}

function findChromium() {
  for (const candidate of CHROMIUM_CANDIDATES) {
    try {
      fs.accessSync(candidate, fs.constants.X_OK);
      return candidate;
    } catch {
      // try the next candidate
    }
  }
  return null;
}

function writeRegistry() {
  if (!serverPort || shuttingDown) return;
  const registry = {
    version: 1,
    pid: process.pid,
    port: serverPort,
    token: TOKEN,
    startedAt,
    chromePid: state.child && state.child.exitCode === null ? state.child.pid : null,
    browserVersion: state.browserVersion,
  };
  const tmp = `${REGISTRY}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(registry) + "\n", { mode: 0o644 });
  fs.chmodSync(tmp, 0o644);
  fs.renameSync(tmp, REGISTRY);
}

async function waitExit(child, timeoutMs) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return true;
  return new Promise((resolve) => {
    let done = false;
    const finish = (value) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      resolve(value);
    };
    const timer = setTimeout(() => finish(false), timeoutMs);
    child.once("exit", () => finish(true));
  });
}

function cleanProfileSingletons() {
  for (const name of ["SingletonLock", "SingletonSocket", "SingletonCookie"]) {
    try {
      fs.unlinkSync(path.join(PROFILE, name));
    } catch {
      // not present
    }
  }
}

async function teardownBrowser() {
  const cdp = state.cdp;
  const child = state.child;
  state.cdp = null;
  state.child = null;
  state.targetId = null;
  state.sessionId = null;
  state.snapshotIssued = false;
  if (cdp && !cdp.closed) {
    try {
      await cdp.send("Browser.close", {}, undefined, 1200);
    } catch {
      // the pipe can close before the reply arrives
    }
  }
  if (child && child.exitCode === null && child.signalCode === null) {
    try {
      child.kill("SIGTERM");
    } catch {
      // already gone
    }
    if (!(await waitExit(child, 1500))) {
      try {
        child.kill("SIGKILL");
      } catch {
        // already gone
      }
      await waitExit(child, 500);
    }
  }
  // Chromium normally removes its profile locks on exit; a killed instance leaves symlinks
  // pointing at a dead pid/socket, so clear them once the process is gone.
  cleanProfileSingletons();
  writeRegistry();
}

async function launchBrowser() {
  const executable = findChromium();
  if (!executable) throw new Error("Chromium is not installed in the Linux guest; call browser.install");
  fs.mkdirSync(PROFILE, { recursive: true, mode: 0o700 });
  const args = [
    "--headless=new",
    "--remote-debugging-pipe",
    "--no-sandbox",
    "--disable-setuid-sandbox",
    "--disable-gpu",
    "--disable-dev-shm-usage",
    "--no-first-run",
    "--no-default-browser-check",
    "--disable-background-networking",
    "--disable-component-update",
    "--disable-sync",
    "--disable-default-apps",
    "--disable-background-timer-throttling",
    "--disable-backgrounding-occluded-windows",
    "--disable-renderer-backgrounding",
    "--password-store=basic",
    "--use-mock-keychain",
    "--mute-audio",
    "--hide-scrollbars",
    "--force-device-scale-factor=1",
    `--window-size=${VIEWPORT.width},${VIEWPORT.height}`,
    `--user-data-dir=${PROFILE}`,
    "--disable-features=Translate,MediaRouter,OptimizationHints",
    "about:blank",
  ];
  const child = spawn(executable, args, {
    stdio: ["ignore", "ignore", "pipe", "pipe", "pipe"],
    env: { ...process.env, HOME: TESSERA_DIR, XDG_CONFIG_HOME: path.join(TESSERA_DIR, "browser-config") },
  });
  const cdp = new Cdp(child);
  state.child = child;
  state.cdp = cdp;
  state.browserVersion = null;
  try {
    const version = await cdp.send("Browser.getVersion", {}, undefined, 10000);
    state.browserVersion = version.product || "Chromium";
    const target = await cdp.send("Target.createTarget", { url: "about:blank" }, undefined, 10000);
    state.targetId = target.targetId;
    const attached = await cdp.send(
      "Target.attachToTarget",
      { targetId: state.targetId, flatten: true },
      undefined,
      10000,
    );
    state.sessionId = attached.sessionId;
    await cdp.send("Page.enable", {}, state.sessionId, 5000);
    await cdp
      .send(
        "Emulation.setDeviceMetricsOverride",
        {
          width: VIEWPORT.width,
          height: VIEWPORT.height,
          deviceScaleFactor: 1,
          mobile: false,
        },
        state.sessionId,
        5000,
      )
      .catch(() => {});
    state.snapshotIssued = false;
    writeRegistry();
    return cdp;
  } catch (error) {
    const tail = cdp.stderr
      .trim()
      .split("\n")
      .filter(Boolean)
      .slice(-3)
      .join(" | ");
    await teardownBrowser();
    throw new Error(`Could not start Chromium: ${error.message}${tail ? ` (${tail})` : ""}`);
  }
}

async function ensurePage() {
  if (state.cdp && state.sessionId) {
    try {
      const probe = await state.cdp.send(
        "Runtime.evaluate",
        { expression: "1", returnByValue: true },
        state.sessionId,
        3000,
      );
      if (!probe.exceptionDetails) return state.cdp;
    } catch {
      // page or pipe died; relaunch below
    }
    await teardownBrowser();
  }
  return launchBrowser();
}

function exceptionText(details) {
  if (!details) return "page script threw";
  const raw =
    (details.exception && (details.exception.description || details.exception.value)) ||
    details.text ||
    "page script threw";
  return String(raw).split("\n").slice(0, 4).join(" | ").slice(0, 600);
}

async function evaluateRaw(expression, timeoutMs = 10000) {
  const cdp = state.cdp;
  if (!cdp || !state.sessionId || cdp.closed) throw new Error("Browser is not running; call browser.start");
  let result;
  try {
    result = await cdp.send(
      "Runtime.evaluate",
      { expression, returnByValue: true, awaitPromise: true, userGesture: true },
      state.sessionId,
      timeoutMs,
    );
  } catch (error) {
    if (/timed out/i.test(error.message)) {
      state.cdp
        ?.send("Runtime.terminateExecution", {}, state.sessionId, 1000)
        .catch(() => {});
    }
    throw error;
  }
  if (result.exceptionDetails) throw new Error(exceptionText(result.exceptionDetails));
  return result.result || {};
}

async function evalValue(expression, timeoutMs = 10000) {
  const remote = await evaluateRaw(expression, timeoutMs);
  return Object.prototype.hasOwnProperty.call(remote, "value")
    ? remote.value
    : (remote.description ?? null);
}

async function statusResult() {
  let page = null;
  if (state.cdp && state.sessionId && state.child && state.child.exitCode === null) {
    try {
      page = await evalValue("({url: location.href, title: document.title})", 2500);
    } catch {
      page = null;
    }
  }
  return {
    running: true,
    helperPid: process.pid,
    browserRunning: !!(state.cdp && state.child && state.child.exitCode === null),
    browserVersion: state.browserVersion,
    url: page && page.url ? page.url : null,
    title: page && page.title ? page.title : null,
    viewport: VIEWPORT,
    startedAt,
    idleTimeoutSec: Math.round(IDLE_MS / 1000),
  };
}

// ---- page-side functions (serialized into the page by Function.prototype.toString) ----

function snapshotInPage(maxText, maxElements) {
  var root = document.body || document.documentElement;
  var raw = root ? root.innerText || root.textContent || "" : "";
  var text = raw.replace(/\r\n/g, "\n").replace(/\n{3,}/g, "\n\n").trim();
  var textTruncated = text.length > maxText;
  var outText = text.slice(0, maxText);
  var selector =
    'a[href],button,input,select,textarea,[role="button"],[role="link"],[role="checkbox"],' +
    '[role="tab"],[role="menuitem"],[contenteditable="true"],[onclick],[tabindex]:not([tabindex="-1"])';
  var nodes = document.querySelectorAll(selector);
  var refs = [];
  var items = [];
  var scanned = 0;
  var truncated = false;
  for (var i = 0; i < nodes.length; i++) {
    if (++scanned > 4000) {
      truncated = true;
      break;
    }
    var el = nodes[i];
    var rect = el.getBoundingClientRect();
    var style = window.getComputedStyle(el);
    if (
      rect.width < 2 ||
      rect.height < 2 ||
      style.display === "none" ||
      style.visibility === "hidden" ||
      style.visibility === "collapse" ||
      Number(style.opacity) === 0
    ) {
      continue;
    }
    if (refs.length >= maxElements) {
      truncated = true;
      continue;
    }
    var tag = el.tagName.toLowerCase();
    var name = String(
      el.getAttribute("aria-label") ||
        el.innerText ||
        el.textContent ||
        el.value ||
        el.getAttribute("placeholder") ||
        el.getAttribute("alt") ||
        el.getAttribute("title") ||
        el.getAttribute("name") ||
        "",
    )
      .replace(/\s+/g, " ")
      .trim()
      .slice(0, 120);
    var item = { ref: "e" + (refs.length + 1), tag: tag };
    var role = el.getAttribute("role");
    if (role) item.role = role;
    if (tag === "a") item.href = String(el.href || "").slice(0, 300);
    if (tag === "input" || tag === "textarea" || tag === "select") {
      item.type = el.type || tag;
      var placeholder = el.getAttribute("placeholder");
      if (placeholder) item.placeholder = placeholder.slice(0, 120);
      if (tag === "input" && (el.type === "checkbox" || el.type === "radio")) item.checked = !!el.checked;
      if (tag === "select" && el.selectedOptions && el.selectedOptions[0]) {
        item.value = String(el.selectedOptions[0].textContent || "").trim().slice(0, 120);
      } else if (el.type !== "password" && typeof el.value === "string" && el.value) {
        item.value = el.value.slice(0, 120);
      }
    }
    if (el.disabled || el.getAttribute("aria-disabled") === "true") item.disabled = true;
    if (name) item.name = name;
    refs.push(el);
    items.push(item);
  }
  window.__tesseraRefs = refs;
  return {
    url: location.href,
    title: document.title,
    text: outText,
    textTruncated: textTruncated,
    textLength: text.length,
    elements: items,
    elementsTruncated: truncated,
    refs: items.length,
    viewport: { width: window.innerWidth, height: window.innerHeight },
    scroll: { x: Math.round(window.scrollX), y: Math.round(window.scrollY) },
  };
}

function clickInPage(kind, value) {
  var el = null;
  if (kind === "ref") {
    if (!Array.isArray(window.__tesseraRefs)) return { error: "no-snapshot" };
    var n = Number(String(value).slice(1));
    if (!(n >= 1) || n > window.__tesseraRefs.length) return { error: "unknown-ref" };
    el = window.__tesseraRefs[n - 1];
    if (!el || !el.isConnected) return { error: "stale" };
  } else {
    try {
      el = document.querySelector(value);
    } catch (e) {
      return { error: "bad-selector", message: String((e && e.message) || e).slice(0, 200) };
    }
    if (!el) return { error: "not-found" };
  }
  try {
    el.scrollIntoView({ block: "center", inline: "center", behavior: "instant" });
  } catch (e) {
    try {
      el.scrollIntoView();
    } catch (_) {}
  }
  var rect = el.getBoundingClientRect();
  var style = window.getComputedStyle(el);
  if (rect.width < 1 || rect.height < 1 || style.display === "none" || style.visibility === "hidden") {
    return { error: "not-visible" };
  }
  var x = rect.left + rect.width / 2;
  var y = rect.top + rect.height / 2;
  var top = document.elementFromPoint(x, y);
  if (!top) return { error: "not-visible" };
  if (top !== el && !el.contains(top)) {
    return {
      error: "covered",
      by: top.tagName.toLowerCase(),
      byName: String(top.innerText || top.getAttribute("aria-label") || "")
        .replace(/\s+/g, " ")
        .trim()
        .slice(0, 80),
    };
  }
  return { x: x, y: y, tag: el.tagName.toLowerCase(), width: rect.width, height: rect.height };
}

function focusInPage(kind, value) {
  var el = null;
  if (kind === "ref") {
    if (!Array.isArray(window.__tesseraRefs)) return { error: "no-snapshot" };
    var n = Number(String(value).slice(1));
    if (!(n >= 1) || n > window.__tesseraRefs.length) return { error: "unknown-ref" };
    el = window.__tesseraRefs[n - 1];
    if (!el || !el.isConnected) return { error: "stale" };
  } else {
    try {
      el = document.querySelector(value);
    } catch (e) {
      return { error: "bad-selector", message: String((e && e.message) || e).slice(0, 200) };
    }
    if (!el) return { error: "not-found" };
  }
  try {
    el.scrollIntoView({ block: "center", inline: "center", behavior: "instant" });
  } catch (e) {
    try {
      el.scrollIntoView();
    } catch (_) {}
  }
  try {
    el.focus();
  } catch (e) {}
  var active = document.activeElement;
  var focused = active === el || (active && el.contains && el.contains(active));
  return { tag: el.tagName.toLowerCase(), focused: !!focused };
}

function waitForInPage(kind, value, gone, caseSensitive) {
  var present = false;
  if (kind === "text") {
    var hay = (document.body && document.body.innerText) || "";
    if (!hay && document.documentElement) hay = document.documentElement.innerText || "";
    if (!caseSensitive) {
      hay = hay.toLowerCase();
      value = String(value).toLowerCase();
    }
    present = hay.indexOf(value) !== -1;
  } else if (kind === "selector") {
    var el = null;
    try {
      el = document.querySelector(value);
    } catch (e) {
      return false;
    }
    if (el) {
      var rect = el.getBoundingClientRect();
      var style = window.getComputedStyle(el);
      present =
        rect.width >= 1 && rect.height >= 1 && style.display !== "none" && style.visibility !== "hidden";
    }
  } else if (kind === "ref") {
    var refs = window.__tesseraRefs;
    var n = Number(String(value).slice(1));
    var target = Array.isArray(refs) && n >= 1 && n <= refs.length ? refs[n - 1] : null;
    if (target && target.isConnected) {
      var box = target.getBoundingClientRect();
      present = box.width >= 1 && box.height >= 1;
    }
  }
  return gone ? !present : present;
}

// ---- commands ----

async function commandGoto(args) {
  const url = checkUrl(args.url);
  const timeoutMs = clampInt(args.timeoutMs, 20000, 1000, 60000, "timeoutMs");
  const cdp = await ensurePage();
  state.snapshotIssued = false;
  const load = cdp.expectEvent(
    (message) => message.sessionId === state.sessionId && message.method === "Page.loadEventFired",
    timeoutMs,
  );
  let navigation;
  try {
    navigation = await cdp.send("Page.navigate", { url }, state.sessionId, Math.min(timeoutMs, 15000));
  } catch (error) {
    load.cancel();
    throw error;
  }
  if (navigation.errorText) {
    load.cancel();
    throw new Error(`Navigation failed: ${navigation.errorText}`);
  }
  let loaded = true;
  if (navigation.loaderId) {
    const event = await load;
    loaded = event !== null;
  } else {
    load.cancel();
    await delay(120);
  }
  await delay(60);
  let info = { url, title: "" };
  try {
    const value = await evalValue("({url: location.href, title: document.title})", 2000);
    if (value && typeof value === "object") info = value;
  } catch {
    // the page may be mid-navigation; report the requested URL
  }
  return {
    navigated: true,
    loaded: loaded,
    timedOut: !loaded,
    url: info.url || url,
    title: info.title || "",
  };
}

async function commandSnapshot(args) {
  const maxText = clampInt(args.maxText, 12000, 500, MAX_SNAPSHOT_TEXT, "maxText");
  const maxElements = clampInt(args.maxElements, 100, 1, MAX_SNAPSHOT_ELEMENTS, "maxElements");
  await ensurePage();
  const expression = `(${snapshotInPage.toString()})(${maxText}, ${maxElements})`;
  const result = await evalValue(expression, 10000);
  state.snapshotIssued = true;
  return result;
}

function resolveError(error) {
  if (error.error === "no-snapshot") return new Error("No snapshot refs yet; call browser.snapshot first");
  if (error.error === "unknown-ref") return new Error("Unknown ref; call browser.snapshot again for fresh refs");
  if (error.error === "stale") return new Error("This ref is stale (its element is gone); call browser.snapshot again");
  if (error.error === "bad-selector") return new Error(`Invalid selector: ${error.message || "syntax error"}`);
  if (error.error === "not-found") return new Error("No element matches that selector");
  if (error.error === "not-visible") return new Error("The element is not visible");
  if (error.error === "covered") {
    const byName = error.byName ? ` "${error.byName}"` : "";
    return new Error(`The element is covered by <${error.by}>${byName}; refusing to click through`);
  }
  return new Error(`Could not resolve the element: ${JSON.stringify(error)}`);
}

async function commandClick(args) {
  const target = checkRefOrSelector(args);
  const cdp = await ensurePage();
  const expression = `(${clickInPage.toString()})(${JSON.stringify(target.kind)}, ${JSON.stringify(target.value)})`;
  const point = await evalValue(expression, 5000);
  if (!point || point.error) throw resolveError(point || { error: "not-visible" });
  const x = point.x;
  const y = point.y;
  await cdp.send(
    "Input.dispatchMouseEvent",
    { type: "mouseMoved", x: x, y: y, button: "none", buttons: 0 },
    state.sessionId,
    5000,
  );
  await cdp.send(
    "Input.dispatchMouseEvent",
    { type: "mousePressed", x: x, y: y, button: "left", buttons: 1, clickCount: 1 },
    state.sessionId,
    5000,
  );
  await cdp.send(
    "Input.dispatchMouseEvent",
    { type: "mouseReleased", x: x, y: y, button: "left", buttons: 0, clickCount: 1 },
    state.sessionId,
    5000,
  );
  return {
    clicked: true,
    target: target,
    tag: point.tag,
    x: Math.round(x),
    y: Math.round(y),
  };
}

async function commandType(args) {
  if (typeof args.text !== "string" || !args.text.length) throw new Error("text is required");
  if (args.text.length > MAX_TYPE_CHARS) throw new Error(`text must be at most ${MAX_TYPE_CHARS} characters`);
  if (args.text.includes("\u0000")) throw new Error("text cannot contain NUL");
  const hasTarget = args.ref !== undefined || args.selector !== undefined;
  const target = hasTarget ? checkRefOrSelector(args) : null;
  const cdp = await ensurePage();
  let focused = null;
  if (target) {
    const expression = `(${focusInPage.toString()})(${JSON.stringify(target.kind)}, ${JSON.stringify(target.value)})`;
    const result = await evalValue(expression, 5000);
    if (!result || result.error) throw resolveError(result || { error: "not-visible" });
    if (!result.focused) throw new Error(`The <${result.tag}> element could not be focused for typing`);
    focused = result.tag;
  }
  await cdp.send("Input.insertText", { text: args.text }, state.sessionId, 10000);
  const active = await evalValue(
    "document.activeElement ? document.activeElement.tagName.toLowerCase() : null",
    3000,
  ).catch(() => null);
  return { typed: args.text.length, target: target, focusedTag: focused || active || null };
}

async function commandPress(args) {
  const keyName = normalizeKey(args.key);
  const def = KEY_DEFS[keyName];
  const cdp = await ensurePage();
  const base = {
    key: def.key,
    code: def.code,
    windowsVirtualKeyCode: def.vk,
    nativeVirtualKeyCode: def.vk,
  };
  const down = { type: "keyDown", ...base };
  if (def.text !== undefined) down.text = def.text;
  await cdp.send("Input.dispatchKeyEvent", down, state.sessionId, 5000);
  await cdp.send("Input.dispatchKeyEvent", { type: "keyUp", ...base }, state.sessionId, 5000);
  return { pressed: keyName, key: def.key };
}

async function commandWaitFor(args) {
  const fields = ["text", "selector", "ref"].filter((key) => args[key] !== undefined && args[key] !== null);
  if (fields.length !== 1) throw new Error("pass exactly one of text, selector or ref");
  const kind = fields[0];
  let value = args[kind];
  if (typeof value !== "string") throw new Error(`${kind} must be a string`);
  value = value.trim();
  if (!value) throw new Error(`${kind} cannot be empty`);
  if (kind === "text" && value.length > 2000) throw new Error("text must be at most 2000 characters");
  if (kind === "selector" && value.length > MAX_SELECTOR_CHARS) {
    throw new Error(`selector must be at most ${MAX_SELECTOR_CHARS} characters`);
  }
  if (kind === "ref" && !/^e[1-9][0-9]{0,2}$/.test(value)) {
    throw new Error("ref must look like e1 (from browser.snapshot)");
  }
  const gone = args.gone === true;
  const caseSensitive = args.caseSensitive === true;
  const timeoutMs = clampInt(args.timeoutMs, 10000, 100, 60000, "timeoutMs");
  await ensurePage();
  if (kind === "ref") {
    const refCheck = await evalValue(
      `(function (ref) {
        if (!Array.isArray(window.__tesseraRefs)) return "no-snapshot";
        var n = Number(String(ref).slice(1));
        if (!(n >= 1) || n > window.__tesseraRefs.length) return "unknown-ref";
        var el = window.__tesseraRefs[n - 1];
        if (!el || !el.isConnected) return "stale";
        return "ok";
      })(${JSON.stringify(value)})`,
      3000,
    );
    if (refCheck === "no-snapshot") throw new Error("No snapshot refs yet; call browser.snapshot first");
    if (refCheck === "unknown-ref") throw new Error("Unknown ref; call browser.snapshot again for fresh refs");
    if (refCheck === "stale") throw new Error("This ref is stale (its element is gone); call browser.snapshot again");
  }
  const started = Date.now();
  const expression = `(${waitForInPage.toString()})(${JSON.stringify(kind)}, ${JSON.stringify(value)}, ${gone}, ${caseSensitive})`;
  let matched = false;
  while (true) {
    try {
      matched = (await evalValue(expression, 3000)) === true;
    } catch {
      matched = false;
    }
    const elapsed = Date.now() - started;
    if (matched) return { matched: true, condition: kind, value: value, gone: gone, waitedMs: elapsed, timedOut: false };
    if (elapsed >= timeoutMs) {
      return { matched: false, condition: kind, value: value, gone: gone, waitedMs: elapsed, timedOut: true };
    }
    await delay(Math.min(200, Math.max(20, timeoutMs - elapsed)));
  }
}

async function commandEval(args) {
  if (typeof args.expression !== "string" || !args.expression.trim()) throw new Error("expression is required");
  if (args.expression.length > MAX_EVAL_CHARS) {
    throw new Error(`expression must be at most ${MAX_EVAL_CHARS} characters`);
  }
  const timeoutMs = clampInt(args.timeoutMs, 10000, 500, 60000, "timeoutMs");
  await ensurePage();
  const remote = await evaluateRaw(args.expression, timeoutMs);
  let value = Object.prototype.hasOwnProperty.call(remote, "value") ? remote.value : null;
  let size = 0;
  try {
    size = JSON.stringify(value === undefined ? null : value).length;
  } catch {
    value = remote.description ?? String(value);
    size = String(value).length;
  }
  if (size > 1000000) throw new Error(`eval result is too large (${size} chars); return a smaller value`);
  return {
    type: remote.type || "undefined",
    value: value === undefined ? null : value,
    ...(remote.description && !Object.prototype.hasOwnProperty.call(remote, "value")
      ? { description: String(remote.description).slice(0, 1000) }
      : {}),
  };
}

async function commandScreenshot(args) {
  const cdp = await ensurePage();
  const shot = await cdp.send(
    "Page.captureScreenshot",
    { format: "png", fromSurface: true, captureBeyondViewport: false },
    state.sessionId,
    25000,
  );
  if (!shot || typeof shot.data !== "string" || !shot.data) throw new Error("Chromium returned no screenshot data");
  if (shot.data.length > 16 * 1024 * 1024) throw new Error("Screenshot is too large to return");
  let info = { url: null, title: null };
  try {
    const value = await evalValue("({url: location.href, title: document.title})", 2000);
    if (value && typeof value === "object") info = value;
  } catch {
    // frame may be navigating; the screenshot is still valid
  }
  return { data: shot.data, mimeType: "image/png", url: info.url, title: info.title };
}

async function commandClose() {
  await teardownBrowser();
  setTimeout(() => shutdown(0), 50);
  return { closed: true };
}

async function handleRequest(request) {
  if (!request || typeof request !== "object") return { ok: false, error: "invalid request" };
  const given = typeof request.token === "string" ? Buffer.from(request.token, "utf8") : null;
  const expected = Buffer.from(TOKEN, "utf8");
  if (!given || given.length !== expected.length || !crypto.timingSafeEqual(given, expected)) {
    return { ok: false, error: "unauthorized" };
  }
  const command = typeof request.cmd === "string" ? request.cmd : "";
  const args = request.args && typeof request.args === "object" ? request.args : {};
  try {
    let result;
    switch (command) {
      case "status":
        result = await statusResult();
        break;
      case "start":
        await ensurePage();
        result = await statusResult();
        break;
      case "goto":
        result = await commandGoto(args);
        break;
      case "snapshot":
        result = await commandSnapshot(args);
        break;
      case "click":
        result = await commandClick(args);
        break;
      case "type":
        result = await commandType(args);
        break;
      case "press":
        result = await commandPress(args);
        break;
      case "wait_for":
        result = await commandWaitFor(args);
        break;
      case "eval":
        result = await commandEval(args);
        break;
      case "screenshot":
        result = await commandScreenshot(args);
        break;
      case "close":
        result = await commandClose();
        break;
      default:
        return { ok: false, error: `unknown command: ${command || "(none)"}` };
    }
    return { ok: true, result: result };
  } catch (error) {
    return { ok: false, error: String((error && error.message) || error).slice(0, 1000) };
  }
}

// ---- control server ----

function touchIdle() {
  if (idleTimer) clearTimeout(idleTimer);
  idleTimer = setTimeout(() => {
    shutdown(0);
  }, IDLE_MS);
}

let chain = Promise.resolve();

function queueRequest(socket, line) {
  chain = chain
    .then(async () => {
      let reply;
      try {
        const parsed = JSON.parse(line);
        reply = await handleRequest(parsed);
      } catch (error) {
        reply = { ok: false, error: String((error && error.message) || error).slice(0, 300) };
      }
      touchIdle();
      if (!socket.destroyed) {
        const payload = JSON.stringify(reply) + "\n";
        if (Buffer.byteLength(payload, "utf8") > MAX_RESPONSE_BYTES) {
          socket.write(JSON.stringify({ ok: false, error: "response too large" }) + "\n");
        } else {
          socket.write(payload);
        }
      }
    })
    .catch(() => {});
}

const server = net.createServer((socket) => {
  socket.setNoDelay(true);
  // A request that never finishes its line should not hold a connection forever; the
  // longest legitimate command waits under a minute, so two minutes idle is generous.
  socket.setTimeout(120000, () => socket.destroy());
  let buffer = Buffer.alloc(0);
  socket.on("error", () => {});
  socket.on("data", (chunk) => {
    buffer = Buffer.concat([buffer, chunk]);
    if (buffer.length > MAX_REQUEST_BYTES) {
      socket.end(JSON.stringify({ ok: false, error: "request too large" }) + "\n");
      return;
    }
    let index;
    while ((index = buffer.indexOf(10)) >= 0) {
      const line = buffer.subarray(0, index).toString("utf8").trim();
      buffer = buffer.subarray(index + 1);
      if (line) queueRequest(socket, line);
    }
  });
});

async function shutdown(code) {
  if (shuttingDown) return;
  shuttingDown = true;
  if (idleTimer) clearTimeout(idleTimer);
  try {
    server.close();
  } catch {
    // already closed
  }
  try {
    await teardownBrowser();
  } catch {
    // best effort
  }
  try {
    fs.unlinkSync(REGISTRY);
  } catch {
    // already gone
  }
  process.exit(code);
}

process.on("SIGTERM", () => shutdown(0));
process.on("SIGINT", () => shutdown(0));
process.on("uncaughtException", (error) => {
  try {
    fs.appendFileSync("/tmp/tessera-browser.log", `uncaught: ${error && error.stack ? error.stack : error}\n`);
  } catch {
    // no log file
  }
  shutdown(1);
});
process.on("unhandledRejection", (error) => {
  try {
    fs.appendFileSync("/tmp/tessera-browser.log", `rejection: ${error && error.stack ? error.stack : error}\n`);
  } catch {
    // no log file
  }
});

server.maxConnections = 16;
server.on("error", (error) => {
  try {
    fs.writeFileSync("/tmp/tessera-browser.log", `server error: ${error.message}\n`);
  } catch {
    // no log file
  }
  process.exit(1);
});

fs.mkdirSync(TESSERA_DIR, { recursive: true });
server.listen(0, "127.0.0.1", () => {
  serverPort = server.address().port;
  try {
    fs.chmodSync(REGISTRY, 0o644);
  } catch {
    // registry does not exist yet
  }
  writeRegistry();
  touchIdle();
  console.log(`tessera browser helper listening on 127.0.0.1:${serverPort} pid ${process.pid}`);
});
