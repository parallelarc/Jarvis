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
        constructor(url) { this.page = new URL(url).searchParams.get("page"); clients.push(this); queueMicrotask(() => this.onopen()); }
        send(raw) { this.sent.push(raw); }
        close() { this.readyState = 3; this.onclose(); }
        frame(f) { this.onmessage({data:JSON.stringify(f)}); }
      };
    });
    await page.goto('https://lens.invalid/test/');
    // Reproduce the glasses' scroll-inflated window dimensions, including a transient system overlay.
    const bounds = await page.evaluate(() => {
      const rect = () => {
        const {x,y,width,height} = document.getElementById('lens').getBoundingClientRect();
        return [x,y,width,height].map(Math.round);
      };
      const viewport = window.visualViewport;
      for (const dimension of ['innerWidth','innerHeight']) {
        Object.defineProperty(window,dimension,{value:750,configurable:true});
      }
      dispatchEvent(new Event('resize'));
      const full = rect();
      Object.defineProperty(viewport,'height',{value:540,configurable:true});
      viewport.dispatchEvent(new Event('resize'));
      const reduced = rect();
      Object.defineProperty(viewport,'offsetTop',{value:60,configurable:true});
      viewport.dispatchEvent(new Event('scroll'));
      const shifted = rect();
      delete viewport.height;
      delete viewport.offsetTop;
      viewport.dispatchEvent(new Event('resize'));
      const restored = rect();
      const descriptor = Object.getOwnPropertyDescriptor(window,'visualViewport');
      Object.defineProperty(window,'visualViewport',{value:null,configurable:true});
      dispatchEvent(new Event('focus'));
      const fallback = rect();
      Object.defineProperty(window,'visualViewport',descriptor);
      return [full,reduced,shifted,restored,fallback];
    });
    assert.deepEqual(bounds,[[0,0,600,600],[30,0,540,540],[30,60,540,540],[0,0,600,600],[0,0,600,600]]);
    const render = async frame => {
      await page.evaluate(f => clients.at(-1).frame(f), frame);
      await page.waitForFunction(r => clients.at(-1).sent.includes('draw:' + r), frame.revision, {timeout:2000});
      if (frame.mode === 'calibrate' || frame.mode === 'image') {
        const box = await page.locator('#picture').boundingBox();
        assert.equal(box.width, Math.min(page.viewportSize().width,page.viewportSize().height));
        assert.equal(box.height, box.width);
      } else {
        assert.equal(await page.locator('#title').textContent(),['ask','choice'].includes(frame.mode) ? 'Jarvis 提问' : 'Jarvis');
      }
      const outside = await page.evaluate(() => {
        const {clientWidth:innerWidth,clientHeight:innerHeight} = document.documentElement;
        const scale = Math.min(innerWidth,innerHeight)/600;
        const selectors = ['#lens','.lens-id','#detail','.orb','#phase','#caption','#body','#foot','#pager','#track','#picture','#picker','.selected'];
        return selectors.filter(selector => {
          if (!document.querySelector(selector)) return false;
          const r = document.querySelector(selector).getBoundingClientRect();
          const half = (['#lens','.orb','#picture'].includes(selector) ? 300 : 264)*scale + .5;
          return r.width && (r.left < innerWidth/2-half || r.right > innerWidth/2+half ||
            r.top < innerHeight/2-half || r.bottom > innerHeight/2+half);
        });
      });
      assert.deepEqual(outside,[],frame.mode);
    };
    const draw = async (text, revision, {mode='speak', index=0, count=2} = {}) => {
      await render({text, revision, mode, index, count});
      const metrics = await page.evaluate(() => {
        const {clientWidth:innerWidth,clientHeight:innerHeight} = document.documentElement;
        const el = document.getElementById('body');
        const range = document.createRange();
        range.selectNodeContents(el);
        const rects = [...range.getClientRects()].filter(r => r.width);
        const rect = id => document.getElementById(id).getBoundingClientRect();
        const head = rect('detail'), bar = rect('foot'), status = rect('status'), track = rect('track');
        const scale = Math.min(innerWidth,innerHeight) / 600;
        const top = innerHeight/2 - 300*scale, left = innerWidth/2 - 300*scale;
        return {text:el.textContent, lines:rects.length,
          margin:(Math.min(...rects.flatMap(r => [r.left, innerWidth-r.right]))-left)/scale,
          action:document.getElementById('action').innerText,
          inBand:head.top <= top + 60*scale && head.bottom < rects[0].top &&
            rects.at(-1).bottom < bar.top && status.height > 0 &&
            status.left >= innerWidth*.12 && status.right <= innerWidth*.88 &&
            bar.bottom >= top + 540*scale && (!track.height || bar.bottom < track.top),
          fits:el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.parentElement.clientHeight};
      });
      assert.equal(metrics.action, {stream:'正在生成',speak:'正在播报',follow:'可直接追问',read:'阅读中',ask:'正在听，请直接回答'}[mode]);
      assert.ok(metrics.inBand,mode + ' ' + revision);
      return metrics;
    };
    let revision = 0;
    const content = async (visual,text='附图与文字') => {
      await render({mode:'read',revision:++revision,text,index:0,count:4,visual:{version:1,...visual}});
      const fits = await page.locator('#visual').evaluate(el => !el.hidden &&
        el.scrollWidth <= el.clientWidth && el.scrollHeight <= el.clientHeight);
      assert.equal(fits, ['card','bar','line','figure'].includes(visual.type) && visual.version !== 2);
    };
    await content({type:'text',spans:[[0,4,'heading'],[5,6,'marker'],[7,9,'strong']]},'出行建议\n- 午后出发');
    assert.equal(await page.locator('.ink-heading').textContent(),'出行建议');
    assert.equal(await page.locator('.ink-marker').textContent(),'•');
    assert.equal(await page.locator('.ink-strong').textContent(),'午后');
    const rows = [{label:'杭州',value:'-2°C',fraction:0},{label:'上海',value:'+1°C',fraction:.6},
      {label:'苏州',value:'+3°C',fraction:1}];
    await content({type:'bar',kind:'对比',title:'比昨日气温',rows,zero:.4});
    const bars = await page.locator('#visual i').evaluateAll(els => els.map(e=>[e.style.left,e.style.width]));
    assert.deepEqual(bars,[['0%','40%'],['40%','20%'],['40%','60%']]);
    await content({type:'line',kind:'趋势',title:'今日气温',rows});
    assert.equal(await page.locator('#visual circle').count(),3);
    assert.equal(await page.locator('#visual footer').innerText().then(t=>t.includes('低 -2°C') && t.includes('高 +3°C')),true);
    await content({type:'card',kind:'天气',title:'<em>今天</em>',rows});
    assert.equal(await page.locator('#visual strong').textContent(),'<em>今天</em>');
    assert.equal(await page.locator('#visual em').count(),0);
    await content({type:'figure',src:'https://example.org/a.jpg',caption:'步道'});
    assert.equal(await page.locator('#visual img').getAttribute('src'),null);
    const src = await page.evaluate(() => {
      const c = document.createElement('canvas'), ctx=c.getContext('2d');
      c.width=528; c.height=290;
      const sky=ctx.createLinearGradient(0,0,0,210);
      sky.addColorStop(0,'#36648d'); sky.addColorStop(1,'#ffbb88');
      ctx.fillStyle=sky; ctx.fillRect(0,0,528,210);
      ctx.fillStyle='#ffe5ae'; ctx.beginPath(); ctx.arc(365,137,42,0,Math.PI*2); ctx.fill();
      ctx.fillStyle='#1d4655'; ctx.beginPath(); ctx.moveTo(0,140); ctx.lineTo(102,96);
      ctx.lineTo(330,196); ctx.lineTo(528,125); ctx.lineTo(528,207); ctx.lineTo(0,207); ctx.fill();
      ctx.fillStyle='#388699'; ctx.fillRect(0,207,528,83);
      return c.toDataURL('image/jpeg');
    });
    await content({type:'figure',src,caption:'沿湖步道 · 向西看日落'});
    assert.ok(await page.locator('#visual img').isVisible());
    assert.equal(await page.locator('#visual p').innerText(),'沿湖步道 · 向西看日落');
    await content({type:'card',version:2},'原始文字');
    assert.equal(await page.locator('#body').innerText(),'原始文字');
    assert.equal(await page.locator('#visual img').count(),0);
    for (const [width,height] of [[600,600],[480,600],[720,480]]) {
      await page.setViewportSize({width,height});
      for (const [mode,text] of [['home',''],['start',''],['listen','00:05'],['think','Jarvis 正在重试 · 123 秒']]) {
        await render({mode,text,revision:++revision,count:0,index:0});
        const stack = await page.evaluate(() => {
          const [head,orb,phase,caption] = ['.lens-head','.orb','#phase','#caption'].map(s => document.querySelector(s).getBoundingClientRect());
          return head.height > 0 && head.bottom <= orb.top && orb.height > 0 &&
            orb.bottom <= phase.top + .5 && phase.height > 0 && (!caption.height || phase.bottom <= caption.top);
        });
        assert.ok(stack,mode);
        assert.match(await page.locator('#detail').innerText(),/^\d{2}:\d{2}$/);
      }
      const picture = 'data:image/svg+xml,' + encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" width="900" height="600"><circle r="90"/></svg>');
      await render({mode:'calibrate',picture,revision:++revision});
      await render({mode:'image',picture,revision:++revision});
      assert.equal(await page.locator('#picture').evaluate(el => getComputedStyle(el).objectFit),'contain');
      await render({mode:'calibrate',picture,revision:++revision});
      await render({mode:'guide-home',text:'',revision:++revision});
      assert.equal(await page.locator('#lens.guide .orb').isVisible(),true);
      await render({mode:'guide-read',text:Array(7).fill('字'.repeat(15)).join('\n'),revision:++revision});
      assert.equal(await page.locator('#lens.guide #foot').isVisible(),true);
      await render({mode:'notice',text:'设备已连接',revision:++revision});
      assert.equal(await page.locator('#lens.guide').count(),0);
      for (const n of [1,2,6,7]) {
        const text = Array(n).fill('左' + '中'.repeat(13) + '右').join('\n');
        const metrics = await draw(text, ++revision);
        assert.equal(metrics.text,text);
        assert.equal(metrics.lines,n);
        assert.ok(metrics.margin >= 35 && metrics.margin < 52);
        assert.ok(metrics.fits);
      }
      assert.ok((await draw(Array(6).fill('W'.repeat(30)).join('\n'), ++revision)).fits);
      // Keep the page number near the center even on a wide viewport.
      for (const [mode,index,count] of [['stream',0,2],['speak',1,2],['follow',1,3],['read',2,3],['read',11,12]]) {
        const text = Array(6).fill('左' + '中'.repeat(13) + '右').join('\n');
        const metrics = await draw(text, ++revision, {mode,index,count});
        assert.ok(metrics.fits);
        assert.equal(metrics.lines,6);
        const layout = await page.evaluate(() => {
          const innerWidth = document.documentElement.clientWidth;
          const number = document.getElementById('detail');
          const body = document.getElementById('body');
          const head = number.getBoundingClientRect();
          return {
            page:number.innerText, size:getComputedStyle(number).fontSize, bodySize:getComputedStyle(body).fontSize,
            centered:head.left >= innerWidth/4 && head.right <= innerWidth*3/4,
          };
        });
        assert.deepEqual(layout,{page:(index+1)+' / '+count,size:'30px',bodySize:'34px',centered:true});
      }
      const single = await draw(Array(7).fill('单页').join('\n'), ++revision, {count:1});
      assert.ok(single.fits);
      assert.equal(await page.locator('#body').evaluate(el => getComputedStyle(el).fontSize),'34px');
      assert.match(await page.locator('#detail').innerText(),/^\d{2}:\d{2}$/);
      await draw('请选择', ++revision, {mode:'ask', count:0});
    }
    await draw('第一页', ++revision);
    await page.keyboard.press('ArrowRight');
    assert.ok(await page.evaluate(r => clients[0].sent.includes('next:' + r),revision));
    await page.evaluate(() => {
      clients[0].frame({text:'旧',mode:'read',revision:100,count:2,index:1});
      dispatchEvent(new Event('pagehide'));
      dispatchEvent(new Event('pageshow'));
      clients[0].frame({text:'过期',mode:'read',revision:101,count:2,index:1});
    });
    assert.equal((await draw('当前',102,{mode:'read',index:1})).text,'当前');
    assert.equal(await page.locator('#detail').innerText(),'2 / 2');
    const ids = await page.evaluate(() => clients.map(c => c.page));
    assert.match(ids[0], /^[a-f0-9]{32}$/);
    assert.equal(ids[1], ids[0]);
    assert.deepEqual(await page.evaluate(() => clients[1].sent.filter(s => !s.startsWith('ping:'))),['ready','draw:102']);
    await page.evaluate(() => {
      clients[1].frame({mode:'think',text:'',revision:103});
      const start = Date.now();
      Date.now = () => start + 5000;
    });
    await page.waitForFunction(() => document.getElementById('caption').textContent.includes('5 秒'), null, {timeout:2000});
    assert.equal(await page.locator('#caption').innerText(),'等待 Jarvis 回复 · 5 秒');
    await page.evaluate(() => dispatchEvent(new Event('focus')));
    assert.equal(await page.evaluate(() => clients.length),3);
    assert.equal((await draw('介绍 Codex',104)).text,'介绍 Codex');
    const inputs = () => page.evaluate(() => clients.at(-1).sent.filter(s => /^(next|prev|interrupt):/.test(s)));
    for (const [mode,revision,key] of [['start',105,'Escape'],['listen',106,'Backspace'],['think',107,'Escape'],
      ['ask',108,'Escape'],['follow',109,'Escape'],['stream',110,'Escape']]) {
      await render({mode,revision,text:'',index:0,count:0});
      await page.keyboard.press(key);
      assert.equal((await inputs()).at(-1),'interrupt:' + revision);
    }
    await draw('单页',111,{count:1});
    await page.keyboard.press('Enter');
    await draw('最后一页',112,{count:3,index:2});
    await page.mouse.dblclick(300,300);
    await draw('停在原页',113,{mode:'read',count:3,index:1});
    await page.mouse.click(300,300);
    assert.deepEqual(await inputs(),Array.from({length:8},(_,i) => 'interrupt:' + (105+i)));
    await page.waitForTimeout(410);
    await page.mouse.click(300,300);
    assert.equal((await inputs()).at(-1),'next:113');
    await render({mode:'home',revision:114,text:'',index:0,count:0});
    await page.keyboard.press('Escape');
    assert.equal((await inputs()).length,9);
    // The actual Display Back gesture traverses browser history without a key event.
    await page.waitForFunction(() => !history.state?.jarvisVoice);
    for (const [mode,revision] of [['listen',115],['think',117],['speak',119]]) {
      await render({mode,revision,text:'现在',index:0,count:1});
      await render({mode,revision:revision+1,text:'更新',index:0,count:1});
      assert.equal(await page.evaluate(() => history.state?.jarvisVoice),true);
      await page.evaluate(() => history.back());
      await page.waitForFunction(r => clients.at(-1).sent.includes('interrupt:' + r), revision+1,{timeout:1500});
      assert.equal(await page.evaluate(() => history.state),null);
    }
    await draw('朗读',121,{count:1});
    await draw('播完',122,{mode:'read',count:1});
    await page.waitForFunction(() => !history.state?.jarvisVoice);
    assert.equal((await inputs()).length,12);
    await page.evaluate(() => {
      clients.at(-1).frame({mode:'listen',text:'00:01',revision:123});
      document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}));
    });
    await page.waitForFunction(() => clients.at(-1).sent.includes('interrupt:123'),null,{timeout:1500});
    assert.deepEqual(await page.evaluate(() => clients.at(-1).sent.filter(s => s.endsWith(':123') && !s.startsWith('ping:'))),
      ['draw:123','interrupt:123']);
    await page.evaluate(() => {
      clients.at(-1).frame({mode:'listen',text:'00:02',revision:124});
      document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}));
      dispatchEvent(new Event('pagehide'));
      dispatchEvent(new Event('pageshow'));
    });
    await draw('新回答',125,{count:1});
    assert.deepEqual(await inputs(),[]);
    const prompt = {mode:'choice',text:'你想看哪份报告？',options:['今天','本周，按天汇总','上周'],index:0,count:3};
    const choices = () => page.evaluate(() => clients.at(-1).sent.filter(s => /^(select|next|prev|interrupt):/.test(s)));
    await page.waitForTimeout(410);
    await render({...prompt,revision:126});
    assert.equal(await page.locator('#question').innerText(),prompt.text);
    assert.equal(await page.locator('.selected').textContent(),'1今天');
    await page.mouse.move(410,250);
    await page.mouse.down();
    await page.mouse.move(180,250);
    await page.mouse.up();
    await page.keyboard.press('Enter'); // old highlight in flight
    assert.deepEqual(await choices(),['next:126']);
    await render({...prompt,revision:127,index:1});
    assert.equal(await page.locator('.selected').textContent(),'2本周，按天汇总');
    await page.mouse.dblclick(280,260);
    await page.keyboard.press('Enter');
    assert.deepEqual(await choices(),['next:126','select:127']);
    await page.waitForTimeout(250);
    await render({...prompt,revision:128,index:2});
    await page.keyboard.press('ArrowLeft');
    await render({...prompt,revision:129,index:1});
    await page.keyboard.press('Escape');
    await page.keyboard.press('Enter');
    assert.deepEqual((await choices()).slice(2),['prev:128','interrupt:129']);
    const long = '包括工作日和周末的所有记录，按周汇总。'.repeat(3);
    for (const [i,[width,height]] of [[600,600],[480,600],[720,480]].entries()) {
      await page.setViewportSize({width,height});
      await render({...prompt,revision:130+i,options:[...prompt.options,long,'其他'],count:5,index:3});
      assert.equal(await page.locator('.selected').textContent(),'4'+long);
      assert.equal(await page.locator('#detail').innerText(),'4 / 5');
      assert.ok(await page.evaluate(() => {
        const box = document.querySelector('#picker'), foot = document.querySelector('#foot').getBoundingClientRect();
        return box.scrollHeight <= box.clientHeight && box.getBoundingClientRect().bottom <= foot.top;
      }));
    }
    await page.waitForTimeout(410); // let the previous Back gesture's double-tap guard expire
    await render({...prompt,revision:133,options:['长'.repeat(800)],count:1});
    await page.keyboard.press('Enter');
    assert.equal((await choices()).at(-1),'interrupt:129');
    await render({mode:'listen',revision:134,text:'00:01',count:0,index:0});
    assert.equal(await page.locator('#picker').isVisible(),false);
    await render({...prompt,revision:135,gestureOnly:true});
    assert.equal(await page.locator('#action').innerText(),'左右滑动切换 · 单击确认');
    assert.equal(await page.locator('#wave').isVisible(),false);
    await page.keyboard.press('Enter');
    assert.equal((await choices()).at(-1),'select:135');
    assert.deepEqual(errors,[]);
  } finally {
    await browser.close();
  }
});

