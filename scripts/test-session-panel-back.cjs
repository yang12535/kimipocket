/** Run after npm ci in upstream-compat/tests. All page requests are fulfilled offline. */
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require(process.env.PLAYWRIGHT_CORE || '../upstream-compat/tests/node_modules/playwright-core');

const source = fs.readFileSync(path.join(__dirname, '../android/app/src/main/java/com/kimbox/MainActivity.kt'), 'utf8');
const script = source.match(/const val CLOSE_WEB_OVERLAY_JS = """([\s\S]*?)"""/)[1];

async function check(browser, origin) {
  const page = await browser.newPage({ viewport: { width: 393, height: 852 }, isMobile: true, hasTouch: true });
  await page.route('**/*', route => route.fulfill({ contentType: 'text/html', body: `
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <button class="mch-back">会话列表</button>
    <aside class="global-preview mobile open" aria-hidden="false">
      <div class="pt-shell">
        <div class="panel-tab-bar">
          <button class="ptb-back"><span>返回</span></button>
          <div class="ptb-tabs" role="tablist"><button class="ptb-close">关闭标签</button></div>
          <div class="ptb-tail"></div>
        </div>
      </div>
    </aside>
    <script>
      history.pushState({}, '', '/session/test');
      window.clicks = [];
      document.addEventListener('click', e => {
        const button = e.target.closest('button');
        if (!button) return;
        clicks.push(button.className);
        if (button.matches('.ptb-back, .ptb-hide')) document.querySelector('aside').classList.remove('open');
      });
    </script>` }));
  await page.goto(origin);
  const probe = () => page.evaluate(script);
  const aside = page.locator('aside');
  await page.evaluate(() => {
    const menu = document.createElement('div');
    menu.setAttribute('role', 'menu');
    menu.textContent = '菜单';
    menu.onkeydown = e => { if (e.key === 'Escape') menu.remove(); };
    document.body.append(menu);
  });
  assert.match(await probe(), /\[menu\]/);
  assert.deepEqual(await page.evaluate(() => clicks), []);
  assert.equal(await probe(), 'session-panel');
  assert.equal(page.url(), origin + '/session/test');
  assert.equal(await probe(), ''); // Let Android use history on the next press.
  await aside.evaluate(el => el.classList.add('open'));
  for (const attr of ['inert', 'aria-hidden', 'hidden']) {
    await aside.evaluate((el, name) => el.setAttribute(name, 'true'), attr);
    assert.equal(await probe(), '', attr);
    await aside.evaluate((el, name) => el.removeAttribute(name), attr);
  }
  await aside.evaluate(el => { el.style.transform = 'translateX(120vw)'; });
  assert.equal(await probe(), '');
  await aside.evaluate(el => { el.style.transform = ''; el.classList.remove('mobile'); });
  assert.equal(await probe(), '');
  await aside.evaluate(el => { el.classList.add('mobile'); el.querySelector('.ptb-back').remove(); });
  assert.equal(await probe(), ''); // Never click chat back or the tab close button.
  await page.locator('.ptb-tail').evaluate(el => { el.innerHTML = '<button class="ptb-hide">Hide</button>'; });
  assert.equal(await probe(), 'session-panel');
  assert.deepEqual(await page.evaluate(() => clicks), ['ptb-back', 'ptb-hide']);
  await page.goBack();
  assert.equal(page.url(), origin + '/');
  await page.goForward();
  assert.equal(await probe(), '');
  await page.close();
  console.log('PASS', origin);
}

(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' });
  try {
    for (const origin of ['http://127.0.0.1:17234', 'https://code-rc.kimi.com', 'https://code-rc.kimi.ai']) {
      await check(browser, origin);
    }
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
