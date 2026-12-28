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
    const draw = async (text, revision, {mode='speak', index=0, count=2} = {}) => {
      await page.evaluate(f => clients.at(-1).frame(f), {text, revision, mode, index, count});
      await page.waitForFunction(r => clients.at(-1).sent.includes('draw:' + r), revision, {timeout:2000});
      const metrics = await page.evaluate(() => {
        const el = document.getElementById('body');
        const range = document.createRange();
        range.selectNodeContents(el);
        const rects = [...range.getClientRects()].filter(r => r.width);
        const rect = id => document.getElementById(id).getBoundingClientRect();
        const head = rect('detail'), bar = rect('foot'), status = rect('status'), track = rect('track');
        const scale = innerWidth / 600, top = (innerHeight - innerWidth) / 2;
        return {text:el.textContent, lines:rects.length,
          margin:Math.min(...rects.flatMap(r => [r.left, innerWidth-r.right])),
          action:document.getElementById('action').innerText,
          inBand:head.top >= top + 147*scale && head.bottom < rects[0].top &&
            rects.at(-1).bottom < bar.top && status.height > 0 &&
            status.left >= innerWidth*.12 && status.right <= innerWidth*.88 &&
            bar.bottom <= top + 453*scale && (!track.height ||
              (bar.bottom < track.top && track.bottom <= top + 453*scale)),
          fits:el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.parentElement.clientHeight};
      });
      assert.equal(metrics.action, {stream:'正在生成',speak:'正在播报',follow:'可直接追问',read:'阅读中',ask:'正在听，请直接回答'}[mode]);
      assert.ok(metrics.inBand,mode + ' ' + revision);
      return metrics;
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
      // The wearer could read seven centered lines but could not see the upper-right corner.
      for (const [mode,index,count] of [['stream',0,2],['speak',1,2],['follow',1,3],['read',2,3],['read',11,12]]) {
        const text = Array(6).fill('左' + '中'.repeat(13) + '右').join('\n');
        const metrics = await draw(text, ++revision, {mode,index,count});
        assert.ok(metrics.fits);
        assert.equal(metrics.lines,6);
        const layout = await page.evaluate(() => {
          const number = document.getElementById('detail');
          const body = document.getElementById('body');
          const head = number.getBoundingClientRect();
          return {
            page:number.innerText, size:getComputedStyle(number).fontSize, bodySize:getComputedStyle(body).fontSize,
            centered:head.left >= innerWidth/4 && head.right <= innerWidth*3/4,
          };
        });
        assert.deepEqual(layout,{page:(index+1)+' / '+count,size:'28px',bodySize:'28px',centered:true});
      }
      const single = await draw(Array(7).fill('单页').join('\n'), ++revision, {count:1});
      assert.ok(single.fits);
      assert.equal(await page.locator('#body').evaluate(el => getComputedStyle(el).fontSize),'28px');
      assert.match(await page.locator('#detail').innerText(),/^\d{2}:\d{2}$/);
      await draw('请选择', ++revision, {mode:'ask', count:0});
    }
    await draw('第一页', ++revision);
    await page.keyboard.press('ArrowRight');
    assert.ok(await page.evaluate(r => clients[0].sent.includes('next:' + r),revision));
    await page.evaluate(() => {
      clients[0].frame({text:'旧',mode:'read',revision:50,count:2,index:1});
      dispatchEvent(new Event('pagehide'));
      dispatchEvent(new Event('pageshow'));
      clients[0].frame({text:'过期',mode:'read',revision:51,count:2,index:1});
    });
    assert.equal((await draw('当前',52,{mode:'read',index:1})).text,'当前');
    assert.equal(await page.locator('#detail').innerText(),'2 / 2');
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
