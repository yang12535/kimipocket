#!/usr/bin/env node
/*
 * Issue #37：陈旧命令草稿自动弹出 slash 命令子弹窗护栏（draft-slash-menu-guard.js）
 * 浏览器端到端验证。默认自起隔离 KCC 2.11.0 实例（全新临时 HOME + 随机非 17234 loopback 端口），
 * 只使用合成草稿文本，不读取或操作用户真实账户、浏览器配置、手机或 17234 端口。
 *
 * 用法：
 *   node upstream-compat/tests/draft_slash_menu_verify.cjs
 *
 * 可选环境变量：
 *   KIMI_BIN               kimi CLI 入口 main.mjs 或二进制（建议指定打包版 2.11.0，默认 PATH 上的 kimi）
 *   CHROME_BIN             Chrome 路径（默认 /usr/bin/google-chrome）
 *   PLAYWRIGHT_CORE        playwright-core 路径或模块名（默认 'playwright-core'，自动回退本目录 node_modules）
 *   SLASH_GUARD_VERIFY_DIR 临时目录父路径（默认 os.tmpdir()/kimipocket-draft-slash-verify，禁止仓库内）
 *
 * 远程页面覆盖方式：用 Playwright route 把官方远程控制域名 https://code-rc.kimi.com 映射回本地隔离引擎，
 * 页面 origin 与 RemoteControlActivity 相同（localStorage 独立），全程不向真实 code-rc.kimi.com 发请求。
 */
'use strict';

const fs = require('fs');
const http = require('http');
const path = require('path');
const assert = require('assert');
const { startIsolatedServer, stopIsolatedServer } = require('./run-verify.cjs');

const HERE = __dirname;
const GUARD_JS_PATH = path.resolve(HERE, '../assets/upstream-compat/draft-slash-menu-guard.js');
const CHROME_BIN = process.env.CHROME_BIN || '/usr/bin/google-chrome';
const guardSource = fs.readFileSync(GUARD_JS_PATH, 'utf8');

const { chromium } = require(process.env.PLAYWRIGHT_CORE || 'playwright-core');

const MOBILE_UA =
  'Mozilla/5.0 (Linux; Android 15; RMX3700; wv) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Version/4.0 Chrome/142.0.0.0 Mobile Safari/537.36';

const results = {
  pass: false,
  checks: [],
  engine: {},
  blockedExternal: [],
  postRequests: [],
  cleanup: {},
};

function redact(value) {
  let out = value === undefined || value === null ? '' : String(value);
  out = out
    .replace(/#token=[^\s"'&)]+/gi, '#token=<redacted>')
    .replace(/([?&](?:token|access_token|auth|api_key)=)[^\s"'&)]+/gi, '$1<redacted>')
    .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]+/gi, '$1<redacted>');
  if (results.engine.token) out = out.split(results.engine.token).join('<redacted>');
  return out;
}

function record(name, ok, detail) {
  const safeDetail = detail === undefined ? null : JSON.parse(redact(JSON.stringify(detail)));
  results.checks.push({ name: redact(name), pass: Boolean(ok), detail: safeDetail });
  console.log(`[${ok ? 'PASS' : 'FAIL'}] ${name}` + (detail === undefined ? '' : ' ' + redact(JSON.stringify(detail)).slice(0, 500)));
}

async function runCheck(name, fn) {
  try {
    const detail = await fn();
    record(name, true, detail);
  } catch (err) {
    record(name, false, { error: String((err && err.message) || err).slice(0, 800) });
  }
}

function evalGuard(page) {
  return page.evaluate((src) => (0, eval)(src), guardSource);
}

async function readComposerState(page) {
  return page.evaluate(() => {
    const vis = (el) => {
      if (!el) return false;
      const st = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return st.display !== 'none' && st.visibility !== 'hidden' && r.width > 0 && r.height > 0;
    };
    const pms = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]'));
    const slashOpenPms = pms.filter((el) => el.getAttribute('aria-controls') === 'composer-slash-menu' && el.getAttribute('aria-expanded') === 'true');
    const active = document.activeElement;
    return {
      slashAriaOpen: slashOpenPms.length,
      visibleSlashMenus: Array.from(document.querySelectorAll('.slash-menu')).filter(vis).map((e) => e.className),
      visibleTexts: pms.filter(vis).map((e) => e.textContent),
      activeInSlashMenu: Boolean(active && active.getAttribute && active.getAttribute('aria-controls') === 'composer-slash-menu'),
      draftNew: localStorage.getItem('kimi-web.draft.__new__'),
      sentinel: localStorage.getItem('kimi-web.verify-sentinel-queue'),
      guard: window.__kimboxDraftSlashGuardV1 ? {
        autoClosed: window.__kimboxDraftSlashGuardV1.autoClosed,
        allowedManual: window.__kimboxDraftSlashGuardV1.allowedManual,
      } : null,
    };
  });
}

