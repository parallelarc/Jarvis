import {createRequire} from 'node:module';
import {test} from 'node:test';
import assert from 'node:assert/strict';

test('the bilingual offline simulator retains the active scene, page, choices and history',async () => {
  const {chromium} = createRequire(import.meta.url)(process.env.PLAYWRIGHT_CORE || 'playwright-core');
  const browser = await chromium.launch({executablePath:process.env.CHROMIUM_PATH});
  const errors = [];
  try {
    const page = await browser.newPage({locale:'zh-CN',reducedMotion:'reduce',viewport:{width:1280,height:860}});
    page.on('pageerror', e => errors.push(e.message));
    page.on('request', r => { if (r.url().startsWith('http')) errors.push('Unexpected network request'); });
    await page.goto(new URL('index.html',import.meta.url).href);
    const click = id => page.locator('#'+id).click({timeout:2500});
    const title = () => page.locator('#surface h2').textContent({timeout:1500});
    const check = async () => {
      const issues = await page.evaluate(() => {
        const bad = [];
        if (document.documentElement.scrollWidth > innerWidth) bad.push('viewport');
        for (const node of document.querySelectorAll('.lines div,.copy h2,.readout,#scenes,.controls,.topbar')) {
          if (node.scrollWidth > node.clientWidth+1) bad.push(node.innerText);
        }
        const body = document.querySelector('.copy');
        const foot = document.querySelector('.lens-foot');
        if (body && foot && body.getBoundingClientRect().bottom > foot.getBoundingClientRect().top) {
          bad.push('overlap: '+body.innerText);
        }
        return bad;
      });
      assert.deepEqual(issues,[]);
    };
    assert.equal(await title(),'有什么可以帮你？');
    await page.keyboard.press('2');
    await click('next');
    assert.equal(await title(),'构建提速');
    await click('language');
    assert.equal(await title(),'Faster builds');
    assert.equal(await page.locator('.right-info').textContent(),'2 / 4');
    assert.equal(await page.locator('#sound').getAttribute('aria-pressed'),'false');
    await click('help');
    assert.equal(await page.locator('#keys-title').textContent(),'Keyboard shortcuts');
    await click('closeHelp');
    for (const width of [1280,950,740,390,320]) {
      await page.setViewportSize({width,height:810});
      await check();
    }
    await page.setViewportSize({width:1280,height:860});
    for (const [i,count] of [1,4,2,2,2,1].entries()) {
      await page.keyboard.press(String(i+1));
      if (!i) for (let j=0;j<3;j++) await click('enter');
      for (let j=0;j<count;j++) {
        if (j) await click('next');
        await check();
        assert.doesNotMatch(await page.locator('#desk').innerText(),/\p{Script=Han}/u);
      }
    }
    await click('next');
    await click('language');
    assert.match(await page.locator('.choice.selected').innerText(),/草稿/);
    await click('language');
    assert.match(await page.locator('.choice.selected').innerText(),/Save draft/);
    await click('enter');
    await click('enter');
    assert.equal(await title(),'Save draft selected');
    await click('history');
    await click('language');
    assert.match(await page.locator('.history-item.selected').innerText(),/草稿/);
    await click('enter');
    assert.equal(await title(),'已选择存为草稿');
    await click('language');
    assert.equal(await title(),'Save draft selected');
    // Changing labels must not restart a running timeline or read a sample aloud twice.
    await page.keyboard.press('2');
    const progress=()=>page.locator('.timeline div').evaluate(b=>parseFloat(b.style.transform.slice(7)));
    await page.waitForFunction(()=>parseFloat(document.querySelector('.timeline div')?.style.transform.slice(7))>0.05);
    const before=await progress();
    await click('language');
    await page.waitForFunction(()=>document.querySelector('.timeline div')?.style.transform,{},{timeout:1200});
    assert.ok(await progress()>=before);
    await page.evaluate(()=>{
      window.spoken=[];
      speechSynthesis.getVoices=()=>['en-US','zh-CN'].map(lang=>({localService:true,lang}));
      speechSynthesis.speak=u=>spoken.push(u.lang);
      speechSynthesis.cancel=()=>spoken.push('cancel');
      window.SpeechSynthesisUtterance=class {};
    });
    await click('sound');
    await click('language');
    assert.deepEqual(await page.evaluate(()=>spoken),['zh-CN','cancel']);
    assert.equal(await page.locator('.right-info').textContent(),'1 / 4');
    assert.equal(await page.locator('.timeline').count(),0);
    assert.deepEqual(errors,[]);
  } finally { await browser.close(); }
});
