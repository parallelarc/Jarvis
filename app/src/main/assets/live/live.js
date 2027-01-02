(() => {
  'use strict';
  const node = id => document.getElementById(id);
  const show = (id, visible) => { node(id).hidden = !visible; };
  const label = (id, value) => { node(id).textContent = value; };
  const clock = () => {
    const t = new Date();
    return String(t.getHours()).padStart(2,'0') + ':' + String(t.getMinutes()).padStart(2,'0');
  };
  const words = {
    zh:{
      phases:{home:'有什么可以帮你？', start:'正在唤醒', listen:'正在听', think:'思考中'},
      actions:{read:'阅读中', speak:'正在播报', stream:'正在生成', follow:'可直接追问', ask:'正在听，请直接回答'},
      connecting:'正在连接', reconnecting:'正在重新连接', stalled:'仍未连接 · 查看手机', question:'Jarvis 提问',
      invite:'说出唤醒词，开始对话', waiting:'等待 Jarvis 回复', seconds:' 秒',
      change:'左右滑动切换', tap:'单击确认', answer:'可直接说', pages:'左右翻页',
      long:'选项较长，请直接说出答案', more:'正在听 · 可滑动查看其他选项',
      loading:'正在加载图片…', unavailable:'图片暂不可用', low:'低', high:'高', kinds:{},
    },
    en:{
      phases:{home:'How can I help?', start:'Waking up', listen:'Listening', think:'Thinking'},
      actions:{read:'Reading', speak:'Speaking', stream:'Writing', follow:'Ask a follow-up', ask:'Listening for your answer'},
      connecting:'Connecting', reconnecting:'Reconnecting', stalled:'Still offline · Check phone', question:'Jarvis asks',
      invite:'Say your wake word to start', waiting:'Waiting for Jarvis', seconds:'s',
      change:'Swipe', tap:'Tap to confirm', answer:'Or speak', pages:'Swipe for more',
      long:'Please say your answer', more:'Listening · Swipe for options',
      loading:'Loading image…', unavailable:'Image unavailable', low:'Low', high:'High',
      kinds:{天气:'Weather', 日程:'Schedule', 价格:'Price', 指标:'Metrics', 趋势:'Trend', 对比:'Comparison'},
    },
  };
  let copy = document.documentElement.lang === 'en' ? words.en : words.zh;
  const panelKind = kind => Object.prototype.hasOwnProperty.call(copy.kinds,kind) ? copy.kinds[kind] : kind;
  label('phase',copy.connecting);
  label('signal',copy.reconnecting);
  let frame, painted, stopArt, socket, retry, heartbeat, deadline, hint, escalation, suspended = true;
  // Match LinkNotice.kt. Socket retries, heartbeats and label changes do not reset this interval.
  const reconnectHintMs = 1800, checkPhoneMs = 12000;
  let pageLink = 'clear', hostLink = 'clear';
  function updateSignal() {
    const stalled = pageLink === 'stalled' || hostLink === 'stalled';
    const visible = stalled || pageLink === 'retry' || hostLink === 'retry';
    label('signal',stalled ? copy.stalled : copy.reconnecting);
    node('lens').classList.toggle('link-lost',visible);
    show('signal',visible);
  }
  function pageLost() {
    if (hint != null) return;
    hint = setTimeout(() => { pageLink = 'retry'; updateSignal(); },reconnectHintMs);
    escalation = setTimeout(() => { pageLink = 'stalled'; updateSignal(); },checkPhoneMs);
  }
  function clearPageLoss() {
    clearTimeout(hint);
    clearTimeout(escalation);
    hint = escalation = null;
    pageLink = 'clear';
    updateSignal();
  }
  let lastInput = -Infinity, x0 = null, gap = 250;
  let lastInterrupt = -Infinity, interruptedRevision = null, interruptOnPaint = null;
  const activeModes = new Set(['start','listen','ask','choice','follow','think','stream','speak']);
  let selectedRevision = null, movingRevision = null, swipeClick = false, choiceFits = false;
  let releasingBack = false;
  // Display dispatches Back as history.back(). Keep one entry for a live interaction, never one per tick.
  function syncBack() {
    if (releasingBack || suspended || document.hidden || !frame) return;
    if (activeModes.has(frame.mode)) {
      if (!history.state?.jarvisVoice) history.pushState({jarvisVoice:true},'');
    } else if (history.state?.jarvisVoice) {
      releasingBack = true;
      history.back();
    }
  }
  addEventListener('popstate',e => {
    if (releasingBack) {
      releasingBack = false;
      syncBack();
    } else if (!e.state?.jarvisVoice) {
      interrupt();
    }
  });
  let lastContact = 0, waitingSince = 0;
  function fitChoices() {
    const box = node('picker'), {options,index} = frame;
    const list = node('options');
    label('question',frame.text);
    // Keep the active option and its explanation together. The counter stays absolute when the list scrolls.
    const start = Math.max(0, Math.min(index-1, options.length-3));
    list.replaceChildren();
    for (let i=start; i<Math.min(start+3,options.length); i++) {
      const row = document.createElement('div'), number = document.createElement('span'), value = document.createElement('span');
      row.className = i === index ? 'choice selected' : 'choice';
      row.setAttribute('role','option');
      row.setAttribute('aria-selected',String(i === index));
      number.className = 'ordinal';
      number.textContent = i+1;
      value.textContent = options[i];
      row.append(number,value);
      list.append(row);
    }
    const fits = () => box.scrollHeight <= box.clientHeight && box.scrollWidth <= box.clientWidth;
    for (const min of [24,18]) {
      if (min === 18) list.querySelectorAll('.choice:not(.selected)').forEach(el => el.remove());
      for (let size=30; size>=min; size-=2) {
        box.style.fontSize = size+'px';
        if (fits()) {
          choiceFits = true;
          label('action',[options.length > 1 && copy.change, copy.tap, !frame.gestureOnly && copy.answer].filter(Boolean).join(' · '));
          return;
        }
      }
    }
    // Never confirm a truncated option. The full question was spoken and remains in the reading deck.
    choiceFits = false;
    label('question',copy.long);
    list.replaceChildren();
    box.style.fontSize = '30px';
    label('action',copy.more);
  }
  // The phone provides text ranges and normalized values. Never interpret model output as HTML or a URL.
  function styledText(text, visual) {
    const body = node('body');
    body.textContent = '';
    let cursor = 0;
    for (const [start,end,style] of visual?.type === 'text' ? visual.spans : []) {
      if (start < cursor || end > text.length || start >= end) continue;
      body.append(text.slice(cursor,start));
      const span = document.createElement('span');
      span.className = 'ink-' + style;
      const value = text.slice(start,end);
      span.textContent = style === 'marker' && /^[-*+]$/.test(value) ? '•' : value;
      body.append(span);
      cursor = end;
    }
    body.append(text.slice(cursor));
  }
  function fitVisual() {
    const box = node('visual');
    if (box.hidden || !box.clientWidth) return;
    for (let px = 32; px >= 22; px -= 2) {
      box.style.fontSize = px + 'px';
      if (box.scrollHeight <= box.clientHeight && box.scrollWidth <= box.clientWidth) return;
    }
    // A large font or a long value must never clip a number. The native page carries the text fallback.
    show('visual',false);
    show('answer',true);
    label('body',frame.text);
    fitBody();
  }
  function plot(v, box) {
    const graph = document.createElementNS('http://www.w3.org/2000/svg','svg');
    graph.setAttribute('viewBox','0 0 528 148');
    graph.setAttribute('aria-hidden','true');
    const add = (tag, props) => {
      const el = document.createElementNS(graph.namespaceURI,tag);
      for (const [key,value] of Object.entries(props)) el.setAttribute(key,value);
      graph.append(el);
    };
    const step = 502 / (v.rows.length - 1);
    const points = v.rows.map((row,i) => [13 + i*step,134 - 120*row.fraction]);
    for (const line of [14,74,134]) add('path',{d:'M13 '+line+'h502',stroke:'#233747','stroke-width':2});
    add('polyline',{points:points.join(' '),fill:'none',stroke:'var(--cyan)','stroke-width':5,'stroke-linejoin':'round'});
    points.forEach(([cx,cy],i) => add('circle',{cx,cy,r:i===points.length-1?8:4,fill:i===points.length-1?'#fff':'var(--cyan)'}));
    box.append(graph);
  }
  function displayVisual(f, v, report) {
    const box = node('visual');
    show('answer',false);
    show('visual',true);
    const item = (parent,tag,content) => {
      const el = document.createElement(tag);
      if (content) el.textContent = content;
      parent.append(el);
      return el;
    };
    if (v.type === 'figure') {
      const status = item(box,'small',v.loading ? copy.loading : copy.unavailable);
      const image = item(box,'img');
      image.hidden = true;
      item(box,'p',v.caption);
      if (/^data:image\/jpeg;base64,[a-z0-9+/=]+$/i.test(v.src || '')) {
        status.textContent = copy.loading;
        status.dataset.loading = '1';
        image.onload = image.onerror = e => {
          if (frame !== f) return;
          status.hidden = e.type === 'load';
          image.hidden = !status.hidden;
          delete status.dataset.loading;
          if (!status.hidden) status.textContent = copy.unavailable;
          fitVisual();
          report();
        };
        image.src = v.src;
        return;
      }
    } else {
      const header = item(box,'header');
      item(header,'small',panelKind(v.kind));
      item(header,'strong',v.title);
      if (v.type === 'card' || v.type === 'bar') {
        for (const row of v.rows) {
          const field = item(box,'div');
          item(field,'span',row.label);
          item(field,'b',row.value);
          if (v.type === 'bar') {
            const track = item(box,'aside');
            const bar = item(track,'i');
            bar.style.left = Math.min(v.zero,row.fraction)*100+'%';
            bar.style.width = Math.abs(v.zero-row.fraction)*100+'%';
            item(track,'em').style.left = v.zero*100+'%';
          }
        }
      } else {
        const last = v.rows[v.rows.length-1];
        const readout = item(box,'div');
        item(readout,'span',v.rows[0].label + ' — ' + last.label);
        item(readout,'b',last.value);
        plot(v,box);
        const axis = item(box,'footer');
        const lo = v.rows.reduce((a,b) => a.fraction <= b.fraction ? a : b);
        const hi = v.rows.reduce((a,b) => a.fraction >= b.fraction ? a : b);
        item(axis,'span',copy.low + ' ' + lo.value).dataset.value = lo.value;
        item(axis,'span',copy.high + ' ' + hi.value).dataset.value = hi.value;
      }
    }
    fitVisual();
    report();
  }
  function fitBody() {
    if (!node('visual').hidden) return fitVisual();
    if (frame?.mode === 'choice') return fitChoices();
    const box = node('answer'), lines = node('body');
    if (!box.clientWidth || !box.clientHeight) return;
    // Keep the phone's explicit line breaks. Check actual glyph metrics, including fallback fonts.
    lines.style.fontSize = '';
    lines.style.whiteSpace = '';
    lines.style.lineHeight = '';
    const normal = parseFloat(getComputedStyle(lines).fontSize);
    // Tighten leading on full pages before reducing glyph size. Keep the phone's page breaks.
    const rows = lines.textContent.split('\n').length;
    lines.classList.toggle('single',rows === 1 && lines.scrollWidth <= box.clientWidth);
    if (lines.scrollHeight > box.clientHeight) {
      lines.style.lineHeight = Math.max(1.14, Math.floor(box.clientHeight / rows) / normal);
    }
    const fits = () => lines.scrollWidth <= box.clientWidth && lines.scrollHeight <= box.clientHeight;
    for (let size = normal; !fits() && size > 22;) lines.style.fontSize = --size+'px';
    if (fits()) return;
    // Unpaginated notices and runs of very wide Latin glyphs may need soft breaks.
    lines.style.whiteSpace = 'pre-wrap';
    lines.style.fontSize = '';
    for (let size = normal; !fits() && size > 12;) lines.style.fontSize = --size+'px';
  }
  function resize() {
    // On glasses innerWidth can include the overflowing canvas. Scaling from it magnifies the overflow.
    const viewport = window.visualViewport, root = document.documentElement;
    const width = viewport?.width || root.clientWidth, height = viewport?.height || root.clientHeight;
    if (!width || !height) return;
    const lens = node('lens');
    lens.style.left = ((viewport?.offsetLeft || 0) + width/2) + 'px';
    lens.style.top = ((viewport?.offsetTop || 0) + height/2) + 'px';
    lens.style.transform = 'translate(-50%,-50%) scale(' + Math.min(width,height)/600 + ')';
    fitBody();
  }
  resize();
  addEventListener('resize',resize);
  window.visualViewport?.addEventListener('resize',resize);
  window.visualViewport?.addEventListener('scroll',resize);
  document.fonts?.ready.then(fitBody);
  document.fonts?.addEventListener('loadingdone',fitBody);
  function send(data) {
    if (!suspended && !document.hidden && socket && socket.readyState === WebSocket.OPEN) socket.send(data);
  }
  // A live hardware wake only. A restored page, an ordinary draw or a late resume must stay quiet.
  const AudioEngine = window.AudioContext || window.webkitAudioContext;
  let lastWake = null, stopWake = null;
  function wakeSound(f) {
    if (!AudioEngine || f.mode !== 'start' || !f.wake || f.revision === lastWake) return;
    lastWake = f.revision;
    if (stopWake) stopWake();
    const owner = socket;
    let ctx, timer, closed = false;
    function finish(status) {
      if (closed) return;
      closed = true;
      clearTimeout(timer);
      stopWake = null;
      if (status && owner === socket) send('wakeAudio:' + status);
      if (ctx) ctx.close().catch(() => {});
    }
    stopWake = () => finish();
    try {
      ctx = new AudioEngine();
      timer = setTimeout(() => finish('blocked'), 300);
      const start = () => {
        if (closed) return;
        if (owner !== socket || suspended || document.hidden) return finish();
        if (ctx.state !== 'running') return finish('blocked');
        clearTimeout(timer);
        timer = setTimeout(() => finish('stalled'), 1200);
        const tone = ctx.createOscillator(), gain = ctx.createGain(), t = ctx.currentTime;
        // Give the rise a sustained body and a soft release at the same peak level.
        const end = t + 0.36;
        tone.frequency.setValueAtTime(660, t);
        tone.frequency.exponentialRampToValueAtTime(940, t + 0.22);
        gain.gain.setValueAtTime(0, t);
        gain.gain.linearRampToValueAtTime(0.18, t + 0.028);
        gain.gain.linearRampToValueAtTime(0.14, t + 0.16);
        gain.gain.linearRampToValueAtTime(0.045, t + 0.28);
        gain.gain.linearRampToValueAtTime(0, end);
        tone.connect(gain);
        gain.connect(ctx.destination);
        tone.onended = () => {
          if (closed) return;
          clearTimeout(timer);
          timer = setTimeout(() => finish('ended'), 180);
        };
        tone.start(t);
        tone.stop(end);
        send('wakeAudio:running');
      };
      if (ctx.state === 'running') start();
      else ctx.resume().then(start).catch(() => finish('failed'));
    } catch { finish('failed'); }
  }
  function updateCaption(mode) {
    const elapsed = Math.floor((Date.now()-waitingSince)/1000);
    if (mode === 'think' && elapsed >= 3) {
      label('caption',(frame.text || copy.waiting) + ' · ' + elapsed + copy.seconds);
    } else label('caption',mode === 'home' ? copy.invite : frame.text);
  }
  function updateLabels(mode) {
    label('title',mode === 'ask' || mode === 'choice' ? copy.question : 'Jarvis');
    if (copy.phases[mode]) {
      label('phase',copy.phases[mode]);
      updateCaption(mode);
    } else if (mode === 'choice') fitChoices();
    else {
      label('action',copy.actions[mode] || '');
      if (frame.count > 9) label('pager',copy.pages);
    }
  }
  // Language updates never re-enter draw(): keep the socket, page, timer, image and wake audio intact.
  function localize(state) {
    if (state.locale !== 'zh' && state.locale !== 'en') return;
    document.documentElement.lang = state.locale === 'zh' ? 'zh-CN' : 'en';
    copy = words[state.locale];
    updateSignal();
    if (!frame) return label('phase',copy.connecting);
    const mode = frame.mode.replace(/^guide-/,'');
    if (mode === 'image' || mode === 'calibrate') return;
    if (state.revision === frame.revision && typeof state.text === 'string' &&
        (mode === 'notice' || copy.phases[mode] || (mode === 'choice' && frame.gestureOnly))) {
      frame.text = state.text;
      if (mode === 'notice') label('body',frame.text);
      if (mode === 'choice' && Array.isArray(state.options) && state.options.length === frame.count) {
        frame.options = state.options;
      }
    }
    updateLabels(mode);
    if (mode === 'choice') return;
    const box = node('visual');
    if (box.hidden) return fitBody();
    const v = frame.visual, kind = box.querySelector('small');
    if (v.type === 'figure') {
      kind.textContent = v.loading || kind.dataset.loading ? copy.loading : copy.unavailable;
    } else {
      kind.textContent = panelKind(v.kind);
      box.querySelectorAll('footer span').forEach((el,i) => {
        el.textContent = (i ? copy.high : copy.low) + ' ' + el.dataset.value;
      });
    }
    fitVisual();
  }
  function draw(f) {
    const prev = frame;
    frame = f;
    painted = null;
    syncBack();
    const {text,index,count} = f;
    const guide = f.mode === 'guide-home' || f.mode === 'guide-read';
    const mode = guide ? f.mode.slice(6) : f.mode;
    node('lens').classList.toggle('guide',guide);
    const orb = !!copy.phases[mode];
    if (prev?.mode !== f.mode && stopArt) { stopArt(); stopArt = null; }
    const owner = socket;
    const report = () => requestAnimationFrame(() => requestAnimationFrame(() => {
      if (owner !== socket || frame !== f || suspended || document.hidden) return;
      painted = f;
      send('draw:' + f.revision);
      if (interruptOnPaint === f) interrupt();
      interruptOnPaint = null;
    }));
    show('visual',false);
    node('visual').replaceChildren();
    const img = node('picture');
    if (mode === 'image' || mode === 'calibrate') {
      img.onload = () => {
        if (frame !== f) return;
        show('surface',false);
        show('picture',true);
        report();
      };
      img.src = f.picture;
      return;
    }
    img.onload = null;
    img.removeAttribute('src');
    show('picture',false);
    show('surface',true);
    show('orbPane',orb);
    const choice = mode === 'choice';
    show('answer',!orb && !choice);
    show('picker',choice);
    const reading = !orb && mode !== 'notice';
    show('foot',reading);
    const paged = reading && (count > 1 || choice);
    show('track',paged && !choice);
    node('surface').className = 'screen' + (orb ? mode === 'home' ? ' home' : ' wait' : '');
    if (paged) node('surface').classList.add('paged');
    label('detail',paged ? (index + 1) + ' / ' + count : clock());
    if (orb) {
      if (mode === 'think' && (prev?.mode !== 'think' || prev.turn !== f.turn)) waitingSince = Date.now();
      label('body','');
      if (!stopArt) stopArt = animateOrb(document.querySelector('canvas'),mode,true);
    } else if (choice) {
      label('body','');
      show('wave',!f.gestureOnly);
      node('status').classList.add('live');
      node('pager').replaceChildren();
    } else {
      const v = f.visual?.version === 1 ? f.visual : null;
      styledText(text,v);
      fitBody();
      const live = ['ask','speak','follow'].includes(mode);
      show('wave',live);
      node('status').classList.toggle('live',live);
      const pager = node('pager');
      pager.replaceChildren();
      if (paged) {
        node('track').firstElementChild.style.transform = 'scaleX(' + (index+1)/count + ')';
        if (count <= 9) for (let i = 0; i < count; i++) {
          const dot = document.createElement('i');
          if (i === index) dot.className = 'active';
          pager.appendChild(dot);
        }
      }
    }
    updateLabels(mode);
    if (!choice && reading && f.visual?.version === 1 && ['card','line','bar','figure'].includes(f.visual.type)) {
      return displayVisual(f,f.visual,report);
    }
    report();
  }
  // Never replay commands or queued frames. A new socket always gets the phone's current snapshot.
  function disconnect() {
    if (stopWake) stopWake();
    clearInterval(heartbeat);
    clearTimeout(deadline);
    clearTimeout(retry);
    const old = socket;
    socket = null;
    if (old) old.close();
    painted = null;
    interruptedRevision = null;
    interruptOnPaint = null;
  }
  // Stable across sleep and socket reconnects, forgotten when the document is closed.
  const pageId = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2,'0')).join('');
  function connect() {
    if (suspended || document.hidden) return;
    disconnect();
    const url = new URL('view',location.href);
    url.protocol = 'wss:';
    url.searchParams.set('page',pageId);
    url.searchParams.set('locale','1');
    url.searchParams.set('link','1');
    url.searchParams.set('wakeAudio',AudioEngine ? 'web' : 'missing');
    const ws = socket = new WebSocket(url.href);
    lastContact = Date.now();
    let received = 0;
    const timeout = ms => {
      clearTimeout(deadline);
      deadline = setTimeout(() => { if (ws === socket) lost(); },ms);
    };
    function lost() {
      if (ws !== socket) return;
      disconnect();
      pageLost();
      retry = setTimeout(connect,gap);
      gap = Math.min(3200,gap*2);
    }
    timeout(9000);
    ws.onopen = () => {
      if (socket !== ws) return;
      send('ready');
      heartbeat = setInterval(() => {
        if (socket === ws) send('ping:' + received + ':' + (painted?.revision ?? -1) + ':1');
      },1000);
    };
    ws.onmessage = event => {
      if (socket !== ws || suspended || document.hidden) return;
      lastContact = Date.now();
      timeout(4500);
      if (event.data === 'pong') return;
      if (event.data.startsWith('pong:')) {
        received = Number(event.data.slice(5));
        return;
      }
      const state = JSON.parse(event.data);
      if ('bridge' in state) {
        if (['clear','retry','stalled'].includes(state.bridge)) {
          hostLink = state.bridge;
          updateSignal();
        }
        return;
      }
      if (state.locale) {
        localize(state);
        return;
      }
      gap = 250;
      clearPageLoss();
      if (stopWake && state.mode !== 'start' && state.mode !== 'listen') stopWake();
      wakeSound(state);
      draw(state);
    };
    ws.onclose = lost;
  }
  function step(action) {
    if (!painted || painted.count < 2 || performance.now()-lastInput < 230) return;
    if (painted.mode === 'choice' && (selectedRevision === painted.revision ||
        (action === 'prev' ? painted.index === 0 : painted.index === painted.count-1))) return;
    if (painted.mode === 'choice') movingRevision = painted.revision;
    lastInput = performance.now();
    send(action + ':' + painted.revision);
  }
  function interrupt() {
    if (!activeModes.has(frame?.mode) || suspended || document.hidden || socket?.readyState !== WebSocket.OPEN) return false;
    // A Back traversal may arrive during the two animation frames before the draw receipt.
    if (!painted) {
      interruptOnPaint = frame;
      return true;
    }
    if (interruptedRevision !== painted.revision) {
      interruptedRevision = painted.revision;
      lastInput = lastInterrupt = performance.now();
      send('interrupt:' + painted.revision);
    }
    return true;
  }
  function select() {
    if (frame?.mode === 'speak') return interrupt();
    // A second tap may arrive after the phone has already switched to silent reading.
    if (performance.now()-lastInterrupt < 400) return;
    if (frame?.mode !== 'choice') return step('next');
    if (!painted || !choiceFits || movingRevision === painted.revision ||
        selectedRevision === painted.revision || interruptedRevision === painted.revision) return;
    selectedRevision = painted.revision;
    send('select:' + painted.revision);
  }
  document.addEventListener('keydown', e => {
    if (['Escape','Backspace','BrowserBack','GoBack','Back'].includes(e.key) || e.keyCode === 4) {
      if (activeModes.has(frame?.mode)) {
        e.preventDefault();
        if (!e.repeat) interrupt();
      }
      return;
    }
    if (['Enter','Select',' '].includes(e.key)) {
      e.preventDefault();
      if (!e.repeat) select();
      return;
    }
    const direction = {ArrowRight:'next',ArrowLeft:'prev',ArrowUp:'prev',ArrowDown:'next'}[e.key];
    if (!direction) return;
    e.preventDefault();
    if (!e.repeat) step(direction);
  },true);
  addEventListener('pointerdown',e => { x0 = e.clientX; swipeClick = false; });
  addEventListener('pointercancel',() => { x0 = null; swipeClick = true; });
  addEventListener('pointerup',e => {
    if (x0 !== null && Math.abs(e.clientX-x0) > 50) {
      swipeClick = true;
      step(e.clientX < x0 ? 'next' : 'prev');
    }
    x0 = null;
  });
  addEventListener('click',e => { if (!swipeClick && e.detail < 2) select(); swipeClick = false; });
  addEventListener('dblclick',e => { if (frame?.mode === 'speak' && interrupt()) e.preventDefault(); });
  function pause() {
    if (socket && socket.readyState === WebSocket.OPEN) socket.send('hide');
    suspended = true;
    disconnect();
    hostLink = 'clear';
    clearPageLoss();
    if (stopArt) stopArt();
    stopArt = null;
  }
  function resume() {
    if (document.hidden) return;
    resize();
    // A camera overlay can freeze JS without issuing pagehide or closing the socket.
    if (!suspended && socket && Date.now()-lastContact < 3500) return;
    suspended = false;
    connect();
  }
  addEventListener('pagehide',pause);
  addEventListener('pageshow',resume);
  addEventListener('focus',resume);
  addEventListener('online',resume);
  document.addEventListener('visibilitychange',() => document.hidden ? pause() : resume());
  setInterval(() => {
    if (suspended || document.hidden || frame?.mode !== 'think') return;
    updateCaption('think');
  },1000);
  setInterval(() => { if (!suspended && frame?.mode !== 'choice' && frame?.count <= 1) label('detail',clock()); },10000);
  resume();
})();