async function setupContext(browser, options = {}) {
  const mobile = options.mobile !== false;
  const ctx = await browser.newContext({
    viewport: mobile ? { width: 393, height: 865 } : { width: 1280, height: 800 },
    isMobile: mobile,
    hasTouch: mobile,
    locale: 'zh-CN',
    serviceWorkers: 'block',
    userAgent: mobile ? MOBILE_UA : undefined,
  });
  const page = await ctx.newPage();
  await ctx.routeWebSocket('**/*', ws => {
    if (new URL(ws.url()).origin === options.origin.replace('http:', 'ws:')) ws.connectToServer();
    else ws.close();
  });
  await page.addInitScript(({ kv, credential, earlyGuard, expected }) => {
    if (location.origin !== expected) return;
    try {
      localStorage.setItem('kimi-web.onboarded', '1');
      localStorage.setItem('kimi-web.verify-sentinel-queue', '["verify-queue-sentinel"]');
      if (credential) {
        localStorage.setItem('kimi-web.server-credential', JSON.stringify({
          version: 1, credential, expiresAt: Date.now() + 3600 * 1000,
        }));
      }
      for (const [k, v] of Object.entries(kv)) {
        if (v === null) localStorage.removeItem(k);
        else localStorage.setItem(k, v);
      }
      if (earlyGuard) (0, eval)(earlyGuard);
    } catch (e) {
      window.__guardInitError = String(e);
    }
  }, { expected: options.origin, kv: options.seed || {}, credential: options.token, earlyGuard: options.earlyGuard ? guardSource : null });

  if (options.remoteProxy) {
    await installRemoteOriginRoute(ctx, options.remoteProxy, options.remoteOrigin);
  }
  page.on('request', (req) => {
    try {
      const u = new URL(req.url());
      if (req.method() !== 'GET' && (u.hostname === '127.0.0.1' || u.hostname === 'code-rc.kimi.com')) {
        results.postRequests.push({ method: req.method(), path: u.pathname });
      }
    } catch (_) {}
  });
  await blockAllExternal(ctx, results.engine.origin, options.remoteOrigin);
  return { ctx, page };
}