test('wake sound is local, single-use and cannot start after the page hides', async () => {
  const {chromium} = createRequire(import.meta.url)(process.env.PLAYWRIGHT_CORE || 'playwright-core');
  const browser = await chromium.launch({executablePath:process.env.CHROMIUM_PATH, args:['--mute-audio']});
  try {
    const page = await browser.newPage({viewport:{width:600,height:600}, reducedMotion:'reduce'});
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    await page.route('**/*', route => route.fulfill({contentType:'text/html',body:html}));
    await page.addInitScript(() => {
      window.sent = [];
      window.WebSocket = class {
        static OPEN = 1;
        readyState = 1;
        constructor(url) {
          window.client = this;
          window.audio = new URL(url).searchParams.get('wakeAudio');
          queueMicrotask(() => this.onopen());
        }
        send(msg) { sent.push(msg); }
        close() { this.readyState = 3; this.onclose(); }
        wake(revision, wake=true) {
          this.onmessage({data:JSON.stringify({mode:'start',revision,wake,text:'',index:0,count:0})});
        }
      };
      window.closedAudio = 0;
      const osc = OscillatorNode.prototype;
      const start = osc.start, stop = osc.stop;
      osc.start = function(t) { this.began = t; return start.call(this, t); };
      osc.stop = function(t) { window.durationMs = Math.round((t - this.began) * 1000); return stop.call(this, t); };
      window.blockedAudio = class {
        state = 'suspended';
        resume() { return new Promise(resolve => { window.releaseAudio = resolve; }); }
        async close() { closedAudio++; }
      };
      if (location.pathname === '/blocked') window.AudioContext = blockedAudio;
      if (location.pathname === '/missing') window.AudioContext = window.webkitAudioContext = undefined;
    });
    const reports = () => page.evaluate(() => sent.filter(s => s.startsWith('wakeAudio:')));
    await page.goto('https://lens.invalid/test');
    assert.equal(await page.evaluate(() => audio),'web');
    await page.evaluate(() => { client.wake(1,false); client.wake(2); client.wake(2); });
    await page.waitForFunction(() => sent.includes('wakeAudio:ended'), null, {timeout:3000});
    assert.deepEqual(await reports(),['wakeAudio:running','wakeAudio:ended']);
    assert.equal(await page.evaluate(() => durationMs),360);
    await page.goto('https://lens.invalid/blocked');
    await page.evaluate(() => client.wake(3));
    await page.waitForFunction(() => sent.includes('wakeAudio:blocked'));
    await page.evaluate(() => { releaseAudio(); client.wake(4); dispatchEvent(new Event('pagehide')); releaseAudio(); });
    assert.deepEqual(await reports(),['wakeAudio:blocked']);
    assert.equal(await page.evaluate(() => closedAudio),2);
    await page.goto('https://lens.invalid/missing');
    assert.equal(await page.evaluate(() => audio),'missing');
    await page.evaluate(() => client.wake(5));
    await page.waitForFunction(() => sent.includes('draw:5'));
    assert.deepEqual(await reports(),[]);
    assert.deepEqual(errors,[]);
  } finally {
    await browser.close();
  }
});
