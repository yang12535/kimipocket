#!/usr/bin/env node
/*
 * Issue #36.3 verification for the full-settings bridge against a real, isolated
 * KCC server (mobile UA / Android WebView UA) using playwright-core + Chrome.
 *
 * Safety:
 *   - Starts its own `kimi server` on an unused loopback port with a fresh
 *     mkdtemp HOME outside kimipocket repo (SETTINGS_VERIFY_DIR is only a parent dir).
 *   - Never touches port 17234 or the user's desktop / production account.
 *   - Browser routes only allow the local engine origin; external requests abort.
 *   - Unsaved AGENTS.md edits are discarded via official confirm, never saved.
 *   - Engine stdout/stderr are discarded (never written to logs); token values and
 *     URL fragments are redacted from all reported details.
 *   - `finally` shuts down only its own spawned engine process group and browser,
 *     removes the ephemeral server.token file, and verifies the port is closed.
 *
 * Usage:
 *   node work/kimipocket/upstream-compat/tests/desktop_settings_verify.cjs
 *
 * Optional env:
 *   SETTINGS_VERIFY_DIR  (default os.tmpdir()/kimipocket-settings-verify)
 *   PLAYWRIGHT_CORE      (path to playwright-core entry/dir, or module name; default 'playwright-core')
 *   KIMI_BIN             (path to kimi CLI entry mjs or binary on PATH; default 'kimi' from PATH)
 *   CHROME_BIN           (default /usr/bin/google-chrome)
 */
'use strict';

const fs = require('fs');
const http = require('http');
const net = require('net');
const os = require('os');
const path = require('path');
const assert = require('assert');
const { spawn } = require('child_process');

const HERE = __dirname;
const KIMIPOCKet_DIR = path.resolve(HERE, '../..');
const WORK_DIR = path.resolve(HERE, '../../..');

const PLAYWRIGHT_CORE = process.env.PLAYWRIGHT_CORE || 'playwright-core';
const KIMI_BIN = process.env.KIMI_BIN || 'kimi';
const CHROME_BIN = process.env.CHROME_BIN || '/usr/bin/google-chrome';
const TMP_PARENT = path.resolve(process.env.SETTINGS_VERIFY_DIR || path.join(os.tmpdir(), 'kimipocket-settings-verify'));

if (TMP_PARENT === KIMIPOCKet_DIR || TMP_PARENT.startsWith(KIMIPOCKet_DIR + path.sep)) {
  throw new Error(`Refusing to use temp dir inside kimipocket repo: ${TMP_PARENT}`);
}
if (TMP_PARENT === path.resolve(WORK_DIR) || TMP_PARENT === path.parse(TMP_PARENT).root) {
  throw new Error(`Refusing unsafe temp dir: ${TMP_PARENT}`);
}

// Per-run unique directory: never pre-delete a caller-provided existing home/ or shots/.
fs.mkdirSync(TMP_PARENT, { recursive: true });
const TMP_ROOT = fs.mkdtempSync(path.join(TMP_PARENT, 'run-'));
const HOME_DIR = path.join(TMP_ROOT, 'home');
const SHOTS_DIR = path.join(TMP_ROOT, 'shots');
const ASSETS_DIR = path.resolve(HERE, '../assets/upstream-compat');

const openJsSource = fs.readFileSync(path.join(ASSETS_DIR, 'desktop-settings-open.js'), 'utf8');
const guardJsSource = fs.readFileSync(path.join(ASSETS_DIR, 'desktop-settings-guard.js'), 'utf8');
const backJsSource = fs.readFileSync(path.join(ASSETS_DIR, 'desktop-settings-back.js'), 'utf8');

const { chromium } = require(PLAYWRIGHT_CORE);

const MOBILE_UA = 'Mozilla/5.0 (Linux; Android 15; RMX3700; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/142.0.0.0 Mobile Safari/537.36';

const secrets = new Set();