// Map official RC origin requests to the local isolated engine so the page runs with
// a remote origin (https://code-rc.kimi.com, isolated localStorage) and zero internet traffic.
async function installRemoteOriginRoute(ctx, srv, remoteOrigin) {
  await ctx.route(`${remoteOrigin}/**`, async (route) => {
    results.remoteRoutedCount = (results.remoteRoutedCount || 0) + 1;
    const req = route.request();
    const u = new URL(req.url());
    const headers = Object.assign({}, req.headers());
    headers.origin = srv.origin;
    headers.referer = srv.origin + '/';
    headers.host = new URL(srv.origin).host;
    let localPath = u.pathname;
    const devPrefixMatch = /^\/devices\/[^/]+(\/.*)?$/.exec(localPath);
    if (devPrefixMatch) {
      const rest = devPrefixMatch[1] || '/';
      if (rest.startsWith('/api/') || rest.startsWith('/ws') || rest === '/') localPath = rest;
    }
    const accept = String(headers.accept || '');
    if (localPath.startsWith('/devices/') && accept.includes('text/html')) localPath = '/';

    await new Promise((resolve) => {
      const r = http.request({
        host: '127.0.0.1',
        port: Number(new URL(srv.origin).port),
        method: req.method(),
        path: localPath + u.search,
        headers,
        timeout: 8000,
      }, (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const outHeaders = {};
          for (const [k, v] of Object.entries(res.headers)) {
            if (!v) continue;
            const lk = k.toLowerCase();
            if (lk === 'transfer-encoding' || lk === 'content-encoding' || lk === 'content-length' || lk === 'set-cookie') continue;
            if (lk === 'location' && typeof v === 'string') {
              outHeaders[lk] = v.split(srv.origin).join(remoteOrigin);
              continue;
            }
            outHeaders[lk] = v;
          }
          route.fulfill({ status: res.statusCode || 200, headers: outHeaders, body: Buffer.concat(chunks) }).then(resolve, () => resolve());
        });
      });
      r.on('error', () => { route.abort('connectionfailed').then(resolve, () => resolve()); });
      r.on('timeout', () => { r.destroy(); });
      const body = req.postDataBuffer();
      if (body) r.write(body);
      r.end();
    });
  });
}

async function blockAllExternal(ctx, localOrigin, remoteOrigin) {
  await ctx.route('**/*', async (route) => {
    const u = new URL(route.request().url());
    if (u.origin === localOrigin) return route.continue();
    // Delegate to the local-proxy route above; route.continue() would bypass it to the network.
    if (remoteOrigin && u.origin === remoteOrigin) return route.fallback();
    results.blockedExternal.push(u.origin);
    return route.abort('blockedbyclient');
  });
}

