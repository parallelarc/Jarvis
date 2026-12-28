(() => {
  'use strict';
  const node = id => document.getElementById(id);
  const show = (id, visible) => { node(id).hidden = !visible; };
  const label = (id, value) => { node(id).textContent = value; };
  const clock = () => {
    const t = new Date();
    return String(t.getHours()).padStart(2,'0') + ':' + String(t.getMinutes()).padStart(2,'0');
  };
  const phases = {home:'有什么可以帮你？', start:'正在唤醒', listen:'正在听', think:'思考中'};
  const actions = {read:'阅读中', speak:'正在播报', stream:'正在生成', follow:'可直接追问', ask:'正在听，请直接回答'};
  let frame, painted, stopArt, socket, retry, heartbeat, deadline, hint, suspended = true;
  let lastInput = -Infinity, x0 = null, gap = 250;
  let lastInterrupt = -Infinity, interruptedRevision = null, interruptOnPaint = null;
  const activeModes = new Set(['start','listen','ask','follow','think','stream','speak']);
  let swipeClick = false;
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
  function fitBody() {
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
  function draw(f) {
    const prev = frame;
    frame = f;
    painted = null;
    syncBack();
    const {text,index,count} = f;
    const guide = f.mode === 'guide-home' || f.mode === 'guide-read';
    const mode = guide ? f.mode.slice(6) : f.mode;
    node('lens').classList.toggle('guide',guide);
    const orb = !!phases[mode];
    if (prev?.mode !== f.mode && stopArt) { stopArt(); stopArt = null; }
    const owner = socket;
    const report = () => requestAnimationFrame(() => requestAnimationFrame(() => {
      if (owner !== socket || frame !== f || suspended || document.hidden) return;
      painted = f;
      send('draw:' + f.revision);
      if (interruptOnPaint === f) interrupt();
      interruptOnPaint = null;
    }));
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
    show('answer',!orb);
    const reading = !orb && mode !== 'notice';
    show('foot',reading);
    const paged = reading && count > 1;
    show('track',paged);
    node('surface').className = 'screen' + (orb ? mode === 'home' ? ' home' : ' wait' : '');
    if (paged) node('surface').classList.add('paged');
    label('title',mode === 'ask' ? 'Jarvis 提问' : 'Jarvis');
    label('detail',paged ? (index + 1) + ' / ' + count : clock());
    if (orb) {
      if (mode === 'think' && (prev?.mode !== 'think' || prev.turn !== f.turn)) waitingSince = Date.now();
      label('phase',phases[mode]);
      label('caption', mode === 'home' ? '说出唤醒词，开始对话' : text);
      label('body','');
      if (!stopArt) stopArt = animateOrb(document.querySelector('canvas'),mode,true);
    } else {
      label('body',text);
      fitBody();
      label('action',actions[mode] || '');
      const live = ['ask','speak','follow'].includes(mode);
      show('wave',live);
      node('status').classList.toggle('live',live);
      const pager = node('pager');
      pager.replaceChildren();
      if (paged) {
        node('track').firstElementChild.style.transform = 'scaleX(' + (index+1)/count + ')';
        if (count > 9) label('pager', '左右翻页');
        else for (let i = 0; i < count; i++) {
          const dot = document.createElement('i');
          if (i === index) dot.className = 'active';
          pager.appendChild(dot);
        }
      }
    }
    report();
  }
  // Never replay commands or queued frames. A new socket always gets the phone's current snapshot.
  function disconnect() {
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
  function connect() {
    if (suspended || document.hidden) return;
    disconnect();
    const url = new URL('view',location.href);
    url.protocol = 'wss:';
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
      if (!hint) hint = setTimeout(() => show('signal',true),1800);
      retry = setTimeout(connect,gap);
      gap = Math.min(3200,gap*2);
    }
    timeout(9000);
    ws.onopen = () => {
      if (socket !== ws) return;
      send('ready');
      heartbeat = setInterval(() => {
        if (socket === ws) send('ping:' + received + ':' + (painted?.revision ?? -1));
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
      gap = 250;
      clearTimeout(hint);
      hint = null;
      show('signal',false);
      draw(state);
    };
    ws.onclose = lost;
  }
  function step(action) {
    if (!painted || painted.count < 2 || performance.now()-lastInput < 230) return;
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
    step('next');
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
    clearTimeout(hint);
    hint = null;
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
    const seconds = Math.floor((Date.now()-waitingSince)/1000);
    if (seconds >= 3) label('caption',(frame.text || '等待 Jarvis 回复') + ' · ' + seconds + ' 秒');
  },1000);
  setInterval(() => { if (!suspended && frame?.count <= 1) label('detail',clock()); },10000);
  resume();
})();