function redact(value) {
  let out = value === undefined || value === null ? '' : String(value);
  out = out
    .replace(/#token=[^\s"'&)]+/gi, '#token=<redacted>')
    .replace(/([?&](?:token|access_token|auth|api_key)=)[^\s"'&)]+/gi, '$1<redacted>')
    .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]+/gi, '$1<redacted>');
  for (const sec of secrets) {
    if (sec && sec.length >= 6) out = out.split(sec).join('<redacted>');
  }
  return out;
}

function redactDetail(detail) {
  if (detail === undefined || detail === null) return null;
  try {
    return JSON.parse(redact(JSON.stringify(detail)));
  } catch (_) {
    return redact(String(detail)).slice(0, 600);
  }
}

const results = {
  pass: false,
  startedAt: new Date().toISOString(),
  tmpRoot: TMP_ROOT,
  port: null,
  checks: [],
  tabs: [],
  screenshots: [],
  apiWrites: [],
  blockedExternal: [],
  cleanup: {},
};

function record(name, ok, detail) {
  const safeName = redact(name);
  const safeDetail = detail === undefined ? null : redactDetail(detail);
  results.checks.push({ name: safeName, pass: Boolean(ok), detail: safeDetail });
  const tag = ok ? 'PASS' : 'FAIL';
  const brief = detail === undefined ? '' : ' ' + JSON.stringify(safeDetail).slice(0, 600);
  console.log(`[${tag}] ${safeName}${brief}`);
}

async function runCheck(name, fn) {
  try {
    const detail = await fn();
    record(name, true, detail);
    return detail;
  } catch (err) {
    record(name, false, { error: redact(String((err && err.stack) || err)).slice(0, 1200) });
    return null;
  }
}

// Mirrors DesktopSettingsCompat.parseToken + non-empty token -> Boolean.
function androidParseToken(raw) {
  if (raw === null || raw === undefined) return '';
  return String(raw).trim().replace(/^"|"$/g, '').trim();
}

// Mirrors WebView.evaluateJavascript JSON-string encoding for a JS string result.
function asEvaluateJavascriptResult(jsValue) {
  return jsValue === undefined ? 'null' : JSON.stringify(jsValue);
}

function isConsumed(rawEvaluateResult) {
  const token = androidParseToken(rawEvaluateResult);
  return token !== '' && token !== 'null';
}

// Execute JS in page global scope exactly like WebView.evaluateJavascript,
// returning the unwrapped JS value to assertions.
function evalBridge(page, source) {
  return page.evaluate((src) => (0, eval)(src), source);
}

function collectLayoutMetrics() {
  const visible = (el) => {
    if (!el) return false;
    const st = getComputedStyle(el);
    if (st.display === 'none' || st.visibility === 'hidden') return false;
    const r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  };
  const msChrome = document.querySelector('.ms-chrome');
  const bottomTabs = document.querySelector('.ms-bottom-tabs');
  const base = {
    innerWidth: window.innerWidth,
    innerHeight: window.innerHeight,
    docOverflowX: Math.max(
      document.documentElement.scrollWidth - document.documentElement.clientWidth,
      document.body.scrollWidth - window.innerWidth,
    ),
    hasMobileChrome: Boolean(msChrome),
    mobileBottomTabsVisible: visible(bottomTabs) || visible(document.querySelector('.ms-sidebar')),
    visibleSettingsCount: Array.from(document.querySelectorAll('.ui-dialog.settings-dialog')).filter(visible).length,
    visibleOtherSheetCount: Array.from(document.querySelectorAll('.sheet-panel'))
      .filter((el) => visible(el) && !el.closest('.settings-dialog')).length,
    uaIsMobile: /Mobile/.test(navigator.userAgent) && /Android/.test(navigator.userAgent),
  };
  const dlg = document.querySelector('.ui-dialog.settings-dialog');
  if (!visible(dlg)) return Object.assign(base, { present: false });

  const dr = dlg.getBoundingClientRect();
  const bodyEl = dlg.querySelector('.body');
  const activeTabEl = dlg.querySelector('.settings-tab-list [role="tab"][aria-selected="true"]');
  const bad = [];
  const candidates = dlg.querySelectorAll('input, select, textarea, button, [role="switch"], .ui-select, .ui-seg, .row');
  for (const el of candidates) {
    if (!visible(el)) continue;
    if (el.closest('.settings-tab-list')) continue;
    let p = el.parentElement;
    let inScroller = false;
    while (p && p !== dlg) {
      const ox = getComputedStyle(p).overflowX;
      if (ox === 'auto' || ox === 'scroll') {
        inScroller = true;
        break;
      }
      p = p.parentElement;
    }
    if (inScroller) continue;
    const r = el.getBoundingClientRect();
    if (r.right > dr.right + 2 || r.left < dr.left - 2) {
      bad.push({
        tag: el.tagName,
        cls: String(el.className || '').slice(0, 50),
        left: Math.round(r.left),
        right: Math.round(r.right),
        dlgRight: Math.round(dr.right),
      });
    }
  }
  return Object.assign(base, {
    present: true,
    activeTab: activeTabEl ? activeTabEl.innerText.trim() : '',
    rect: { x: Math.round(dr.x), y: Math.round(dr.y), width: Math.round(dr.width), height: Math.round(dr.height) },
    dlgOverflowX: dlg.scrollWidth - dlg.clientWidth,
    bodyContentOverflowX: bodyEl ? bodyEl.scrollWidth - bodyEl.clientWidth : null,
    badCount: bad.length,
    bad: bad.slice(0, 5),
  });
}

function stateSnapshot(page) {
  return page.evaluate(() => {
    const visible = (el) => {
      if (!el) return false;
      const st = getComputedStyle(el);
      if (st.display === 'none' || st.visibility === 'hidden') return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 && r.height > 0;
    };
    const settingsList = Array.from(document.querySelectorAll('.ui-dialog.settings-dialog')).filter(visible);
    const dialogs = Array.from(document.querySelectorAll('[role="dialog"]')).filter(visible).map((d) => ({
      cls: String(d.className || ''),
      text: (d.innerText || '').replace(/\s+/g, ' ').slice(0, 220),
    }));
    const settingsEl = settingsList[0] || null;
    return {
      settingsOpen: settingsList.length > 0,
      settingsCount: settingsList.length,
      dirtyHint: Boolean(settingsEl && (settingsEl.innerText || '').includes('有未保存的修改')),
      otherVisibleDialogs: dialogs.filter((d) => !d.cls.includes('settings-dialog')),
      otherVisibleSheetCount: Array.from(document.querySelectorAll('.sheet-panel'))
        .filter((el) => visible(el) && !el.closest('.settings-dialog')).length,
      guardIntercepted: window.__kimboxDesktopSettingsGuard ? window.__kimboxDesktopSettingsGuard.intercepted : null,
    };
  });
}

function confirmVisible(page) {
  return page.locator('[role="dialog"]:visible').filter({ hasText: /放弃未保存的修改/ }).count().then((n) => n > 0);
}

async function waitForSettings(page, open, timeout = 8000) {
  await page.waitForFunction((wantOpen) => {
    const list = Array.from(document.querySelectorAll('.ui-dialog.settings-dialog'));
    const vis = list.filter((el) => {
      const st = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return st.display !== 'none' && st.visibility !== 'hidden' && r.width > 0 && r.height > 0;
    });
    return wantOpen ? vis.length > 0 : vis.length === 0;
  }, open, { timeout });
}

async function pickPort(preferred) {
  function tryListen(port) {
    return new Promise((resolve) => {
      const srv = net.createServer();
      srv.once('error', () => resolve(0));
      srv.listen(port, '127.0.0.1', () => {
        const addr = srv.address();
        const actual = addr && typeof addr === 'object' ? addr.port : 0;
        srv.close(() => resolve(actual || 0));
      });
    });
  }
  for (const candidate of [preferred, 34831, 34832, 34833]) {
    if (candidate === 17234) continue;
    const got = await tryListen(candidate);
    if (got && got !== 17234) return got;
  }
  const ephemeral = await tryListen(0);
  if (!ephemeral || ephemeral === 17234) throw new Error('Could not allocate a non-17234 loopback port');
  return ephemeral;
}

function httpRequest(urlStr, method = 'GET', headers = {}, timeoutMs = 1000) {
  return new Promise((resolve, reject) => {
    const req = http.request(urlStr, { method, headers, timeout: timeoutMs }, (res) => {
      res.resume();
      res.on('end', () => resolve(res.statusCode || 0));
    });
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', reject);
    req.end();
  });
}

async function waitServerReady(origin, child) {
  const deadline = Date.now() + 35000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) {
      throw new Error(`kimi server exited early with code ${child.exitCode}`);
    }
    try {
      const code = await httpRequest(`${origin}/api/v1/healthz`, 'GET', {}, 1500);
      if (code === 200) return;
    } catch (_) {
      // not listening yet
    }
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error('Timed out waiting for isolated kimi server healthz');
}

