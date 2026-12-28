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
  function resize() {
    node('lens').style.transform = 'translate(-50%,-50%) scale(' + Math.min(innerWidth,innerHeight)/600 + ')';
  }
  resize();
  addEventListener('resize',resize);
  function send(data) {
    if (!suspended && !document.hidden && socket && socket.readyState === WebSocket.OPEN) socket.send(data);
  }
  function draw(f) {
    const prev = frame;
    frame = f;
    painted = null;
    const {mode,text,index,count} = f;
    const orb = !!phases[mode];
    if (prev?.mode !== mode && stopArt) { stopArt(); stopArt = null; }
    const report = () => requestAnimationFrame(() => requestAnimationFrame(() => {
      if (frame !== f || suspended || document.hidden) return;
      painted = f;
      send('draw:' + f.revision);
    }));
    const img = node('picture');
    if (mode === 'image') {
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
    show('foot',!orb && mode !== 'notice');
    show('track',!orb && count > 1);
    node('surface').className = 'screen' + (orb ? mode === 'home' ? ' home' : ' wait' : '');
    label('title',mode === 'ask' ? 'Codex 提问' : orb || mode === 'notice' ? 'Jarvis' : 'Codex');
    label('detail',count > 1 ? (index + 1) + ' / ' + count : clock());
    if (orb) {
      label('phase',phases[mode]);
      label('caption', mode === 'home' ? '说出唤醒词，开始对话' : text);
      label('body','');
      if (!stopArt) stopArt = animateOrb(document.querySelector('canvas'),mode,true);
    } else {
      const lines = node('body');
      lines.className = text.length <= 38 && text.split('\n').length <= 3 ? 'lines compact' : 'lines';
      lines.style.fontSize = '';
      lines.textContent = text;
      // Preserve the phone's page boundaries, including wide Latin glyphs and emoji.
      let size = parseFloat(getComputedStyle(lines).fontSize);
      while (size > 17 && lines.scrollHeight > node('answer').clientHeight) lines.style.fontSize = --size+'px';
      label('action',actions[mode] || '');
      const live = ['ask','speak','follow'].includes(mode);
      show('wave',live);
      node('status').classList.toggle('live',live);
      const pager = node('pager');
      pager.replaceChildren();
      if (count > 1) {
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
  }
  function connect() {
    if (suspended || document.hidden) return;
    disconnect();
    const url = new URL('view',location.href);
    url.protocol = 'wss:';
    const ws = socket = new WebSocket(url.href);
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
      heartbeat = setInterval(() => send('ping:' + received),1000);
    };
    ws.onmessage = event => {
      if (socket !== ws || suspended || document.hidden) return;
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
  document.addEventListener('keydown', e => {
    const direction = {Enter:'next',Select:'next',' ':'next',ArrowRight:'next',ArrowLeft:'prev',ArrowUp:'prev',ArrowDown:'next'}[e.key];
    if (!direction) return;
    e.preventDefault();
    if (!e.repeat) step(direction);
  },true);
  addEventListener('pointerdown',e => { x0 = e.clientX; });
  addEventListener('pointerup',e => {
    if (x0 !== null && Math.abs(e.clientX-x0) > 50) step(e.clientX < x0 ? 'next' : 'prev');
    x0 = null;
  });
  addEventListener('click',() => step('next'));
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
    if (!suspended || document.hidden) return;
    suspended = false;
    connect();
  }
  addEventListener('pagehide',pause);
  addEventListener('pageshow',resume);
  document.addEventListener('visibilitychange',() => document.hidden ? pause() : resume());
  setInterval(() => { if (!suspended && frame?.count <= 1) label('detail',clock()); },10000);
  resume();
})();
