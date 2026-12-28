import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';
import {test} from 'node:test';
import assert from 'node:assert/strict';

const js = readFileSync(new URL('./assets/lens.html', import.meta.url), 'utf8')
    .split('<script>')[1].split('</script>')[0];

function openPage() {
  let now = 0, next = 0;
  const timers = new Map(), listeners = new Map(), connections = [], elements = new Map();
  function later(fn, delay) {
    timers.set(++next, {at:now + delay, fn});
    return next;
  }
  function advance(ms) {
    const until = now + ms;
    while (true) {
      const due = [...timers.entries()].filter(([, t]) => t.at <= until)
          .sort((a, b) => a[1].at - b[1].at)[0];
      if (!due) break;
      timers.delete(due[0]);
      now = due[1].at;
      due[1].fn();
    }
    now = until;
  }
  const on = (name, fn) => listeners.set(name, fn);
  const emit = (name, data={}) => listeners.get(name)?.(data);
  const document = {
    hidden:false, addEventListener:on, querySelectorAll:() => [],
    getElementById(id) {return this.querySelector("#"+id);},
    querySelector(selector) {
      if (!elements.has(selector)) elements.set(selector, {
        dataset:{}, textContent:'', replaceChildren(item) { this.child = item; }
      });
      return elements.get(selector);
    }
  };
  class WebSocket {
    static OPEN = 1;
    readyState = 1;
    sent = [];
    constructor() { connections.push(this); }
    send(raw) { this.sent.push(JSON.parse(raw)); }
    close() {
      if (this.readyState === 3) return;
      this.readyState = 3;
      this.onclose?.({code:1006});
    }
    async receive(state) {
      this.onmessage({data:JSON.stringify(state)});
      await Promise.resolve();
      advance(40);
    }
  }
  runInNewContext(js, {
    WebSocket, URL, document, addEventListener:on, setTimeout:later,
    clearTimeout:id => timers.delete(id), requestAnimationFrame:fn => later(fn,16),
    Image:class {decode() {}}, innerWidth:600, innerHeight:600,
    performance:{now:() => now}, location:new URL('https://example.invalid/lab/test/')
  });
  return {
    advance, connections, emit, info:elements.get('main').dataset, hint:elements.get('#hint'),
    visible(show) {document.hidden = !show;emit('visibilitychange');}
  };
}

const card = revision => ({type:'state', revision, session:'test', card:0, image:'AA==', title:'test'});

test('A key press with an outstanding update cannot be sent twice', async () => {
  const page = openPage();
  const [ws] = page.connections;
  await ws.receive(card(1));
  const next = () => page.emit('keydown', {key:'Enter', preventDefault() {}});
  next();
  next();
  assert.deepEqual(ws.sent.map(m => m.type), ['drawn','step']);
  page.advance(12001);
  assert.deepEqual(ws.sent.map(m => m.type), ['drawn','step','sync']);
});

test('Leaving cancels reconnect and prevents a late frame from being acknowledged', async () => {
  const page = openPage();
  const [first] = page.connections;
  first.close();
  page.emit('pagehide');
  page.emit('online');
  page.advance(30000);
  assert.equal(page.connections.length, 1);
  await first.receive(card(1));
  assert.equal(first.sent.length, 0);
  page.emit('pageshow');
  const fresh = page.connections[1];
  await fresh.receive(card(2));
  assert.equal(fresh.sent.at(-1).revision, 2);
});

test('A tunnel reset keeps the frame, invalidates stale keys and binds input to the new revision', async () => {
  const page = openPage();
  const [first] = page.connections;
  await first.receive(card(1));
  first.close();
  page.advance(149);
  assert.equal(page.connections.length, 1);
  page.advance(1);
  const resumed = page.connections[1];
  assert.ok(resumed);
  const next = () => page.emit('keydown', {key:'ArrowRight', preventDefault() {}});
  next();
  await first.receive(card(99));
  page.advance(600);
  assert.equal(page.info.revision, 1);
  assert.equal(resumed.sent.length, 0);
  await resumed.receive(card(2));
  page.advance(2500);
  assert.equal(page.info.revision, 2);
  next();
  assert.deepEqual(resumed.sent.map(m => [m.type,m.revision]), [['drawn',2],['step',2]]);
});

test('Failed attempts back off and cannot extend how long a stale frame is shown', async () => {
  const page = openPage();
  await page.connections[0].receive(card(1));
  page.connections[0].close();
  page.advance(200);
  page.connections[1].close();
  page.advance(499);
  assert.equal(page.connections.length, 2);
  page.advance(1);
  assert.equal(page.connections.length, 3);
  page.advance(1299);
  assert.equal(page.info.revision, 1);
  page.advance(1);
  assert.match(page.hint.textContent, /暂停翻页/);
  page.advance(9999);
  assert.equal(page.info.revision, 1);
  page.advance(1);
  assert.equal(page.info.revision, undefined);
  assert.equal(page.info.phase, 'disconnected');
  await page.connections[2].receive(card(3));
  assert.equal(page.info.revision, 3);
});

test('A long stall keeps the last image readable and online cancels backoff', async () => {
  const page = openPage();
  await page.connections[0].receive(card(1));
  page.connections[0].close();
  page.advance(150);
  for (const delay of [500,1000,2000,4000]) {
    page.connections.at(-1).close();
    page.advance(delay);
  }
  page.connections.at(-1).close();
  page.advance(1500);
  assert.match(page.hint.textContent, /暂停翻页/);
  assert.equal(page.info.revision, 1);
  const count = page.connections.length;
  page.emit('online');
  page.emit('online');
  assert.equal(page.connections.length, count + 1);
  await page.connections.at(-1).receive(card(2));
  page.advance(9000);
  assert.equal(page.connections.length, count + 1);
  assert.equal(page.info.revision, 2);
  assert.doesNotMatch(page.hint.textContent, /暂停翻页/);
});

test('Explicit offline and page hide override transient recovery', async () => {
  for (const action of ['offline','pagehide']) {
    const page = openPage();
    await page.connections[0].receive(card(1));
    page.connections[0].close();
    page.advance(150);
    if (action === 'offline') await page.connections[1].receive({type:'offline'});
    else page.emit('pagehide');
    page.advance(30000);
    assert.equal(page.info.card, undefined);
    assert.equal(page.info.phase, action === 'offline' ? 'offline' : 'hidden');
    assert.equal(page.connections.length, 2);
  }
});

test('Resize resync keeps the visible card until replacement, then stops expiry', async () => {
  const page = openPage();
  const [ws] = page.connections;
  await ws.receive(card(1));
  page.emit('resize');
  page.advance(150);
  assert.equal(ws.sent.at(-1).type, 'sync');
  assert.equal(page.info.revision, 1);
  await ws.receive(card(2));
  page.advance(2500);
  assert.equal(page.info.revision, 2);
  assert.equal(ws.sent.at(-1).revision, 2);
});