function readToken() {
  const tokenPath = path.join(HOME_DIR, '.kimi-code', 'server.token');
  for (let i = 0; i < 40; i++) {
    try {
      const t = fs.readFileSync(tokenPath, 'utf8').trim();
      if (t) { secrets.add(t); secrets.add(encodeURIComponent(t)); return t; }
    } catch (_) {}
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 100);
  }
  throw new Error(`server.token not found at ${tokenPath}`);
}

function isPortListening(port) {
  return new Promise((resolve) => {
    const sock = net.createConnection({ host: '127.0.0.1', port });
    sock.once('connect', () => {
      sock.destroy();
      resolve(true);
    });
    sock.once('error', () => {
      sock.destroy();
      resolve(false);
    });
    sock.setTimeout(800, () => {
      sock.destroy();
      resolve(false);
    });
  });
}

function signalOwnGroup(child, signal) {
  if (!child || !child.pid) return;
  try { process.kill(-child.pid, signal); } catch (_) {}
  try { process.kill(child.pid, signal); } catch (_) {}
}

function resolveExecutable(cmd) {
  if (cmd.includes(path.sep)) return fs.realpathSync(cmd);
  for (const dir of (process.env.PATH || '').split(path.delimiter)) {
    if (!dir) continue;
    const p = path.join(dir, cmd);
    try {
      if (fs.statSync(p).isFile()) return fs.realpathSync(p);
    } catch (_) {}
  }
  throw new Error(`KIMI_BIN not found on PATH: ${cmd}`);
}

function waitForExit(child, timeoutMs) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return Promise.resolve(true);
  return new Promise((resolve) => {
    let settled = false;
    const done = (exited) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      child.off('exit', onExit);
      resolve(exited);
    };
    const timer = setTimeout(() => done(false), timeoutMs);
    const onExit = () => done(true);
    child.on('exit', onExit);
    // Re-check in case process exited between initial check and listener attach.
    if (child.exitCode !== null || child.signalCode !== null) done(true);
  });
}

async function newMobilePage(browser, width, height, origin, token) {
  const context = await browser.newContext({
    viewport: { width, height },
    isMobile: true,
    hasTouch: true,
    deviceScaleFactor: 2,
    locale: 'zh-CN',
    serviceWorkers: 'block',
    userAgent: MOBILE_UA,
  });
  const page = await context.newPage();
  page.setDefaultTimeout(8000);
  await page.route('**/*', async (route) => {
    const u = new URL(route.request().url());
    if (u.origin !== origin) {
      results.blockedExternal.push(u.origin + u.pathname);
      return route.abort();
    }
    if (u.pathname.endsWith('/remote-control/devices')) {
      return route.fulfill({ json: { code: 0, msg: 'success', data: { devices: [] } } });
    }
    return route.continue();
  });
  page.on('request', (req) => {
    if (req.url().startsWith(`${origin}/api/`) && req.method() !== 'GET') {
      const p = new URL(req.url()).pathname;
      let bodyJson = null;
      if (p === '/api/v1/ui-preferences' || p === '/api/v1/client-configs/batch') {
        try { bodyJson = JSON.parse(req.postData() || 'null'); } catch (_) { bodyJson = null; }
      }
      results.apiWrites.push({ method: req.method(), path: p, bodyJson });
    }
  });
  try {
    await page.goto(`${origin}/#token=${encodeURIComponent(token)}`, { waitUntil: 'domcontentloaded' });
  } catch (err) {
    throw new Error(redact(err && err.message ? err.message : err));
  }
  await page.waitForTimeout(1800);
  for (let round = 0; round < 3; round++) {
    const skip = page.locator('button:visible').filter({ hasText: /^(跳过|Skip)$/ }).first();
    if (await skip.count()) {
      await skip.click({ timeout: 3000 }).catch(() => {});
      await page.waitForTimeout(500);
    } else {
      break;
    }
  }
  await page.waitForTimeout(500);
  return { context, page };
}

