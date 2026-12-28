import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {test} from 'node:test';
import assert from 'node:assert/strict';

const asset = file => readFileSync(new URL('../main/assets/live/' + file, import.meta.url), 'utf8');
const html = asset('index.html')
  .replace('/*LENS_CSS*/', asset('lens.css'))
  .replace('/*ORB_JS*/', asset('orb.js'))
  .replace('/*LIVE_JS*/', asset('live.js'));

test('live lens keeps phone lines, does not acknowledge stale draws and restores only the current page', async () => {
  const {chromium} = createRequire(import.meta.url)(process.env.PLAYWRIGHT_CORE || 'playwright-core');
  const browser = await chromium.launch({executablePath:process.env.CHROMIUM_PATH});
  try {
    const page = await browser.newPage({viewport:{width:600,height:600}, reducedMotion:'reduce'});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.route('**/*', route => route.fulfill({contentType:'text/html',body:html}));
    await page.addInitScript(() => {
      window.clients = [];
      window.WebSocket = class {
        static OPEN = 1;
        readyState = 1;
        sent = [];
        constructor() { clients.push(this); queueMicrotask(() => this.onopen()); }
        send(raw) { this.sent.push(raw); }
        close() { this.readyState = 3; this.onclose(); }
        frame(f) { this.onmessage({data:JSON.stringify(f)}); }
      };
    });
    await page.goto('https://lens.invalid/test/');
    const draw = async (text, revision) => {
      await page.evaluate(f => clients.at(-1).frame(f), {text, revision, mode:'speak', index:0, count:2});
      await page.waitForFunction(r => clients.at(-1).sent.includes('draw:' + r), revision, {timeout:2000});
      return page.evaluate(() => {
        const el = document.getElementById('body');
        const range = document.createRange();
        range.selectNodeContents(el);
        const rects = [...range.getClientRects()].filter(r => r.width);
        return {text:el.textContent, lines:rects.length,
          margin:Math.min(...rects.flatMap(r => [r.left, innerWidth-r.right])),
          fits:el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.parentElement.clientHeight};
      });
    };
    let revision = 0;
    for (const width of [600, 480]) {
      await page.setViewportSize({width,height:600});
      for (const n of [1,2,6,7]) {
        const text = Array(n).fill('左' + '中'.repeat(13) + '右').join('\n');
        const metrics = await draw(text, ++revision);
        assert.equal(metrics.text,text);
        assert.equal(metrics.lines,n);
        assert.ok(metrics.margin >= width * .12);
        assert.ok(metrics.fits);
      }
      assert.ok((await draw(Array(6).fill('W'.repeat(30)).join('\n'), ++revision)).fits);
    }
    await page.keyboard.press('ArrowRight');
    assert.ok(await page.evaluate(r => clients[0].sent.includes('next:' + r),revision));
    await page.evaluate(() => {
      clients[0].frame({text:'旧',mode:'read',revision:50,count:2,index:1});
      dispatchEvent(new Event('pagehide'));
      dispatchEvent(new Event('pageshow'));
      clients[0].frame({text:'过期',mode:'read',revision:51,count:2,index:1});
    });
    assert.equal((await draw('当前',52)).text,'当前');
    assert.deepEqual(await page.evaluate(() => clients[1].sent.filter(s => !s.startsWith('ping:'))),['ready','draw:52']);
    await page.evaluate(() => {
      clients[1].frame({mode:'think',text:'',revision:53});
      const start = Date.now();
      Date.now = () => start + 5000;
    });
    await page.waitForFunction(() => document.getElementById('caption').textContent.includes('5 秒'), null, {timeout:2000});
    await page.evaluate(() => dispatchEvent(new Event('focus')));
    assert.equal(await page.evaluate(() => clients.length),3);
    assert.equal((await draw('恢复',54)).text,'恢复');
    assert.deepEqual(errors,[]);
  } finally {
    await browser.close();
  }
});
