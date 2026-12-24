#!/usr/bin/env node
/*
 * Issue #36.1 minimal reproduction + guard verification against real KCC web-dist.
 *
 * Usage:
 *   ENGINE_BASE=http://127.0.0.1:34721 \
 *   TOKEN_FILE=/path/to/isolated-home/.kimi-code/server.token \
 *   PLAYWRIGHT_CORE=/path/to/node_modules/playwright-core \
 *   CHROME_BIN=/usr/bin/google-chrome \
 *   node upstream-compat/tests/keyboard_swipe_verify.cjs
 */
'use strict';

const fs = require('fs');
const path = require('path');
const assert = require('assert');

if (!process.env.ENGINE_BASE) {
  console.error('ENGINE_BASE is required and must be an isolated loopback server (e.g. http://127.0.0.1:<port>).');
  process.exit(2);
}
const BASE = process.env.ENGINE_BASE;
(function assertLoopbackBase() {
  const u = new URL(BASE);
  if (u.protocol !== 'http:' || (u.hostname !== '127.0.0.1' && u.hostname !== 'localhost') || u.username || u.password) {
    throw new Error('ENGINE_BASE must be http://127.0.0.1:<port> or http://localhost:<port> without credentials');
  }
})();
const HERE = __dirname;
if (!process.env.TOKEN_FILE) {
  console.error('TOKEN_FILE is required (path to an isolated kimi server server.token); ENGINE_BASE must be loopback.');
  process.exit(2);
}
const TOKEN_FILE = process.env.TOKEN_FILE;
const PLAYWRIGHT_CORE = process.env.PLAYWRIGHT_CORE || 'playwright-core';
const CHROME_BIN = process.env.CHROME_BIN || '/usr/bin/google-chrome';
const GUARD_JS = path.resolve(HERE, '../assets/upstream-compat/composer-arrow-guard.js');

const { chromium } = require(PLAYWRIGHT_CORE);
const guardSource = fs.readFileSync(GUARD_JS, 'utf8');
const token = fs.readFileSync(TOKEN_FILE, 'utf8').trim();