async function shot(page, fileName) {
  const full = path.join(SHOTS_DIR, fileName);
  await page.screenshot({ path: full });
  results.screenshots.push(full);
  return full;
}

(async () => {
  fs.mkdirSync(HOME_DIR, { recursive: true });
  fs.mkdirSync(SHOTS_DIR, { recursive: true });

  const realKimiBin = resolveExecutable(KIMI_BIN);
  if (!fs.existsSync(CHROME_BIN)) throw new Error(`Chrome missing at ${CHROME_BIN}`);

  const port = await pickPort(34831);
  results.port = port;
  const origin = `http://127.0.0.1:${port}`;
  let serverChild = null;
  let browser = null;
  let token = '';

  try {
    const useNode = /\.(?:mjs|cjs|js)$/.test(realKimiBin);
    const cmd = useNode ? process.execPath : realKimiBin;
    const args = (useNode ? [realKimiBin] : []).concat(['server', '--port', String(port)]);
    serverChild = spawn(cmd, args, {
      cwd: HOME_DIR,
      env: Object.assign({}, process.env, {
        HOME: HOME_DIR,
        KIMI_CODE_HOME: path.join(HOME_DIR, '.kimi-code'),
        XDG_CONFIG_HOME: path.join(HOME_DIR, '.config'),
        XDG_CACHE_HOME: path.join(HOME_DIR, '.cache'),
        XDG_DATA_HOME: path.join(HOME_DIR, '.local/share'),
        KIMI_CODE_MODEL_CATALOG_REFRESH_ON_START: '0',
        KIMI_CODE_MODEL_CATALOG_REFRESH_INTERVAL_MS: '0',
        NO_COLOR: '1',
        CI: '1',
      }),
      detached: true,
      // Discard raw stdout/stderr: KCC server startup banner includes its bearer token.
      stdio: ['ignore', 'ignore', 'ignore'],
    });

    await waitServerReady(origin, serverChild);
    token = readToken();
    results.engineReady = true;
    console.log(redact(`Isolated KCC server ready at ${origin} (pid=${serverChild.pid}, home=${HOME_DIR})`));

    browser = await chromium.launch({
      executablePath: CHROME_BIN,
      headless: true,
      args: ['--no-sandbox', '--disable-dev-shm-usage'],
    });

    const { context, page } = await newMobilePage(browser, 393, 865, origin, token);
    results.mobileShellBeforeOpen = await page.evaluate(() => ({
      hasMsChrome: Boolean(document.querySelector('.ms-chrome')),
      innerWidth: window.innerWidth,
      innerHeight: window.innerHeight,
      ua: navigator.userAgent,
    }));

    // Kotlin token-parser parity checks (no org.json dependency).
    assert.strictEqual(androidParseToken(asEvaluateJavascriptResult('opened')), 'opened');
    assert.strictEqual(isConsumed(asEvaluateJavascriptResult('close-settings')), true);
    assert.strictEqual(isConsumed(asEvaluateJavascriptResult('subdialog')), true);
    assert.strictEqual(isConsumed(asEvaluateJavascriptResult('')), false);
    assert.strictEqual(isConsumed('""'), false);
    assert.strictEqual(isConsumed('null'), false);
    assert.strictEqual(isConsumed(null), false);
    record('kotlin-token-parser-parity', true, 'parseToken handles "opened"/"close-settings"/""/"null"/null identically');

    // 1. open.js returns 'opened', then 'already-open'.
    await runCheck('1-open-and-already-open', async () => {
      const r1 = await evalBridge(page, openJsSource);
      assert.strictEqual(r1, 'opened');
      await waitForSettings(page, true);
      await page.waitForTimeout(700);
      const r2 = await evalBridge(page, openJsSource);
      assert.strictEqual(r2, 'already-open');
      const st = await stateSnapshot(page);
      assert.strictEqual(st.settingsCount, 1);
      const shotPath = await shot(page, '01-opened-already-open-393.png');
      return { first: r1, second: r2, screenshot: shotPath };
    });

    // 2. All 9 tabs and the separate extensions link switch cleanly, zero horizontal overflow, native mobile shell behind.
    await runCheck('2-tabs-no-overflow-mobile-shell-behind', async () => {
      const tabsLocator = page.locator('.ui-dialog.settings-dialog .settings-tab-list [role="tab"]');
      const count = await tabsLocator.count();
      assert.strictEqual(count, 9, `expected 9 visible settings tabs, got ${count}`);
      assert.ok(await page.locator('.settings-dialog [data-settings-link=extensions]').isVisible(), 'extensions link missing');
      const tabResults = [];
      for (let i = 0; i < count; i++) {
        await tabsLocator.nth(i).click();
        await page.waitForFunction((idx) => {
          const tabs = document.querySelectorAll('.ui-dialog.settings-dialog .settings-tab-list [role="tab"]');
          return tabs[idx] && tabs[idx].getAttribute('aria-selected') === 'true';
        }, i, { timeout: 5000 });
        await page.waitForTimeout(400);
        const metrics = await page.evaluate(collectLayoutMetrics);
        const shotPath = await shot(page, `tab-${String(i).padStart(2, '0')}.png`);
        const entry = {
          index: i,
          label: metrics.activeTab,
          docOverflowX: metrics.docOverflowX,
          dlgOverflowX: metrics.dlgOverflowX,
          bodyContentOverflowX: metrics.bodyContentOverflowX,
          badCount: metrics.badCount,
          bad: metrics.bad,
          hasMobileChrome: metrics.hasMobileChrome,
          mobileBottomTabsVisible: metrics.mobileBottomTabsVisible,
          uaIsMobile: metrics.uaIsMobile,
          screenshot: shotPath,
        };
        tabResults.push(entry);
        assert.ok(metrics.docOverflowX <= 1, `tab ${i} doc overflow ${metrics.docOverflowX}`);
        assert.ok(metrics.dlgOverflowX <= 1, `tab ${i} dialog overflow ${metrics.dlgOverflowX}`);
        assert.ok((metrics.bodyContentOverflowX || 0) <= 1, `tab ${i} body content overflow ${metrics.bodyContentOverflowX}`);
        assert.strictEqual(metrics.badCount, 0, `tab ${i} has out-of-bounds controls: ${JSON.stringify(metrics.bad)}`);
        assert.ok(metrics.hasMobileChrome, `tab ${i} missing .ms-chrome mobile shell`);
        assert.ok(metrics.uaIsMobile, `tab ${i} UA is no longer mobile`);
      }
      results.tabs = tabResults;
      // Return to General tab for subsequent tests.
      await tabsLocator.nth(0).click();
      await page.waitForTimeout(400);
      return { tabCount: count, allClean: true };
    });

    // 3. guard.js idempotent + Ctrl+, does not stack MobileSettingsSheet.
    await runCheck('3-guard-idempotent-and-blocks-ctrl-comma-stacking', async () => {
      const g1 = await evalBridge(page, guardJsSource);
      const g2 = await evalBridge(page, guardJsSource);
      assert.strictEqual(g1, 'installed');
      assert.strictEqual(g2, 'already-installed');
      const before = await stateSnapshot(page);
      assert.strictEqual(before.settingsOpen, true);
      assert.strictEqual(before.guardIntercepted, 0);

      await page.keyboard.down('Control');
      await page.keyboard.press(',');
      await page.keyboard.up('Control');
      await page.waitForTimeout(700);

      const after = await stateSnapshot(page);
      assert.strictEqual(after.settingsOpen, true);
      assert.strictEqual(after.settingsCount, 1);
      assert.strictEqual(after.otherVisibleSheetCount, 0, 'MobileSettingsSheet stacked on top of settings');
      assert.strictEqual(after.guardIntercepted, 1, 'guard handler should fire once for one keypress after double injection');
      const shotPath = await shot(page, '03-guard-ctrl-comma-no-stacking.png');
      return { g1, g2, before, after, screenshot: shotPath };
    });

    // 4. Dirty AGENTS.md back-key chain.
    await runCheck('4-back-unsaved-confirm-subdialog-discard-clean-empty', async () => {
      const tabsLocator = page.locator('.ui-dialog.settings-dialog .settings-tab-list [role="tab"]');
      await tabsLocator.nth(2).click();
      await page.waitForFunction(() => {
        const tabs = document.querySelectorAll('.ui-dialog.settings-dialog .settings-tab-list [role="tab"]');
        return tabs[2] && tabs[2].getAttribute('aria-selected') === 'true';
      }, undefined, { timeout: 5000 });
      await page.waitForTimeout(400);

      let agBtn = page.locator('.ui-dialog.settings-dialog [data-settings-subpage-origin="globalAgentsMd"]:visible');
      if (!(await agBtn.count())) {
        agBtn = page.locator('.ui-dialog.settings-dialog button:visible').filter({ hasText: /AGENTS\.md/ }).first();
      }
      assert.ok(await agBtn.count(), 'global AGENTS.md entry button not found');
      await agBtn.click();
      const textarea = page.locator('.ui-dialog.settings-dialog textarea:visible').first();
      await textarea.waitFor({ state: 'visible', timeout: 10000 });
      await page.waitForTimeout(600);
      await textarea.click();
      await page.keyboard.type('probe-unsaved-marker', { delay: 15 });
      await page.waitForTimeout(300);

      const dirtyState = await stateSnapshot(page);
      assert.strictEqual(dirtyState.settingsOpen, true);
      assert.strictEqual(dirtyState.dirtyHint, true, 'expected dirty hint 有未保存的修改');
      const dirtyShot = await shot(page, '04-agentsmd-dirty.png');

      // 4a. Back while dirty -> 'close-settings' + official confirm opens, settings stays.
      const b1 = await evalBridge(page, backJsSource);
      assert.strictEqual(b1, 'close-settings');
      assert.strictEqual(isConsumed(asEvaluateJavascriptResult(b1)), true);
      await page.waitForFunction(() => {
        return Array.from(document.querySelectorAll('[role="dialog"]')).some((el) => {
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && (el.innerText || '').includes('放弃未保存的修改');
        });
      }, undefined, { timeout: 5000 });
      const afterB1 = await stateSnapshot(page);
      assert.strictEqual(afterB1.settingsOpen, true, 'settings closed despite unsaved changes');
      assert.strictEqual(afterB1.dirtyHint, true);
      assert.ok((await confirmVisible(page)), 'official unsaved confirm not visible');
      const confirmShot = await shot(page, '04-back-1-unsaved-confirm.png');

      // 4b. Back while confirm on top -> 'subdialog', closes ONLY confirm, keeps dirty settings.
      const b2 = await evalBridge(page, backJsSource);
      assert.strictEqual(b2, 'subdialog');
      await page.waitForFunction(() => {
        return !Array.from(document.querySelectorAll('[role="dialog"]')).some((el) => {
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && (el.innerText || '').includes('放弃未保存的修改');
        });
      }, undefined, { timeout: 5000 });
      await page.waitForTimeout(300);
      const afterB2 = await stateSnapshot(page);
      assert.strictEqual(afterB2.settingsOpen, true, 'subdialog back closed the whole settings');
      assert.strictEqual(afterB2.dirtyHint, true, 'unsaved draft lost when closing confirm via back');
      assert.strictEqual(await confirmVisible(page), false);
      const subShot = await shot(page, '04-back-2-confirm-dismissed.png');

      // 4c. Back again -> 'close-settings' re-opens confirm; choose 放弃修改 to discard.
      const b3 = await evalBridge(page, backJsSource);
      assert.strictEqual(b3, 'close-settings');
      await page.waitForFunction(() => {
        return Array.from(document.querySelectorAll('[role="dialog"]')).some((el) => {
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && (el.innerText || '').includes('放弃未保存的修改');
        });
      }, undefined, { timeout: 5000 });
      const discardBtn = page.locator('button.confirm-dialog__confirm:visible').filter({ hasText: /^放弃修改$/ }).first();
      assert.ok(await discardBtn.count(), '放弃修改 confirm button not found');
      await discardBtn.click();
      await waitForSettings(page, false, 6000);
      await page.waitForTimeout(300);
      const afterDiscard = await stateSnapshot(page);
      assert.strictEqual(afterDiscard.settingsOpen, false);
      assert.strictEqual(await confirmVisible(page), false);
      const discardShot = await shot(page, '04-back-3-after-discard.png');

      // 4d. Clean settings reopen -> back -> 'close-settings' and settings closes without confirm.
      const reopen = await evalBridge(page, openJsSource);
      assert.strictEqual(reopen, 'opened');
      await waitForSettings(page, true);
      await page.waitForTimeout(600);
      // Expired bridge deadline (renderer stalled past the 600ms native timeout): must not click or dispatch Escape.
      const expiredRet = await evalBridge(page, 'window.__kpBackDeadlineMs = Date.now() - 1000;\n' + backJsSource);
      assert.strictEqual(expiredRet, '');
      assert.strictEqual((await stateSnapshot(page)).settingsOpen, true, 'expired back script must leave settings open');
      // Non-expired explicit deadline closes normally via official close path.
      const b4 = await evalBridge(page, 'window.__kpBackDeadlineMs = Date.now() + 60000;\n' + backJsSource);
      assert.strictEqual(b4, 'close-settings');
      await waitForSettings(page, false, 6000);
      await page.waitForTimeout(300);
      assert.strictEqual(await confirmVisible(page), false, 'clean settings close should not show discard confirm');
      const cleanCloseShot = await shot(page, '04-back-clean-closed.png');

      // 4e. Back when settings closed -> '' (not consumed).
      const b5 = await evalBridge(page, backJsSource);
      assert.strictEqual(b5, '');
      assert.strictEqual(isConsumed(asEvaluateJavascriptResult(b5)), false);

      return {
        steps: { b1, b2, b3, b4, b5, reopen, expiredRet },
        afterB1: { settingsOpen: afterB1.settingsOpen, dirtyHint: afterB1.dirtyHint, otherVisibleDialogs: afterB1.otherVisibleDialogs },
        afterB2: { settingsOpen: afterB2.settingsOpen, dirtyHint: afterB2.dirtyHint },
        screenshots: [dirtyShot, confirmShot, subShot, discardShot, cleanCloseShot],
      };
    });

    // 5. 320x720 narrow viewport overflow check.
    await runCheck('5-320x720-narrow-no-overflow', async () => {
      const { context: c320, page: p320 } = await newMobilePage(browser, 320, 720, origin, token);
      try {
        const r = await evalBridge(p320, openJsSource);
        assert.strictEqual(r, 'opened');
        await waitForSettings(p320, true);
        await p320.waitForTimeout(600);

        const mGeneral = await p320.evaluate(collectLayoutMetrics);
        const shotGeneral = await shot(p320, '05-320-general.png');
        assert.ok(mGeneral.docOverflowX <= 1, `320 general docOverflowX=${mGeneral.docOverflowX}`);
        assert.ok(mGeneral.dlgOverflowX <= 1, `320 general dlgOverflowX=${mGeneral.dlgOverflowX}`);
        assert.strictEqual(mGeneral.badCount, 0, `320 general bad=${JSON.stringify(mGeneral.bad)}`);

        await p320.locator('.ui-dialog.settings-dialog .settings-tab-list [role="tab"]').nth(2).click();
        await p320.waitForFunction(() => {
          const tabs = document.querySelectorAll('.ui-dialog.settings-dialog .settings-tab-list [role="tab"]');
          return tabs[2] && tabs[2].getAttribute('aria-selected') === 'true';
        }, undefined, { timeout: 5000 });
        await p320.waitForTimeout(400);
        const mAgent = await p320.evaluate(collectLayoutMetrics);
        const shotAgent = await shot(p320, '05-320-agent.png');
        assert.ok(mAgent.docOverflowX <= 1, `320 agent docOverflowX=${mAgent.docOverflowX}`);
        assert.ok(mAgent.dlgOverflowX <= 1, `320 agent dlgOverflowX=${mAgent.dlgOverflowX}`);
        assert.strictEqual(mAgent.badCount, 0, `320 agent bad=${JSON.stringify(mAgent.bad)}`);

        return { general: mGeneral, agent: mAgent, screenshots: [shotGeneral, shotAgent] };
      } finally {
        await c320.close();
      }
    });

    // 6. Bonus: KCC's own MobileSettingsSheet open beforehand -> open.js replaces it cleanly.
    await runCheck('6-bonus-web-mobile-sheet-replaced-by-full-settings', async () => {
      await page.keyboard.down('Control');
      await page.keyboard.press(',');
      await page.keyboard.up('Control');
      await page.waitForFunction(() => {
        return Array.from(document.querySelectorAll('.sheet-panel')).some((el) => {
          if (el.closest('.settings-dialog')) return false;
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && getComputedStyle(el).display !== 'none';
        });
      }, undefined, { timeout: 5000 });
      await page.waitForTimeout(400);
      const beforeOpen = await stateSnapshot(page);
      assert.ok(beforeOpen.otherVisibleSheetCount > 0, 'expected MobileSettingsSheet visible before open');
      const shotBefore = await shot(page, '06-mobile-sheet-before-open.png');

      const openRet = await evalBridge(page, openJsSource);
      assert.strictEqual(openRet, 'opened');
      await waitForSettings(page, true);
      await page.waitForFunction(() => {
        return !Array.from(document.querySelectorAll('.sheet-panel')).some((el) => {
          if (el.closest('.settings-dialog')) return false;
          const r = el.getBoundingClientRect();
          return r.width > 0 && r.height > 0 && getComputedStyle(el).display !== 'none';
        });
      }, undefined, { timeout: 6000 });
      await page.waitForTimeout(400);
      const afterOpen = await stateSnapshot(page);
      assert.strictEqual(afterOpen.settingsOpen, true);
      assert.strictEqual(afterOpen.otherVisibleSheetCount, 0);
      const shotAfter = await shot(page, '06-mobile-sheet-after-open.png');

      // Clean up settings on main page.
      const closeRet = await evalBridge(page, backJsSource);
      assert.strictEqual(closeRet, 'close-settings');
      await waitForSettings(page, false, 6000);
      return { openRet, beforeOpen, afterOpen, screenshots: [shotBefore, shotAfter] };
    });

    // 6b. Non-settings BottomSheet (e.g. project rename .ms-ws-sheet) must NOT be closed or scrim-clicked.
    await runCheck('6b-non-settings-bottomsheet-not-touched', async () => {
      await page.evaluate(() => {
        const root = document.createElement('div');
        root.id = 'probe-ws-sheet';
        root.className = 'sheet-root ms-ws-sheet';
        root.style.cssText = 'position:fixed;inset:0;z-index:9999;display:block;';
        const scrim = document.createElement('div');
        scrim.className = 'sheet-scrim';
        scrim.dataset.clicked = '0';
        scrim.addEventListener('click', () => { scrim.dataset.clicked = '1'; root.dataset.closed = '1'; root.remove(); });
        const panel = document.createElement('div');
        panel.className = 'sheet-panel';
        panel.setAttribute('role', 'dialog');
        panel.style.cssText = 'display:block;width:280px;height:240px;position:fixed;bottom:0;left:0;background:#fff;z-index:10000;';
        panel.innerHTML = '<input value="draft-name" aria-label="rename-draft">';
        root.appendChild(scrim);
        root.appendChild(panel);
        document.body.appendChild(root);
      });
      try {
        await page.waitForTimeout(120);
        const openRet = await evalBridge(page, openJsSource);
        assert.strictEqual(openRet, 'opened');
        await waitForSettings(page, true);
        await page.waitForTimeout(300);
        const probe = await page.evaluate(() => {
          const el = document.getElementById('probe-ws-sheet');
          const scrim = el ? el.querySelector('.sheet-scrim') : null;
          return { exists: Boolean(el), scrimClicked: scrim ? scrim.dataset.clicked : 'removed' };
        });
        assert.strictEqual(probe.exists, true, 'non-settings BottomSheet must remain in DOM');
        assert.strictEqual(probe.scrimClicked, '0', 'non-settings BottomSheet scrim must not be clicked');
        const settingsState = await stateSnapshot(page);
        assert.strictEqual(settingsState.settingsOpen, true);
        return { openRet, probe };
      } finally {
        await page.evaluate(() => {
          const el = document.getElementById('probe-ws-sheet');
          if (el) el.remove();
        });
        await page.keyboard.press('Escape').catch(() => {});
        // Close settings cleanly via bridge so next check starts clean.
        await evalBridge(page, backJsSource);
        await waitForSettings(page, false, 6000);
      }
    });

    await runCheck('extensions-mobile-entry-and-back', async () => {
      assert.strictEqual(await evalBridge(page, openJsSource), 'opened');
      await waitForSettings(page, true);
      await page.locator('.settings-dialog [data-settings-link=extensions]').click({ timeout: 5000 });
      await waitForSettings(page, false);
      const search = page.locator('.ext-page .ext-toolbar input').first();
      await search.click({ timeout: 5000 });
      assert.ok(await search.evaluate(el => document.activeElement === el));
      await page.goBack({ timeout: 5000 });
      await page.locator('.ext-page').waitFor({ state: 'hidden', timeout: 5000 });
      assert.ok(await page.locator('.ms-chrome').isVisible());
    });

    // Ensure no configuration or AGENTS.md file was persisted by our flows.
    await runCheck('7-read-only-persistence-guard', async () => {
      // The only expected configuration write is test setup clicking "Skip" on the
      // first-run onboarding dialog (sets onboarding.completed=true in temp HOME).
      const unexpectedWrites = results.apiWrites.filter((entry) => {
        // 2.12 getClientConfigs() batches read-only lookups via POST.
        if (entry.path === '/api/v1/client-configs/batch' && entry.method === 'POST' &&
            Array.isArray(entry.bodyJson?.names) && Object.keys(entry.bodyJson).length === 1) return false;
        if (entry.path === '/api/v1/ui-preferences' && entry.method === 'PATCH') {
          const parsed = entry.bodyJson;
          const ops = parsed && Array.isArray(parsed.ops) ? parsed.ops : [];
          if (ops.length > 0 && ops.every((op) => op && op.key === 'onboarding.completed' && op.value === true)) {
            return false;
          }
        }
        return true;
      });
      assert.deepStrictEqual(unexpectedWrites, [], `unexpected API writes: ${JSON.stringify(unexpectedWrites)}`);
      assert.ok(!results.apiWrites.some((e) => e.path === '/api/v1/config'), 'POST /api/v1/config must not happen');
      assert.ok(!results.apiWrites.some((e) => e.path.includes('/fs:content')), 'PUT /fs:content must not happen');
      const agentsFile = path.join(HOME_DIR, 'AGENTS.md');
      const agentsOnDisk = fs.existsSync(agentsFile) ? fs.readFileSync(agentsFile, 'utf8') : '';
      assert.ok(!agentsOnDisk.includes('probe-unsaved-marker'), 'unsaved probe text leaked into AGENTS.md on disk');
      return {
        totalNonGetApiRequests: results.apiWrites.length,
        unexpectedWrites: unexpectedWrites.length,
        configWrites: 0,
        fsContentWrites: 0,
        agentsFileUntouched: true,
      };
    });

    await context.close();
  } catch (fatal) {
    record('fatal-exception', false, { error: redact(String((fatal && fatal.stack) || fatal)).slice(0, 2000) });
  } finally {
    results.pass = results.checks.length > 0 && results.checks.every((c) => c.pass);
    if (browser) {
      await browser.close().catch(() => {});
      results.cleanup.browserClosed = true;
    }

    // Stop only our own spawned server process group; never scan or signal other processes.
    if (serverChild && serverChild.pid) {
      if (token && serverChild.exitCode === null) {
        await httpRequest(`${`http://127.0.0.1:${port}`}/api/v1/shutdown`, 'POST', {
          Authorization: `Bearer ${token}`,
          Origin: `http://127.0.0.1:${port}`,
        }, 1500).catch(() => {});
      }
      let exited = await waitForExit(serverChild, 2500);
      if (!exited) {
        signalOwnGroup(serverChild, 'SIGTERM');
        exited = await waitForExit(serverChild, 3000);
      }
      if (!exited) {
        signalOwnGroup(serverChild, 'SIGKILL');
        exited = await waitForExit(serverChild, 2000);
      }
      results.cleanup.serverExitCode = serverChild.exitCode;
      results.cleanup.serverSignal = serverChild.signalCode;
    }
    try {
      fs.unlinkSync(path.join(HOME_DIR, '.kimi-code', 'server.token'));
      results.cleanup.serverTokenFileRemoved = true;
    } catch (err) {
      results.cleanup.serverTokenFileRemoved = !fs.existsSync(path.join(HOME_DIR, '.kimi-code', 'server.token'));
    }
    results.cleanup.portClosed = !(await isPortListening(port || 34831));
    if (!results.cleanup.portClosed || !results.cleanup.serverTokenFileRemoved) {
      results.pass = false;
      results.checks.push({
        name: 'cleanup-port-closed',
        pass: false,
        detail: { portClosed: results.cleanup.portClosed, serverTokenFileRemoved: results.cleanup.serverTokenFileRemoved },
      });
    } else {
      results.checks.push({ name: 'cleanup-port-closed', pass: true, detail: 'port closed and server.token removed' });
    }
    results.finishedAt = new Date().toISOString();
    const outFile = path.join(TMP_ROOT, 'results.json');
    fs.writeFileSync(outFile, JSON.stringify(results, (_k, v) => (typeof v === 'string' ? redact(v) : v), 2));
    const failed = results.checks.filter((c) => !c.pass);
    console.log(`\nRESULT: ${results.pass ? 'PASS' : 'FAIL'} (${results.checks.length - failed.length}/${results.checks.length} checks)`);
    console.log(`Results JSON: ${redact(outFile)}`);
    console.log(`Screenshots dir: ${redact(SHOTS_DIR)}`);
    if (!results.pass) process.exitCode = 1;
  }
})();