async function main() {
  const srv = await startIsolatedServer({prefix: 'SLASH_GUARD', subdir: 'draft-slash', ports: [0]});
  results.engine = srv;
  const localOrigin = srv.origin;
  const remoteOrigin = 'https://code-rc.kimi.com';
  let browser;
  try {
    browser = await chromium.launch({ executablePath: CHROME_BIN, headless: true });
    const res = await fetch(localOrigin + '/api/v1/sessions', {
      method: 'POST', redirect: 'error',
      headers: { Origin: localOrigin, Authorization: 'Bearer ' + srv.token, 'Content-Type': 'application/json' },
      body: JSON.stringify({ cwd: srv.homeDir }),
    });
    const sidA = (await res.json()).data?.id;
    assert(sidA, '测试会话创建失败');

    await runCheck('对照组（未注入护栏）：新建会话 __new__ 残留 / 草稿在移动端自动弹出命令子弹窗', async () => {
      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token,
        seed: { 'kimi-web.draft.__new__': '/comp' },
      });
      try {
        await page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const st = await readComposerState(page);
        assert(st.slashAriaOpen >= 1, '对照组应出现 slash 菜单打开状态: ' + JSON.stringify(st));
        assert(st.visibleSlashMenus.length >= 1, '对照组应有可见的 .slash-menu: ' + JSON.stringify(st));
        return { reproduced: true, slashAriaOpen: st.slashAriaOpen, visibleSlashMenus: st.visibleSlashMenus, pm: st.visibleTexts };
      } finally { await ctx.close(); }
    });

    await runCheck('onPageFinished 晚注入：已弹出的残留草稿命令子弹窗被关闭，草稿与 localStorage 原样保留', async () => {
      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token,
        seed: { 'kimi-web.draft.__new__': '/comp' },
      });
      try {
        await page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const before = await readComposerState(page);
        assert(before.slashAriaOpen >= 1, '注入前应已自动弹出');
        const storage = () => page.evaluate(() => JSON.stringify(Object.entries(localStorage).sort()));
        const lsBefore = await storage();
        const ret = await evalGuard(page);
        await page.waitForTimeout(300);
        const after = await readComposerState(page);
        assert(await storage() === lsBefore, '关闭自动弹窗不得改写或删除任何 localStorage 键');
        assert.strictEqual(ret, 'installed');
        assert.strictEqual(after.slashAriaOpen, 0, '注入后菜单内部状态应为关闭: ' + JSON.stringify(after));
        assert.strictEqual(after.visibleSlashMenus.length, 0);
        assert.strictEqual(after.draftNew, '/comp');
        assert.deepStrictEqual(after.visibleTexts, ['/comp']);
        assert.strictEqual(after.sentinel, '["verify-queue-sentinel"]');
        assert(!after.activeInSlashMenu, '焦点不应停在命令菜单搜索框');
        await page.waitForTimeout(1500);
        const later = await readComposerState(page);
        assert.strictEqual(later.slashAriaOpen, 0, '1.5s 后菜单不应重弹');
        assert.strictEqual(later.draftNew, '/comp');
        return { beforeOpen: before.slashAriaOpen, afterOpen: after.slashAriaOpen, draftPreserved: after.draftNew, guard: after.guard };
      } finally { await ctx.close(); }
    });

    await runCheck('预注入护栏：阻止首屏自动弹出、手动输入 / 正常弹出且长开不误关、恢复后修改不被破坏', async () => {
      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token, earlyGuard: true,
        seed: { 'kimi-web.draft.__new__': '/comp' },
      });
      try {
        await page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const initial = await readComposerState(page);
        assert.strictEqual(initial.slashAriaOpen, 0, '预注入后首屏不应弹命令子弹窗: ' + JSON.stringify(initial));
        assert.strictEqual(initial.draftNew, '/comp');
        assert.strictEqual(initial.visibleTexts.join(''), '/comp');

        const pm = page.locator('.ProseMirror[contenteditable="true"]:visible').last();
        await pm.click();
        await page.keyboard.type('x');
        await page.waitForTimeout(300);
        const afterEdit = await readComposerState(page);
        assert.strictEqual(afterEdit.visibleTexts.join(''), '/compx', '用户修改恢复草稿应生效: ' + JSON.stringify(afterEdit));

        await page.keyboard.press('Control+A');
        await page.keyboard.press('Backspace');
        await page.keyboard.type('/');
        await page.waitForTimeout(350);
        const manual = await readComposerState(page);
        assert.strictEqual(manual.slashAriaOpen, 1, '手动输入 / 必须正常弹出菜单: ' + JSON.stringify(manual));
        assert.strictEqual(manual.visibleSlashMenus.length, 1, '手动弹出后菜单 DOM 可见');

        await page.waitForTimeout(1500);
        const stillOpen = await readComposerState(page);
        assert.strictEqual(stillOpen.slashAriaOpen, 1, '手动打开的菜单停留 1.5s 不应被护栏误关: ' + JSON.stringify(stillOpen));

        const ret2 = await evalGuard(page);
        await page.waitForTimeout(300);
        const afterReinject = await readComposerState(page);
        assert.strictEqual(ret2, 'already-installed');
        assert.strictEqual(afterReinject.slashAriaOpen, 1, '重复注入不得关闭用户手动打开的菜单');

        await page.keyboard.press('Escape');
        await pm.click();
        await page.keyboard.press('Control+A');
        await page.keyboard.press('Backspace');
        await page.keyboard.insertText('/');
        await page.waitForTimeout(500);
        assert.strictEqual((await readComposerState(page)).slashAriaOpen, 1, '无 keydown 的输入法输入也应弹出菜单');
        return {
          initialAutoClosed: initial.guard && initial.guard.autoClosed,
          editedDraft: afterEdit.visibleTexts.join(''),
          manualOpen: manual.slashAriaOpen,
          stayedOpen: stillOpen.slashAriaOpen === 1,
          reinjectResult: ret2,
        };
      } finally { await ctx.close(); }
    });

    await runCheck('主动点击「命令」按钮与 @ 提及菜单不受护栏干扰', async () => {
      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token, earlyGuard: true,
        seed: { 'kimi-web.draft.__new__': '' },
      });
      try {
        await page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const pm = page.locator('.ProseMirror[contenteditable="true"]:visible').last();
        await pm.click();
        await page.keyboard.type('@');
        await page.waitForTimeout(500);
        const mention = await page.evaluate(() => ({
          controls: Array.from(document.querySelectorAll('.ProseMirror[aria-controls]')).map((e) => e.getAttribute('aria-controls')),
        }));
        assert(mention.controls.includes('composer-mention-menu'), '@ 提及菜单应正常弹出: ' + JSON.stringify(mention));
        await page.keyboard.press('Escape');
        await page.waitForTimeout(200);
        await page.keyboard.press('Control+A');
        await page.keyboard.press('Backspace');
        await page.waitForTimeout(150);

        const plusBtn = page.locator('button.composer-attach, .composer button[aria-haspopup="menu"]').first();
        let slashClicked = false;
        if (await plusBtn.count()) {
          await plusBtn.click();
          await page.waitForTimeout(350);
          const row = page.locator('.am-row').filter({ hasText: /^(命令|Commands)$/ }).first();
          if (await row.count() === 0) {
            const alt = page.locator('.am-row').filter({ hasText: /命令|Commands/ }).first();
            if (await alt.count()) { await alt.click(); slashClicked = true; }
          } else {
            await row.click();
            slashClicked = true;
          }
        }
        await page.waitForTimeout(500);
        const afterSlashBtn = await readComposerState(page);
        assert(slashClicked, '移动端应能找到 + -> 命令入口');
        assert(afterSlashBtn.slashAriaOpen >= 1 || afterSlashBtn.visibleSlashMenus.length >= 1, '点击命令按钮应打开命令菜单: ' + JSON.stringify(afterSlashBtn));
        return { mentionControls: mention.controls, slashBtnOpen: afterSlashBtn.slashAriaOpen };
      } finally { await ctx.close(); }
    });

    await runCheck('已有会话草稿 ↔ 新建会话（__new__ 不在列表展示）来回切换与 SPA 导航不弹窗、草稿各自保留', async () => {
      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token, earlyGuard: true,
        seed: {
          'kimi-web.draft.__new__': '/comp',
          [`kimi-web.draft.${sidA}`]: '/help',
        },
      });
      try {
        await page.goto(`${localOrigin}/sessions/${sidA}?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const s0 = await readComposerState(page);
        assert.strictEqual(s0.slashAriaOpen, 0, '进入带 /help 草稿的已有会话不应弹菜单: ' + JSON.stringify(s0));

        const navigate = path => page.evaluate(url => {
          history.pushState({}, '', url);
          window.dispatchEvent(new PopStateEvent('popstate'));
        }, path);
        for (let round = 0; round < 3; round++) {
          await navigate('/?mView=chat');
          await page.waitForTimeout(900);
          const sn = await readComposerState(page);
          assert.strictEqual(sn.slashAriaOpen, 0, `第 ${round + 1} 轮切回新建会话不应弹菜单: ` + JSON.stringify(sn));
          assert.deepStrictEqual(sn.visibleTexts, ['/comp']);
          assert.strictEqual(sn.draftNew, '/comp', '新建会话草稿必须保留');

          await navigate(`/sessions/${sidA}?mView=chat`);
          await page.waitForTimeout(900);
          const sa = await readComposerState(page);
          assert.strictEqual(sa.slashAriaOpen, 0, `第 ${round + 1} 轮 SPA 切回已有会话不应弹菜单: ` + JSON.stringify(sa));
          assert.deepStrictEqual(sa.visibleTexts, ['/help']);
          const savedA = await page.evaluate((sid) => localStorage.getItem(`kimi-web.draft.${sid}`), sidA);
          assert(savedA !== null && savedA.startsWith('/'), '会话 A 草稿必须仍在 localStorage: ' + String(savedA));
        }

        await navigate('/?mView=chat');
        await page.waitForTimeout(600);
        const pm = page.locator('.ProseMirror[contenteditable="true"]:visible').last();
        await pm.evaluate((el) => el.focus());
        await page.keyboard.press('Control+A');
        await page.keyboard.press('Backspace');
        await page.keyboard.type('/');
        await page.waitForTimeout(350);
        const manual = await readComposerState(page);
        assert.strictEqual(manual.slashAriaOpen, 1, '多次 SPA 切换后手动 / 仍正常弹出');
        return { rounds: 3, manualSlashAfterSpa: manual.slashAriaOpen };
      } finally { await ctx.close(); }
    });

    await runCheck('snapshot 快照草稿（kimi-web.draft-snapshot.__new__）恢复不触发弹窗且不破坏快照', async () => {
      const first = await setupContext(browser, { origin: localOrigin, token: srv.token });
      let snapshot = null;
      try {
        await first.page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await first.page.waitForTimeout(2000);
        const pm = first.page.locator('.ProseMirror[contenteditable="true"]:visible').last();
        await pm.click();
        await first.page.keyboard.type('/compact');
        await first.page.keyboard.press('Escape');
        await first.page.waitForTimeout(500);
        snapshot = await first.page.evaluate(() => localStorage.getItem('kimi-web.draft-snapshot.__new__'));
      } finally { await first.ctx.close(); }

      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token, earlyGuard: true,
        seed: {
          'kimi-web.draft.__new__': '',
          'kimi-web.draft-snapshot.__new__': snapshot || JSON.stringify({}),
        },
      });
      try {
        await page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const st = await readComposerState(page);
        assert(snapshot, '必须生成真实的草稿快照');
        assert(st.visibleTexts.join('').includes('/compact'), '快照草稿文本应恢复: ' + JSON.stringify(st));
        const savedSnap = await page.evaluate(() => localStorage.getItem('kimi-web.draft-snapshot.__new__'));
        assert.strictEqual(savedSnap, snapshot, '护栏不得篡改快照草稿');
        assert.strictEqual(st.slashAriaOpen, 0, '快照恢复的 / 草稿不应自动弹菜单: ' + JSON.stringify(st));
        return { hasSnapshot: Boolean(snapshot), restoredText: st.visibleTexts.join(''), slashOpen: st.slashAriaOpen };
      } finally { await ctx.close(); }
    });

    await runCheck('桌面 UA 本地页面：预注入拦截草稿自动弹窗，手动输入 / 正常弹出', async () => {
      const { ctx, page } = await setupContext(browser, {
        origin: localOrigin, token: srv.token, mobile: false, earlyGuard: true,
        seed: { 'kimi-web.draft.__new__': '/compact' },
      });
      try {
        await page.goto(`${localOrigin}/?mView=chat#token=${srv.token}`);
        await page.waitForTimeout(2500);
        const st = await readComposerState(page);
        assert.strictEqual(st.slashAriaOpen, 0, '桌面预注入不应弹菜单');
        assert(st.visibleTexts.join('').includes('/compact'));
        const pm = page.locator('.ProseMirror[contenteditable="true"]:visible').last();
        await pm.click();
        await page.keyboard.press('Control+A');
        await page.keyboard.press('Backspace');
        await page.keyboard.type('/');
        await page.waitForTimeout(1200);
        const manual = await readComposerState(page);
        assert.strictEqual(manual.slashAriaOpen, 1, '桌面手动输入 / 正常弹出并保持');
        return { initialOpen: st.slashAriaOpen, manualOpen: manual.slashAriaOpen };
      } finally { await ctx.close(); }
    });

    await runCheck('远程页面 origin（https://code-rc.kimi.com/devices/<id>/）：草稿保留、自动弹窗被拦、手动 / 正常', async () => {
      const ctrl = await setupContext(browser, {
        origin: remoteOrigin, token: srv.token, remoteProxy: srv, remoteOrigin,
        seed: { 'kimi-web.draft.__new__': '/comp' },
      });
      try {
        await ctrl.page.goto(`${remoteOrigin}/devices/kimipocket-synthetic-dev/?mView=chat&rc=1&from=kimi_code_cli`);
        await ctrl.page.waitForTimeout(3500);
        const ctrlState = await readComposerState(ctrl.page);
        assert(ctrlState.slashAriaOpen >= 1 || ctrlState.visibleSlashMenus.length >= 1, '远程 origin 未注入控制组应复现自动弹窗: ' + JSON.stringify(ctrlState));
      } finally { await ctrl.ctx.close(); }

      const { ctx, page } = await setupContext(browser, {
        origin: remoteOrigin, token: srv.token, remoteProxy: srv, remoteOrigin, earlyGuard: true,
        seed: { 'kimi-web.draft.__new__': '/comp' },
      });
      try {
        await page.goto(`${remoteOrigin}/devices/kimipocket-synthetic-dev/?mView=chat&rc=1&from=kimi_code_cli`);
        await page.waitForTimeout(3500);
        const st = await readComposerState(page);
        assert.strictEqual(st.slashAriaOpen, 0, '远程 origin 预注入不应弹命令菜单: ' + JSON.stringify(st));
        assert(st.visibleTexts.join('').includes('/comp'), '远程 origin 草稿文本保留: ' + JSON.stringify(st));
        assert.strictEqual(st.draftNew, '/comp');
        assert.strictEqual(st.sentinel, '["verify-queue-sentinel"]');

        const pm = page.locator('.ProseMirror[contenteditable="true"]:visible').last();
        await pm.evaluate((el) => el.focus());
        await page.keyboard.press('Control+A');
        await page.keyboard.press('Backspace');
        await page.keyboard.type('/');
        await page.waitForTimeout(800);
        const manual = await readComposerState(page);
        assert.strictEqual(manual.slashAriaOpen, 1, '远程 origin 手动输入 / 正常弹出');
        assert.strictEqual(results.blockedExternal.length, 0, '测试期间不得有外网请求: ' + JSON.stringify(results.blockedExternal));
        assert((results.remoteRoutedCount || 0) > 20, '远程 origin 静态资源与 API 必须全部由本地隔离回源提供');
        return { remoteOrigin: new URL(page.url()).origin, pathname: new URL(page.url()).pathname, initialOpen: st.slashAriaOpen, manualOpen: manual.slashAriaOpen, draftKept: st.draftNew, remoteRoutedCount: results.remoteRoutedCount };
      } finally { await ctx.close(); }
    });

    await runCheck('安全边界：护栏运行期间零 prompt/命令提交、零外网请求尝试', async () => {
      const promptPosts = results.postRequests.filter((r) => /\/(prompts?|turns?|command)/i.test(r.path));
      assert.strictEqual(promptPosts.length, 0, '护栏不得触发任何 prompt/命令提交: ' + JSON.stringify(promptPosts));
      assert.strictEqual(results.blockedExternal.length, 0, '全程零外网请求尝试: ' + JSON.stringify(results.blockedExternal));
      return { postWriteCount: results.postRequests.length, promptPosts: promptPosts.length, blockedExternalCount: results.blockedExternal.length };
    });
  } finally {
    try { await browser?.close(); } finally {
      results.cleanup = { server: await stopIsolatedServer(srv), tmpRemoved: !fs.existsSync(srv.tmpRoot) };
    }
  }

  results.pass = results.checks.every((c) => c.pass) && Boolean(results.cleanup.server && results.cleanup.tmpRemoved);
  console.log('\n=== SUMMARY ===');
  console.log(JSON.stringify({ pass: results.pass, checks: results.checks.map((c) => ({ name: c.name, pass: c.pass })), cleanup: results.cleanup }, null, 2));
  if (!results.pass) process.exitCode = 1;
}

main().catch(async (err) => {
  console.error('Fatal:', redact((err && err.stack) || err));
  process.exit(1);
});