function redact(value) {
  let out = value === undefined || value === null ? '' : String(value);
  out = out
    .replace(/#token=[^\s"'&)]+/gi, '#token=<redacted>')
    .replace(/([?&](?:token|access_token|auth|api_key)=)[^\s"'&)]+/gi, '$1<redacted>')
    .replace(/(Bearer\s+)[A-Za-z0-9._~+/=-]+/gi, '$1<redacted>');
  if (token) out = out.split(token).join('<redacted>');
  return out;
}

async function gotoLoopbackSafe(page, url) {
  try {
    await page.goto(url);
  } catch (err) {
    throw new Error(redact(err && err.message ? err.message : err));
  }
}

async function openComposer(browser, withGuard) {
  const context = await browser.newContext({
    viewport: { width: 393, height: 865 },
    isMobile: true,
    hasTouch: true,
    locale: 'zh-CN',
    serviceWorkers: 'block',
    userAgent: 'Mozilla/5.0 (Linux; Android 15; RMX3700; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/142.0.0.0 Mobile Safari/537.36',
  });
  const page = await context.newPage();
  await gotoLoopbackSafe(page, `${BASE}/#token=${token}`);
  await page.waitForTimeout(1200);

  const skip = page.locator('button:visible').filter({ hasText: /^(跳过|Skip)$/ }).first();
  if (await skip.count()) await skip.click();
  await page.waitForTimeout(200);
  const newBtn = page.locator('button:visible, [role=button]:visible').filter({ hasText: /新建会话|New (Session|Chat)/ }).first();
  if (await newBtn.count()) await newBtn.click();
  await page.waitForTimeout(1400);

  const pm = page.locator('.ProseMirror[contenteditable="true"]:visible').last();
  await pm.click();
  await page.keyboard.type('abcdefghij');
  await page.waitForTimeout(250);

  if (withGuard) await page.addScriptTag({ content: guardSource });

  const cdp = await context.newCDPSession(page);
  async function key(keyName, vk, modifiers = 0) {
    const code = keyName;
    await cdp.send('Input.dispatchKeyEvent', {
      type: 'rawKeyDown', key: keyName, code,
      windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk, modifiers,
    });
    await cdp.send('Input.dispatchKeyEvent', {
      type: 'keyUp', key: keyName, code,
      windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk, modifiers,
    });
  }
  async function setCaret(offset) {
    await page.evaluate((off) => {
      const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
      t.focus();
      const node = t.querySelector('p')?.firstChild || t.firstChild;
      const r = document.createRange();
      r.setStart(node, off);
      r.collapse(true);
      const s = getSelection();
      s.removeAllRanges();
      s.addRange(r);
    }, offset);
    await page.waitForTimeout(30);
  }
  async function state() {
    return page.evaluate(() => {
      const a = document.activeElement;
      const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
      const s = getSelection();
      return {
        activeIsEditor: a === t,
        activeTag: a && a.tagName,
        activeLabel: a && (a.getAttribute('aria-label') || a.className || ''),
        anchorOffset: s.anchorOffset,
        collapsed: s.isCollapsed,
        selected: s.toString(),
        text: t ? t.innerText.replace(/\n$/, '') : null,
        guardInstalled: Boolean(window.__kimboxImeArrowGuardV1),
      };
    });
  }
  return { page, context, key, setCaret, state };
}

(async () => {
  const browser = await chromium.launch({
    executablePath: CHROME_BIN,
    headless: true,
    // Simulates AwSettings.spatialNavigationEnabled forced to true by IME DPAD sendKeyEvent.
    args: ['--enable-spatial-navigation'],
  });
  try {
    // 1. Control: spatial navigation ON, NO guard -> ArrowRight at end escapes editor.
    const ctrl = await openComposer(browser, false);
    await ctrl.setCaret(10);
    await ctrl.key('ArrowRight', 39);
    await ctrl.page.waitForTimeout(50);
    const escaped = await ctrl.state();
    console.log('[control] spatial-nav ON, 1x ArrowRight at end:', redact(JSON.stringify(escaped)));
    assert.strictEqual(escaped.activeIsEditor, false, 'control must reproduce focus escape out of composer');
    await ctrl.context.close();

    // 2. Guard: same spatial navigation ON + composer-arrow-guard.js.
    const g = await openComposer(browser, true);
    assert.strictEqual((await g.state()).guardInstalled, true);

    await g.page.addScriptTag({ content: guardSource });
    const beforeIntercepted = await g.page.evaluate(() => window.__kimboxImeArrowGuardV1.intercepted);
    await g.setCaret(5);
    await g.key('ArrowLeft', 37);
    assert.strictEqual((await g.state()).anchorOffset, 4, 'single ArrowLeft moves 5 -> 4');
    assert.strictEqual(await g.page.evaluate(() => window.__kimboxImeArrowGuardV1.intercepted), beforeIntercepted + 1, 'guard is idempotent');

    await g.key('ArrowRight', 39);
    assert.strictEqual((await g.state()).anchorOffset, 5, 'single ArrowRight moves 4 -> 5');

    await g.page.evaluate(() => {
      const t = document.querySelector('.ProseMirror[contenteditable="true"]');
      for (let i = 0; i < 120; i++) {
        t.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowLeft', keyCode: 37, which: 37, bubbles: true, cancelable: true }));
      }
    });
    for (let i = 0; i < 25; i++) await g.key('ArrowLeft', 37);
    let s = await g.state();
    assert.strictEqual(s.activeIsEditor, true, 'focus stays in composer after left burst');
    assert.strictEqual(s.anchorOffset, 0, 'caret clamps at 0');

    await g.page.keyboard.insertText('Z');
    await g.page.waitForTimeout(80);
    assert.strictEqual((await g.state()).text.startsWith('Z'), true, 'insertText after left burst lands at offset 0');

    await g.page.evaluate(() => {
      const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
      t.focus();
      const r = document.createRange();
      r.selectNodeContents(t);
      r.collapse(false);
      const sel = getSelection();
      sel.removeAllRanges();
      sel.addRange(r);
    });
    await g.page.waitForTimeout(30);
    for (let i = 0; i < 40; i++) await g.key('ArrowRight', 39);
    s = await g.state();
    assert.strictEqual(s.activeIsEditor, true, 'focus stays in composer after 40x right overrun');
    assert.strictEqual(s.anchorOffset, s.text.length, 'caret clamps at text end');
    await g.page.keyboard.insertText('W');
    await g.page.waitForTimeout(80);
    assert.strictEqual((await g.state()).text.endsWith('W'), true, 'insertText after right burst lands at end');

    await g.key('ArrowLeft', 37, 8);
    await g.key('ArrowLeft', 37, 8);
    s = await g.state();
    assert.strictEqual(s.collapsed, false, 'Shift+ArrowLeft extends selection');
    assert.strictEqual(s.selected.length, 2, 'Shift+ArrowLeft selects 2 chars');
    assert.strictEqual(s.activeIsEditor, true);

    const boundaryChecks = await g.page.evaluate(async () => {
      const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
      const st = window.__kimboxImeArrowGuardV1;
      function fire(init) {
        const before = st.intercepted;
        const e = new KeyboardEvent('keydown', Object.assign({ key: 'ArrowLeft', keyCode: 37, which: 37, bubbles: true, cancelable: true }, init));
        t.dispatchEvent(e);
        return { prevented: e.defaultPrevented, guardHit: st.intercepted > before };
      }
      const plain = fire({});
      const unid37 = fire({ key: 'Unidentified', keyCode: 37 });
      const ctrl = fire({ ctrlKey: true });
      const alt = fire({ altKey: true });
      const meta = fire({ metaKey: true });
      const composingFlag = fire({ isComposing: true });
      const kc229 = fire({ key: 'Unidentified', keyCode: 229, which: 229 });
      const tab = fire({ key: 'Tab', keyCode: 9, which: 9 });

      t.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
      const duringComposition = fire({});
      t.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
      const justAfterCompositionEnd = fire({});
      await new Promise((r) => setTimeout(r, 45));
      const afterSettled = fire({});

      const preHandler = (e) => { e.preventDefault(); };
      t.addEventListener('keydown', preHandler);
      const preConsumed = fire({});
      t.removeEventListener('keydown', preHandler);

      return { plain, unid37, ctrl, alt, meta, composingFlag, kc229, tab, duringComposition, justAfterCompositionEnd, afterSettled, preConsumed };
    });
    console.log('[boundary checks]', redact(JSON.stringify(boundaryChecks)));
    assert.deepStrictEqual(boundaryChecks, {
      plain: { prevented: true, guardHit: true },
      unid37: { prevented: true, guardHit: true },
      ctrl: { prevented: false, guardHit: false },
      alt: { prevented: false, guardHit: false },
      meta: { prevented: true, guardHit: false }, // KCC ProseMirror consumes Meta+ArrowLeft; guard leaves it alone.
      composingFlag: { prevented: true, guardHit: true },
      kc229: { prevented: false, guardHit: false },
      tab: { prevented: false, guardHit: false },
      duringComposition: { prevented: true, guardHit: true },
      justAfterCompositionEnd: { prevented: true, guardHit: true },
      afterSettled: { prevented: true, guardHit: true },
      preConsumed: { prevented: true, guardHit: false },
    });

    // Even if IME never delivers compositionend/focusout and detaches the composing
    // target, guard has no sticky composing flag that could mute arrows forever.
    const leakedComposition = await g.page.evaluate(() => {
      const host = document.createElement('div');
      host.className = 'ProseMirror';
      host.setAttribute('contenteditable', 'true');
      host.style.cssText = 'position:fixed;left:-9999px;top:0;width:300px;height:40px;';
      const p = document.createElement('p');
      p.textContent = 'abcdef';
      host.appendChild(p);
      document.body.appendChild(host);
      window.__kbDetachedHost = host;
      const textNode = p.firstChild;
      host.focus();
      const r = document.createRange();
      r.setStart(textNode, 4);
      r.collapse(true);
      const sel = getSelection();
      sel.removeAllRanges();
      sel.addRange(r);
      const inner = document.createElement('span');
      inner.textContent = 'x';
      host.appendChild(inner);
      inner.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
      const st = window.__kimboxImeArrowGuardV1;
      const before = st.intercepted;
      const evDuring = new KeyboardEvent('keydown', { key: 'ArrowLeft', keyCode: 37, which: 37, bubbles: true, cancelable: true });
      inner.dispatchEvent(evDuring);
      inner.remove();
      const evAfterDetach = new KeyboardEvent('keydown', { key: 'ArrowLeft', keyCode: 37, which: 37, bubbles: true, cancelable: true });
      host.dispatchEvent(evAfterDetach);
      const out = {
        interceptedDuringComposition: evDuring.defaultPrevented && st.intercepted > before,
        interceptedAfterDetach: evAfterDetach.defaultPrevented && st.intercepted === before + 2,
        activeIsHost: document.activeElement === host,
      };
      host.remove();
      return out;
    });
    assert.deepStrictEqual(leakedComposition, { interceptedDuringComposition: true, interceptedAfterDetach: true, activeIsHost: true });
    console.log('[leaked composition never mutes guard]', redact(JSON.stringify(leakedComposition)));
    await g.context.close();

    // Trusted CDP composition + backlogged arrow bursts (regression for the real
    // WeChat IME failure mode where a burst right after/during composition ended
    // composition or arrived in the post-compositionend grace window).
    function cdpBurst(cdp, keyName, code, vk, count) {
      const jobs = [];
      for (let i = 0; i < count; i++) {
        jobs.push(cdp.send('Input.dispatchKeyEvent', {
          type: 'keyDown', key: keyName, code,
          windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk,
        }));
        jobs.push(cdp.send('Input.dispatchKeyEvent', {
          type: 'keyUp', key: keyName, code,
          windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk,
        }));
      }
      return Promise.all(jobs);
    }
    async function moveCaretToComposerEnd(page) {
      await page.evaluate(() => {
        const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
        t.focus();
        const r = document.createRange();
        r.selectNodeContents(t);
        r.collapse(false);
        const s = getSelection();
        s.removeAllRanges();
        s.addRange(r);
      });
      await page.waitForTimeout(30);
    }
    async function installCompositionProbe(page) {
      await page.evaluate(() => {
        const ed = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
        window.__kbCompProbe = { ed, start: 0, end: 0, focusout: 0 };
        ed.addEventListener('compositionstart', () => { window.__kbCompProbe.start++; });
        ed.addEventListener('compositionend', () => { window.__kbCompProbe.end++; });
        ed.addEventListener('focusout', () => { window.__kbCompProbe.focusout++; });
      });
    }
    async function readCompositionProbe(page) {
      return page.evaluate(() => {
        const p = window.__kbCompProbe;
        return { start: p.start, end: p.end, focusout: p.focusout, activeIsEditor: document.activeElement === p.ed };
      });
    }

    // Negative control: composition commit + immediate 20x ArrowRight escapes without guard.
    const ctrlCommit = await openComposer(browser, false);
    await moveCaretToComposerEnd(ctrlCommit.page);
    const ctrlCommitCdp = await ctrlCommit.context.newCDPSession(ctrlCommit.page);
    await ctrlCommitCdp.send('Input.imeSetComposition', { text: 'nihao', selectionStart: 5, selectionEnd: 5 });
    await ctrlCommit.page.waitForTimeout(40);
    await Promise.all([ctrlCommitCdp.send('Input.insertText', { text: '你好' }), cdpBurst(ctrlCommitCdp, 'ArrowRight', 'ArrowRight', 39, 20)]);
    await ctrlCommit.page.waitForTimeout(80);
    const ctrlCommitState = await ctrlCommit.state();
    assert.strictEqual(ctrlCommitState.activeIsEditor, false, 'control: commit+burst must reproduce focus escape without guard');
    await ctrlCommit.context.close();

    // A: 30x ArrowRight during active composition -> focus stays, composition not force-ended.
    const gA = await openComposer(browser, true);
    await moveCaretToComposerEnd(gA.page);
    await installCompositionProbe(gA.page);
    const cdpA = await gA.context.newCDPSession(gA.page);
    await cdpA.send('Input.imeSetComposition', { text: 'nihao', selectionStart: 5, selectionEnd: 5 });
    await gA.page.waitForTimeout(40);
    await cdpBurst(cdpA, 'ArrowRight', 'ArrowRight', 39, 30);
    await gA.page.waitForTimeout(80);
    const sA = await gA.state();
    assert.strictEqual(sA.activeIsEditor, true, 'active-composition 30x ArrowRight must keep focus in composer');
    assert.strictEqual(sA.text, 'abcdefghijnihao', 'composition text must stay intact (not prematurely committed by arrow 1)');
    const pA = await readCompositionProbe(gA.page);
    assert.strictEqual(pA.end, 0, 'A: compositionend must not fire during guarded arrow burst');
    assert.strictEqual(pA.focusout, 0, 'A: focusout must not fire during guarded arrow burst');
    await cdpA.send('Input.insertText', { text: '你好' });
    await gA.page.waitForTimeout(80);
    const sACommit = await gA.state();
    const pAAfter = await readCompositionProbe(gA.page);
    assert.strictEqual(sACommit.activeIsEditor, true, 'A: focus stays after committing after arrow burst');
    assert.strictEqual(sACommit.text, 'abcdefghij你好', 'A: subsequent insertText must commit composition as a whole');
    assert.strictEqual(pAAfter.end, 1, 'A: exactly one compositionend on explicit commit');
    assert.strictEqual(pAAfter.focusout, 0, 'A: no focusout through commit');
    await gA.context.close();

    // B: insertText commit -> immediate 20x ArrowRight burst (<30ms after compositionend).
    const gB = await openComposer(browser, true);
    await moveCaretToComposerEnd(gB.page);
    const cdpB = await gB.context.newCDPSession(gB.page);
    await cdpB.send('Input.imeSetComposition', { text: 'nihao', selectionStart: 5, selectionEnd: 5 });
    await gB.page.waitForTimeout(40);
    await Promise.all([cdpB.send('Input.insertText', { text: '你好' }), cdpBurst(cdpB, 'ArrowRight', 'ArrowRight', 39, 20)]);
    await gB.page.waitForTimeout(80);
    const sB = await gB.state();
    assert.strictEqual(sB.activeIsEditor, true, 'commit+immediate 20x ArrowRight must keep focus in composer');
    assert.strictEqual(sB.text, 'abcdefghij你好', 'committed text exact, no stray pinyin or lost characters');
    await gB.context.close();

    // C: 20x ArrowLeft from end during active composition -> must not land on + attach button.
    const gC = await openComposer(browser, true);
    await moveCaretToComposerEnd(gC.page);
    await installCompositionProbe(gC.page);
    const cdpC = await gC.context.newCDPSession(gC.page);
    await cdpC.send('Input.imeSetComposition', { text: 'abcdefgh', selectionStart: 8, selectionEnd: 8 });
    await gC.page.waitForTimeout(40);
    await cdpBurst(cdpC, 'ArrowLeft', 'ArrowLeft', 37, 20);
    await gC.page.waitForTimeout(80);
    const sC = await gC.state();
    assert.strictEqual(sC.activeIsEditor, true, 'active-composition 20x ArrowLeft must keep focus in composer');
    assert.strictEqual(sC.text, 'abcdefghijabcdefgh', 'C: composition text unchanged by guarded left arrows');
    const pC = await readCompositionProbe(gC.page);
    assert.strictEqual(pC.end, 0, 'C: compositionend must not fire during guarded left burst');
    assert.strictEqual(pC.focusout, 0, 'C: focusout must not fire during guarded left burst');
    await gC.context.close();

    // D: offset=2 inside composition -> 3x ArrowLeft -> insertText('CD') -> 20x ArrowRight.
    const gD = await openComposer(browser, true);
    await moveCaretToComposerEnd(gD.page);
    await installCompositionProbe(gD.page);
    const cdpD = await gD.context.newCDPSession(gD.page);
    await cdpD.send('Input.imeSetComposition', { text: 'nihao', selectionStart: 2, selectionEnd: 2 });
    await gD.page.waitForTimeout(40);
    await cdpBurst(cdpD, 'ArrowLeft', 'ArrowLeft', 37, 3);
    await gD.page.waitForTimeout(60);
    const pDMid = await readCompositionProbe(gD.page);
    assert.strictEqual(pDMid.activeIsEditor, true, 'D: focus stays after inner-composition left arrows');
    assert.strictEqual(pDMid.end, 0, 'D: inner left arrows must not end composition');
    assert.strictEqual(pDMid.focusout, 0, 'D: inner left arrows must not blur editor');
    await cdpD.send('Input.insertText', { text: 'CD' });
    await gD.page.waitForTimeout(80);
    const sDCommit = await gD.state();
    const pDCommit = await readCompositionProbe(gD.page);
    assert.strictEqual(sDCommit.activeIsEditor, true);
    assert.strictEqual(pDCommit.end, 1, 'D: insertText commits composition once');
    assert.strictEqual(pDCommit.focusout, 0);
    await cdpBurst(cdpD, 'ArrowRight', 'ArrowRight', 39, 20);
    await gD.page.waitForTimeout(80);
    const sDAfter = await gD.state();
    assert.strictEqual(sDAfter.activeIsEditor, true);
    assert.strictEqual(sDAfter.text, sDCommit.text, 'D: post-commit 20x ArrowRight must not change committed text');
    assert.strictEqual(sDCommit.text, 'abcdefghijCD', 'D: insertText after inner arrows commits clean text without stray pinyin');
    await gD.context.close();

    // E: preedit selection range highlighted -> arrows -> insertText('你好').
    const gE = await openComposer(browser, true);
    await moveCaretToComposerEnd(gE.page);
    await installCompositionProbe(gE.page);
    const cdpE = await gE.context.newCDPSession(gE.page);
    await cdpE.send('Input.imeSetComposition', { text: 'nihao', selectionStart: 0, selectionEnd: 3 });
    await gE.page.waitForTimeout(40);
    await cdpBurst(cdpE, 'ArrowRight', 'ArrowRight', 39, 3);
    await gE.page.waitForTimeout(60);
    const pEMid = await readCompositionProbe(gE.page);
    assert.strictEqual(pEMid.activeIsEditor, true);
    assert.strictEqual(pEMid.end, 0);
    assert.strictEqual(pEMid.focusout, 0);
    await cdpE.send('Input.insertText', { text: '你好' });
    await gE.page.waitForTimeout(80);
    const sE = await gE.state();
    assert.strictEqual(sE.activeIsEditor, true);
    assert.ok(!sE.text.includes('nihao'), 'E: raw pinyin must not leak into committed text');
    assert.strictEqual(sE.text, 'abcdefghij你好', 'E: preedit selection + arrows then insertText commits exact text');
    await gE.context.close();

    console.log('[trusted composition burst regressions]', redact(JSON.stringify({
      controlEscaped: !ctrlCommitState.activeIsEditor,
      A: sA.activeIsEditor && sACommit.text === 'abcdefghij你好',
      B: sB.activeIsEditor && sB.text === 'abcdefghij你好',
      C: sC.activeIsEditor && pC.end === 0,
      D: sDAfter.activeIsEditor,
      E: sE.activeIsEditor && !sE.text.includes('nihao'),
    })));

    console.log('PASS (part 1): Issue #36.1 reproduces without guard and composer-arrow-guard.js blocks all focus escapes (including active composition and post-commit bursts) while preserving Shift/modifiers/preConsumed.');

    await runEquivalenceAndLifecycle();
    console.log('PASS (part 2): complex ProseMirror native vs guard trajectories are 100% identical and guard survives SPA pushState.');
  } finally {
    await browser.close();
  }
})().catch((err) => {
  console.error('FAIL:', redact((err && err.stack) || err));
  process.exit(1);
});

async function runEquivalenceAndLifecycle() {
  async function buildComplexRun(extraArgs, injectGuard) {
    const browser = await chromium.launch({ executablePath: CHROME_BIN, headless: true, args: extraArgs });
    try {
      const context = await browser.newContext({
        viewport: { width: 393, height: 865 },
        isMobile: true,
        hasTouch: true,
        locale: 'zh-CN',
        serviceWorkers: 'block',
        userAgent: 'Mozilla/5.0 (Linux; Android 15; RMX3700; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/142.0.0.0 Mobile Safari/537.36',
      });
      const page = await context.newPage();
      await gotoLoopbackSafe(page, `${BASE}/#token=${token}`);
      await page.waitForTimeout(1200);
      const skip = page.locator('button:visible').filter({ hasText: /^(跳过|Skip)$/ }).first();
      if (await skip.count()) await skip.click();
      await page.waitForTimeout(200);
      const newBtn = page.locator('button:visible, [role=button]:visible').filter({ hasText: /新建会话|New (Session|Chat)/ }).first();
      if (await newBtn.count()) await newBtn.click();
      await page.waitForTimeout(1500);
      if (injectGuard) await page.addScriptTag({ content: guardSource });

      async function pastePlain(text) {
        await page.evaluate((txt) => {
          const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
          t.focus();
          const dt = new DataTransfer();
          dt.setData('text/plain', txt);
          t.dispatchEvent(new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true }));
        }, text);
        await page.waitForTimeout(120);
      }

      await page.evaluate(() => {
        const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
        t.focus();
      });
      await page.keyboard.press('Control+A');
      await page.keyboard.press('Backspace');
      await page.waitForTimeout(150);

      // One real paste transaction builds 4 paragraphs (3rd line is an EMPTY paragraph),
      // reviving real link and mention inline atoms via KCC parseClipboardText.
      const multi = '甲中😀👨‍👩‍👧Ae\u0301 [示例链接](https://example.com/doc) 中[文件](src/index.ts)\n'
        + '二段👨‍👩‍👧B\n'
        + '\n'
        + '末段e\u0301终🎉';
      await pastePlain(multi);
      await page.waitForTimeout(200);

      // Insert pasted_text atom (>2000 chars, single line) into the middle of P1 via real paste.
      await page.evaluate(() => {
        const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
        const p1 = t.querySelectorAll('p')[1];
        t.focus();
        const r = document.createRange();
        r.setStart(p1.firstChild, 2);
        r.collapse(true);
        const s = getSelection();
        s.removeAllRanges();
        s.addRange(r);
      });
      await page.waitForTimeout(80);
      await pastePlain('长粘贴片段😀' + 'x'.repeat(2010));
      await page.waitForTimeout(250);

      const structure = await page.evaluate(() => {
        const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
        const ps = Array.from(t.querySelectorAll('p'));
        return {
          pCount: ps.length,
          emptyFlags: ps.map((p) => p.textContent.length === 0),
          pastedAtomCount: t.querySelectorAll('.pasted-text-pill').length,
          linkAtomCount: t.querySelectorAll('.link-pill').length,
          mentionAtomCount: t.querySelectorAll('.mention-file').length,
        };
      });
      assert.deepStrictEqual(structure, {
        pCount: 4,
        emptyFlags: [false, false, true, false],
        pastedAtomCount: 1,
        linkAtomCount: 1,
        mentionAtomCount: 1,
      }, 'complex document structure must include 4 paragraphs (1 empty) and all 3 atom types');

      async function snap() {
        return page.evaluate(() => {
          const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
          const s = getSelection();
          function pathFromRoot(node) {
            const parts = [];
            let cur = node;
            while (cur && cur !== t) {
              const parent = cur.parentNode;
              if (!parent) break;
              parts.unshift(Array.prototype.indexOf.call(parent.childNodes, cur));
              cur = parent;
            }
            return parts.join('.');
          }
          let splitGrapheme = '';
          if (s.anchorNode && s.anchorNode.nodeType === 3 && s.isCollapsed) {
            const str = s.anchorNode.textContent;
            const o = s.anchorOffset;
            const prev = str.charCodeAt(o - 1), next = str.charCodeAt(o);
            if (prev >= 0xD800 && prev <= 0xDBFF && next >= 0xDC00 && next <= 0xDFFF) splitGrapheme = 'surrogate';
            if (prev === 0x200D || next === 0x200D) splitGrapheme = 'zwj';
            if (next === 0x0301) splitGrapheme = 'combining';
          }
          return {
            aPath: s.anchorNode ? pathFromRoot(s.anchorNode) : null,
            aOff: s.anchorOffset,
            fPath: s.focusNode ? pathFromRoot(s.focusNode) : null,
            fOff: s.focusOffset,
            collapsed: s.isCollapsed,
            type: s.type,
            activeIsEditor: document.activeElement === t,
            splitGrapheme,
          };
        });
      }

      async function setCaretToStart() {
        await page.evaluate(() => {
          const t = Array.from(document.querySelectorAll('.ProseMirror[contenteditable="true"]')).find((x) => x.offsetParent);
          t.focus();
          const r = document.createRange();
          r.setStart(t.querySelector('p'), 0);
          r.collapse(true);
          const s = getSelection();
          s.removeAllRanges();
          s.addRange(r);
        });
        await page.waitForTimeout(60);
      }

      const cdp = await context.newCDPSession(page);
      async function key(keyName, vk, modifiers = 0) {
        await cdp.send('Input.dispatchKeyEvent', {
          type: 'rawKeyDown', key: keyName, code: keyName,
          windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk, modifiers,
        });
        await cdp.send('Input.dispatchKeyEvent', {
          type: 'keyUp', key: keyName, code: keyName,
          windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk, modifiers,
        });
      }

      async function walk(direction, vk, limit) {
        const trace = [];
        for (let i = 0; i < limit; i++) {
          await key(direction, vk);
          await page.waitForTimeout(18);
          const s = await snap();
          trace.push(s);
          const n = trace.length;
          if (n > 20 && trace.slice(n - 20).every((x) => x.aPath === s.aPath && x.aOff === s.aOff && x.fPath === s.fPath && x.fOff === s.fOff && x.type === s.type)) {
            break;
          }
        }
        return trace;
      }

      await setCaretToStart();
      const traceRight = [await snap(), ...(await walk('ArrowRight', 39, 250))];
      const traceLeft = await walk('ArrowLeft', 37, 250);

      await setCaretToStart();
      const traceShift = [];
      for (let i = 0; i < 40; i++) {
        await key('ArrowRight', 39, 8);
        await page.waitForTimeout(18);
        traceShift.push(await snap());
      }

      const allTrace = [...traceRight, ...traceLeft, ...traceShift];
      const lastLeft = traceLeft[traceLeft.length - 1];
      assert.strictEqual(lastLeft.aOff, 0, 'walked all the way back to document start');
      assert.strictEqual(lastLeft.aPath, '0.0', 'back at P0 first text node');

      let spa = null;
      if (injectGuard) {
        assert.strictEqual(allTrace.every((x) => x.activeIsEditor), true, 'guard never lets focus leave composer during any traversal');
        spa = await page.evaluate(() => {
          const before = window.__kimboxImeArrowGuardV1;
          history.pushState({ kb: 1 }, '', location.pathname + location.search + '#/kb-spa-verify');
          return { sameRef: window.__kimboxImeArrowGuardV1 === before };
        });
        await setCaretToStart();
        for (let i = 0; i < 180; i++) await key('ArrowRight', 39);
        const after = await snap();
        const endRef = traceRight[traceRight.length - 1];
        spa.flagStillPresent = await page.evaluate(() => Boolean(window.__kimboxImeArrowGuardV1));
        spa.stillInEditor = after.activeIsEditor;
        spa.sameEndPosition = after.aPath === endRef.aPath && after.aOff === endRef.aOff;
      }

      return { structure, traceRight, traceLeft, traceShift, splitCount: allTrace.filter((x) => x.splitGrapheme).length, spa };
    } finally {
      await browser.close();
    }
  }

  // Control: spatial navigation OFF, no guard. Test: spatial navigation ON, guard injected.
  const nat = await buildComplexRun([], false);
  const grd = await buildComplexRun(['--enable-spatial-navigation'], true);

  const strip = (arr) => arr.map(({ splitGrapheme, ...rest }) => rest);
  assert.deepStrictEqual(strip(grd.traceRight), strip(nat.traceRight), 'ArrowRight trajectories (start->end + 20 overruns) must match native 100%');
  assert.deepStrictEqual(strip(grd.traceLeft), strip(nat.traceLeft), 'ArrowLeft trajectories (end->start + 20 overruns) must match native 100%');
  assert.deepStrictEqual(strip(grd.traceShift), strip(nat.traceShift), 'Shift+ArrowRight trajectories must match native 100%');
  assert.strictEqual(nat.splitCount, 0, 'native never splits grapheme clusters');
  assert.strictEqual(grd.splitCount, 0, 'guard never splits grapheme clusters');
  assert.deepStrictEqual(grd.spa, { sameRef: true, flagStillPresent: true, stillInEditor: true, sameEndPosition: true }, 'guard survives SPA history.pushState');
  console.log(`[equivalence] steps compared: right=${grd.traceRight.length}, left=${grd.traceLeft.length}, shiftRight=${grd.traceShift.length} (0 diffs, 0 grapheme splits); SPA check PASS`);
}
