'use strict';
const $ = id => document.getElementById(id);
const paths = {
  voice:'M3 10v4m4-8v12m5-15v18m5-14v10m4-8v6',
  mic:'M9 5a3 3 0 0 1 6 0v7a3 3 0 0 1-6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3',
  book:'M12 5C8 3 5 3 2 4v15c4-1 7-1 10 1 3-2 6-2 10-1V4c-3-1-6-1-10 1v15',
  image:'M6 3h12q3 0 3 3v12q0 3-3 3H6q-3 0-3-3V6q0-3 3-3 M3 17l5-5 4 4 5-6 4 5 M10 8a1.4 1.4 0 1 1-2.8 0A1.4 1.4 0 1 1 10 8',
  chart:'M3 3v16a2 2 0 0 0 2 2h16M7 14l4-5 4 3 6-7',
  code:'M7 7l-5 5 5 5m10-10 5 5-5 5M14 4l-4 16',
  checkBox:'M20 12v6a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6q0-2 2-2h9 M9 11l3 3L21 5',
  check:'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M7.5 12l3 3 6-6',
  speaker:'M3 9h4l5-4v14l-5-4H3z M16 8q4 4 0 8 M19 5q7 7 0 14',
  mute:'M3 9h4l5-4v14l-5-4H3zM16 10l5 5m0-5-5 5',
  keyboard:'M4 5h16q2 0 2 2v10q0 2-2 2H4q-2 0-2-2V7q0-2 2-2 M6 9h.1 M10 9h.1 M14 9h.1 M18 9h.1 M6 12h.1 M10 12h.1 M14 12h.1 M18 12h.1 M8 15.5h8',
  reset:'M3 4v6h6 M3 10a9 9 0 1 1 1 7',
  history:'M3 5v5h5 M3 10a9 9 0 1 1 .5 6M12 7v5l3 2',
  frame:'M8 3H4q-1 0-1 1v4m13-5h4q1 0 1 1v4m0 8v4q0 1-1 1h-4m-8 0H4q-1 0-1-1v-4',
  expand:'M4 9V4h5M4 4l6 6M20 15v5h-5m5 0-6-6M15 4h5v5M4 15v5h5',
  shrink:'M3 8h5V3M16 3v5h5M3 16h5v5m8 0v-5h5',
  left:'M15 5l-7 7 7 7',right:'M9 5l7 7-7 7',
  back:'M9 5l-6 6 6 6M4 11h12a5 5 0 0 1 0 10h-2',
  close:'M6 6l12 12M18 6L6 18',
};
function icon(name,size=20) {
  return '<svg aria-hidden="true" fill="none" stroke="currentColor" viewBox="0 0 24 24" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" width="'+size+'" height="'+size+'"><path d="'+paths[name]+'"/></svg>';
}
document.querySelectorAll('[data-icon]').forEach(i => i.innerHTML=icon(i.dataset.icon));
const timeLabel = () => new Date().toLocaleTimeString(pick('zh-CN','en-US'),{hour:'2-digit',minute:'2-digit',hour12:false});
const reduced = matchMedia('(prefers-reduced-motion: reduce)');
const records = [];
let view = 'home', scene = 0, current = null, page = 0, choice = 0, historyIndex = 0;
let parent = null, historyHome = null;
let clean = false, manual = false, indexMode = false, followUntil = 0, sound = false;
let turn = 0, timeout, tick, stopArt, speech, notification;
const screen = $('surface'), ticker = $('ticker');
const synth = window.speechSynthesis;
const localVoice = () => synth?.getVoices().find(v => v.localService && pick(/^zh[-_](CN|Hans)/i,/^en([-_]|$)/i).test(v.lang));
const activePage = () => current?.pages[page];
const isAnswer = () => view === 'answer' || view === 'read';
const isWaiting = () => ['start','listen','think'].includes(view);
const hasImage = () => isAnswer() && activePage()?.art != null;
const choosing = () => isAnswer() && !!activePage()?.choices && !indexMode;

function notify(text) {
  clearTimeout(notification);
  $('toast').textContent=text;
  $('toast').hidden=false;
  notification=setTimeout(()=>$('toast').hidden=true,2600);
}
function endPresentation() {
  // Invalidate every delayed callback before stopping playback. Reading wins over late events.
  turn++;
  clearTimeout(timeout);
  clearInterval(tick);
  if (speech) {
    speech.onend=speech.onerror=null;
    speech=null;
    synth.cancel();
  }
  if (stopArt) stopArt();
  stopArt=null;
  followUntil=0;
  ticker.replaceChildren();
}
function later(ms, callback) {
  const key=turn;
  clearTimeout(timeout);
  timeout=setTimeout(()=>{if (turn===key) callback();},ms);
}
function header(title,detail='',glyph='voice') {
  return '<div class="lens-head"><div class="lens-id">'+icon(glyph,27)+title+'</div><div class="right-info">'+detail+'</div></div>';
}
const bars='<span class="echo"><i></i><i></i><i></i><i></i></span>';
function footer(label,right='',live=false) {
  return '<div class="lens-foot"><span class="status-line'+(live?' live':'')+'">'+label+'</span>'+right+'</div>';
}
function dots(count,i) {
  return '<span class="pager">'+ Array.from({length:count},(_,j)=>'<i class="'+(i===j?'active':'')+'"></i>').join('')+'</span>';
}
function renderOrb() {
  const home=view==='home';
  const title={home:pick('有什么可以帮你？','How can I help?'),start:pick('正在唤醒','Waking up'),listen:pick('正在听','Listening'),think:pick('思考中','Thinking')}[view];
  const sub=home?pick('说「<b>Hi Jarvis</b>」唤醒','Say <b>Hi Jarvis</b> to start'):view==='think'?current.question:'';
  screen.innerHTML='<div class="screen '+(home?'home':'wait')+'">'+
    header('Jarvis','<time>'+timeLabel()+'</time>')+
    '<canvas class="orb" aria-hidden="true" width="600" height="400"></canvas><div class="invite"><h2>'+title+
    '</h2><p id="transcript">'+sub+'</p></div></div>';
  stopArt=animateOrb(screen.querySelector('canvas'),view);
  $('announce').textContent=title;
  controls();
}
function home() {
  endPresentation();
  view='home'; current=parent=historyHome=null;
  manual=clean=indexMode=false; page=choice=0;
  renderOrb();
}
function savePosition() {
  return {scene,current,page,choice,parent,indexMode};
}
function restorePosition(snapshot) {
  if (!snapshot?.current) return home();
  endPresentation();
  ({scene,current,page,choice,parent,indexMode}=snapshot);
  view='read'; manual=true; clean=false;
  renderAnswer();
}
function begin(story, withWake, previous=null) {
  endPresentation();
  current=story; parent=previous; page=choice=0; manual=clean=indexMode=false;
  if (withWake) {
    view='start'; renderOrb(); later(310,listen);
  } else listen();
}
function listen() {
  endPresentation();
  view='listen'; renderOrb();
  const start=performance.now();
  const duration=Math.max(970,Math.min(current.question.length*105,2100));
  $('transcript').className='pulse';
  const fill=()=>{$('transcript').textContent=current.question.slice(0,Math.ceil((performance.now()-start)/duration*current.question.length));};
  fill();
  tick=setInterval(fill,65);
  later(duration+330,think);
}
function think() {
  endPresentation(); view='think'; renderOrb();
  later(850,showResult);
}
function showResult() {
  const result=current;
  if (result.end) {
    home(); scene=0; controls(); return;
  }
  if (scene===5 && !result.pages[0].choices) parent=null;
  const item=Object.assign(Object.create(result),{scene,at:timeLabel()});
  records.unshift(item); current=item;
  openPage(0,false);
}
function chooseScene(i) {
  if (!stories[i]) return;
  historyHome=parent=null;
  clean=indexMode=false; choice=0;
  scene=i;
  if (!i) begin(stories[0],true);
  else {
    // Scene shortcuts jump straight to the requested lens content.
    current=stories[i];
    showResult();
  }
}
function nextSpeech() {
  if (view==='home') return stories[scene];
  if (isWaiting()) return current;
  if (choosing()) return decision(choice,true);
  if (view==='answer' && current.interruption) return current.interruption;
  return activePage()?.follow || {question:pick('可以了，退下吧。','That’s all, thanks.'),end:true};
}
function speak() {
  if (isWaiting()) return thinkOrSkip();
  if (view==='history') return enter();
  const story=nextSpeech(), snapshot=isAnswer()?savePosition():null;
  const wake=view==='home'||(view==='read' && !followUntil);
  begin(story,wake,snapshot);
}
function thinkOrSkip() {
  if (view==='start') listen();
  else if(view==='listen') think();
  else if(view==='think') { endPresentation(); showResult(); }
}

function mmss(s) {return Math.floor(s/60)+':'+String(s%60).padStart(2,'0');}
function chart() {
  const positions=times.map((s,i)=>[26+i*76,29+(240-s)*3.1]);
  const d=positions.map(([x,y],i)=>(i?'L':'M')+x+' '+y).join(' ');
  const labels=positions.map(([x,y],i)=>
    '<circle cx="'+x+'" cy="'+y+'" r="5.5" fill="#68ebff" stroke="#042130" stroke-width="2"/>'+
    '<text x="'+x+'" y="'+(y-14)+'" fill="#e2f7ff">'+mmss(times[i])+'</text>'+
    '<text x="'+x+'" y="226" fill="#98acbd">'+day(i)+'</text>').join('');
  return '<div class="readout"><strong>'+pick('3 分 12 秒','3m 12s')+'</strong><span>'+pick('比周一快 20%','20% faster than Monday')+'</span></div>'+
    '<svg class="graph" aria-label="'+pick('构建耗时折线图','Build time by day')+'" width="512" height="242" viewBox="0 0 512 242" text-anchor="middle">'+
    '<defs><linearGradient id="fill" x1="0" x2="0" y1="0" y2="1"><stop stop-color="#1bc8ff" stop-opacity=".34"/><stop offset="1" stop-color="#1bc8ff" stop-opacity=".02"/></linearGradient></defs>'+
    '<path d="M26 46h456M26 97h456M26 148h456M26 199h456" stroke="#344353" stroke-dasharray="3 6"/>'+
    '<path d="'+d+'L482 199H26Z" fill="url(#fill)"/><path d="'+d+'" stroke="#48dfff" fill="none" stroke-width="4" stroke-linejoin="round"/>'+labels+'</svg>';
}
function table() {
  return '<table><thead><tr>'+pick('<th>日期</th><th>耗时</th><th>较前一天</th>','<th>Day</th><th>Time</th><th>Change</th>')+'</tr></thead><tbody>'+
    times.map((t,i)=>{
      const delta=t-times[i-1];
      return '<tr><td>'+day(i)+'</td><td>'+mmss(t)+'</td><td class="'+(!i?'':delta<0?'down':'up')+'">'+
        (!i?'—':(delta<0?'−':'+')+Math.abs(delta)+pick(' 秒','s'))+'</td></tr>';
    }).join('')+'</tbody></table>';
}
function codeBlock(after) {
  const lines=['<b>const</b> n = pages.length;',
    '<b>for</b> (<b>let</b> i = 0; i <mark>'+(after?'&lt;':'&lt;=')+'</mark> n; i++) {',
    '  <strong>render</strong>(pages[i]);','}'];
  return '<div class="code '+(after?'fixed':'')+'">'+lines.map((l,i)=>'<div><span>'+(i+1)+'</span><em>'+l+'</em></div>').join('')+
    '</div><p class="explain">'+(after?pick('去掉等号，保留有效下标。<br>这只是建议，文件尚未修改。','Stop at the last valid index.<br>No files have been edited.'):pick('最后一次循环会读到不存在的页。<br>问题在第 2 行的比较条件。','The last page doesn’t exist.<br>Check the condition on line 2.'))+'</p>';
}
function content(p) {
  if (p.chart) return chart();
  if (p.table) return table();
  if (p.code) return codeBlock(p.code==='after');
  if (p.choices) {
    return '<div class="target">'+p.lines[0]+'</div><div class="choices">'+p.choices.map((t,i)=>
      '<button class="choice '+(!indexMode&&choice===i?'selected':'')+'" data-choice="'+i+'" '+(indexMode?'disabled':'')+'><span class="ordinal">'+(i+1)+'</span>'+t+
      (i===choice&&!indexMode?icon('right',26):'')+'</button>').join('')+'</div>';
  }
  return '<div class="lines">'+p.lines.map(l=>'<div>'+l+'</div>').join('')+'</div>';
}
function renderAnswer() {
  const p=activePage(), count=current.pages.length, album=hasImage();
  const title=indexMode?pick('对话回看','History'):p.label||(p.choices?pick('等待确认','Confirm action'):album?pick('封面方案','Covers'):p.code?pick('代码审查','Code review'):p.table||p.chart?pick('本周趋势','This week'):'Jarvis');
  const info=count>1?(page+1)+' / '+count:(p.choices?pick('模拟操作','Demo only'):current.at);
  const top=header(title,info,indexMode?'history':album?'image':p.choices?'checkBox':'voice');
  const body='<div class="copy"><h2>'+(p.positive?icon('check',36):'')+p.heading+'</h2>'+content(p)+'</div>';
  if (album) {
    screen.innerHTML='<div class="screen poster '+(clean?'clean':'')+'">'+
      '<canvas width="600" height="600" role="img" aria-label="'+p.heading+'"></canvas>'+(clean?'':top)+'</div>';
    paintCover(screen.querySelector('canvas'),p.art);
  } else {
    screen.innerHTML='<div class="screen '+(scene===5&&!p.choices?'receipt':'')+'">'+top+body+'</div>';
  }
  renderStatus();
  $('announce').textContent=p.heading+' '+p.lines.join(pick('',' '));
  controls();
}
function renderStatus() {
  const p=activePage(), count=current.pages.length, album=hasImage();
  const dotsHtml=count>1?dots(count,page):'';
  if (album) ticker.innerHTML=clean?'':footer('<b class="caption">'+p.heading+'</b>',dotsHtml);
  else {
    const playing=view==='answer';
    const status=indexMode?pick('回看中','Reviewing'):playing?bars+(sound?pick('正在朗读','Reading aloud'):pick('模拟朗读','Simulated speech')):choosing()?pick('请选择','Choose an option'):manual?pick('手动阅读','Manual reading'):
      followUntil?bars+pick('可以追问','Ask a follow-up'):pick('待机','Ready');
    ticker.innerHTML=footer(status,dotsHtml,playing||!!followUntil)+
      (playing?'<div class="timeline"><div></div></div>':'');
  }
}
function openPage(i,byHand) {
  endPresentation(); page=i; manual=byHand;
  view=byHand?'read':'answer';
  renderAnswer();
  if (!byHand) narrate();
}
function finishPage() {
  endPresentation();
  if (!hasImage() && page+1<current.pages.length) return openPage(page+1,false);
  view='read';
  followUntil=Date.now()+(choosing()?16000:8000);
  screen.querySelectorAll('.lines div').forEach(row=>row.className='');
  renderStatus();
  controls();
  later(followUntil-Date.now(),()=>{
    followUntil=0;
    renderStatus();
    controls();
  });
}
function narrate() {
  const p=activePage(), key=turn;
  const script=()=>p.narration||p.heading+pick('。','. ')+p.lines.join(pick('',' ')).replace(/([，。！？])。/g,'$1');
  const words=script();
  const ms=Math.max(4600,words.length*pick(180,69));
  const rows=()=>screen.querySelectorAll('.lines div');
  const start=performance.now();
  let spokenOffset;
  function progress() {
    const part=Math.min((performance.now()-start)/ms,1);
    // The sample text may have been re-rendered in the other language during playback.
    const bar=ticker.querySelector('.timeline div');
    if (bar) bar.style.transform='scaleX('+part+')';
    const position=(spokenOffset ?? Math.floor(part*script().length))-p.heading.length-pick(1,2);
    let offset=0;
    rows().forEach((r,i)=>{
      const length=p.lines[i].length;
      if (offset<=position) r.className=position<offset+length?'now':'';
      offset+=length+pick(0,1);
    });
  }
  if (!reduced.matches) rows().forEach((r,i)=>{
    r.className='future revealing';
    r.style.animationDelay=(.1+i*.16)+'s';
  });
  progress();
  tick=setInterval(progress,75);
  if (!sound) return later(ms,finishPage);
  const voice=localVoice();
  function failed() {
    if(key!==turn) return;
    endPresentation(); sound=false; soundButton(); view='read'; manual=true; renderAnswer();
    notify(pick('本机朗读不可用，已停在当前页','Narration is unavailable. Staying on this page.'));
  }
  if(!voice) return failed();
  const utterance=new SpeechSynthesisUtterance(words);
  speech=utterance;
  utterance.voice=voice;
  utterance.lang=voice.lang;
  utterance.onboundary=e=>{
    if (turn===key && e.name==='word' && e.charIndex>0) spokenOffset=e.charIndex;
  };
  utterance.onend=()=>{if (turn===key) {speech=null;finishPage();}};
  utterance.onerror=failed;
  later(ms*3+5000,failed);
  try { synth.speak(utterance); } catch { failed(); }
}

function historyView() {
  const first=Math.floor(historyIndex/5)*5;
  const pages=Math.ceil(records.length/5);
  const list=records.slice(first,first+5).map((item,i)=>{
    const selected=historyIndex===first+i;
    return '<button data-record="'+(first+i)+'" class="history-item '+(selected?'selected':'')+'">'+
      icon(stories[item.scene].icon,24)+'<span>'+item.question+'</span><small>'+item.at+'</small></button>';
  }).join('');
  screen.innerHTML='<div class="screen history">'+header(pick('对话回看','History'),pick(records.length+' 条',String(records.length)),'history')+
    (list?'<div class="copy history-list">'+list+'</div>':'<div class="history-empty">'+icon('history',52)+
      pick('<h2>还没有对话</h2><p>模拟一次说话后，就能在这里回看。</p>','<h2>No history yet</h2><p>Try a scenario to see it here.</p>')+'</div>')+'</div>';
  ticker.innerHTML=footer(list?pick('选择一条回答','Select an answer'):pick('返回待机','Back to start'),pages>1?dots(pages,first/5):'');
  controls();
}
function historyToggle() {
  if (view==='history') return restorePosition(historyHome);
  historyHome=isAnswer()?savePosition():parent;
  endPresentation(); view='history'; historyIndex=0;
  historyView();
}
function recall(i) {
  if (!records.length) return historyToggle();
  endPresentation(); current=records[i]; scene=current.scene;
  clean=false; parent=null; choice=0; indexMode=true;
  openPage(0,true);
}
function range() {
  if(view==='history') return [historyIndex,records.length];
  if (choosing()) return [choice,activePage().choices.length];
  if (isAnswer()) return [page,current.pages.length];
  return [0,0];
}
function step(dir) {
  const [i,n]=range(), next=i+dir;
  if(next<0 || next>=n) return;
  if(view==='history') {historyIndex=next;return historyView();}
  if(choosing()) {choice=next;return openPage(page,true);}
  openPage(next,true);
}
function confirmChoice(i) {
  current=decision(i,false);
  choice=page=0; parent=null;
  think();
}
function enter() {
  if (view==='history') return recall(historyIndex);
  if (view==='home') return speak();
  if (isWaiting()) return thinkOrSkip();
  if (choosing()) return confirmChoice(choice);
  if (hasImage()) {
    clean=!clean;
    return openPage(page,true);
  }
  if (page+1<current.pages.length) return step(1);
  if (indexMode) return back();
  speak();
}
function back() {
  if ($('keys').open) return $('keys').close();
  if (view==='history') return historyToggle();
  if (clean) {clean=false; return openPage(page,true);}
  if (indexMode) {
    endPresentation(); view='history'; historyView(); return;
  }
  if (parent) return restorePosition(parent);
  if (view==='home' && document.body.classList.contains('focus')) return focusView();
  scene=0;
  home();
}
function reset() {
  records.length=0; scene=0; sound=false; soundButton(); home();
  notify(pick('已重置本次模拟','Demo reset'));
}

function refreshCopy() {
  document.documentElement.lang=pick('zh-CN','en');
  document.querySelectorAll('[data-en]').forEach(el=>{
    const text=el.lastChild;
    el.dataset.zh ??= text.textContent;
    text.textContent=pick(el.dataset.zh,el.dataset.en);
  });
  for (const name of ['title','aria-label']) {
    document.querySelectorAll('[data-en-'+name+']').forEach(el=>{
      const source='data-zh-'+name;
      if (!el.hasAttribute(source)) el.setAttribute(source,el.getAttribute(name));
      el.setAttribute(name,pick(el.getAttribute(source),el.getAttribute('data-en-'+name)));
    });
  }
  const language=$('language');
  language.textContent=pick('English','简体中文');
  language.lang=pick('en','zh-CN');
  language.setAttribute('aria-label',pick('Switch to English','切换到简体中文'));
  $('scenes').innerHTML=stories.map((s,i)=>
  '<button class="scene" data-id="'+i+'" aria-keyshortcuts="'+(i+1)+'">'+icon(s.icon,24)+
  '<span><b>'+s.title+'</b><small>'+s.subtitle+'</small></span><kbd>'+(i+1)+'</kbd></button>').join('');
}
function switchLanguage() {
  english=!english;
  $('toast').hidden=true;
  refreshCopy();
  if (sound && !localVoice()) sound=false;
  soundButton();
  if (view==='history') return historyView();
  // A local voice cannot change language mid-utterance. Stop on the same page instead of speaking again.
  if (speech) return openPage(page,true);
  if (isAnswer()) return renderAnswer();
  if (stopArt) stopArt();
  renderOrb();
}
function controls() {
  const [i,n]=range();
  $('prev').disabled=i<=0;
  $('next').disabled=i+1>=n;
  $('back').disabled=view==='home'&&!document.body.classList.contains('focus');
  $('enter').textContent=view==='home'?pick('唤醒','Wake'):isWaiting()?pick('跳过','Skip'):view==='history'?(records.length?pick('查看','View'):pick('返回','Back')):choosing()?pick('确认','Confirm'):
    hasImage()?clean?pick('还原','Restore'):pick('全图','Full view'):i+1<n?pick('下页','Next'):indexMode?pick('返回','Back'):nextSpeech().end?pick('结束','End'):view==='answer'?pick('插话','Interrupt'):pick('追问','Follow up');
  for(const b of $('scenes').children) b.setAttribute('aria-current',String(view!=='history'&&Number(b.dataset.id)===scene));
  const history=view==='history', waiting=isWaiting();
  $('cueLabel').textContent=history?pick('当前选择','Selected'):waiting?pick('模拟台词','Try saying'):view==='home'?pick('模拟台词','Try saying'):choosing()?pick('模拟语音选择','Voice selection'):
    nextSpeech().end?pick('结束交谈','End conversation'):view==='answer'?pick('模拟插话','Interrupt'):pick('模拟追问','Follow up');
  $('cue').textContent=history?(records[historyIndex]?.question||pick('还没有模拟对话','No conversations yet')):nextSpeech().question;
  $('speakLabel').textContent=history?(records.length?pick('查看回答','View answer'):pick('返回待机','Back to start')):waiting?pick('跳过动画','Skip animation'):
    view==='home'?pick('模拟说话','Simulate voice'):choosing()?pick('模拟回答','Answer'):nextSpeech().end?pick('模拟告别','End conversation'):view==='answer'?pick('打断并说话','Interrupt and ask'):pick('模拟追问','Follow up');
  $('speak').querySelector('i').innerHTML=icon(history?'history':waiting?'right':'mic',21);
  $('soundStatus').textContent=history?'':waiting?({start:pick('唤醒中','Waking up'),listen:pick('模拟收音','Listening'),think:pick('模拟思考','Thinking')})[view]:
    manual?pick('手动阅读','Manual reading'):followUntil?pick('免唤醒','Mic ready'):view==='answer'?(sound?pick('Mac 朗读','Local voice'):pick('静音跟读','Silent')):pick('不使用麦克风','Mic off');
  $('lens').dataset.state=view;
}
function soundButton() {
  $('sound').setAttribute('aria-pressed',String(sound));
  $('sound').innerHTML=icon(sound?'speaker':'mute',18)+ '<span>'+pick('本机朗读','Read aloud')+'</span><span class="switch" aria-hidden="true"></span>';
}
function toggleSound() {
  if (!sound&&!localVoice()) return notify(pick('未找到本机中文音色，仍使用静音模拟','No local English voice available. Staying silent.'));
  sound=!sound; soundButton();
  if (view==='answer') {
    if (sound) openPage(page,false);
    else openPage(page,true);
  } else if (view==='read'&&sound&&!manual&&!indexMode) {
    openPage(page,false);
  } else {
    notify(sound?pick('将在下次模拟时使用本机中文音色','The next demo will use a local English voice.'):pick('已关闭本机朗读','Narration off'));
  }
}
function scale() {
  const factor=document.querySelector('.optics').getBoundingClientRect().width/600;
  $('lens').style.transform='scale('+factor+')';
}
function focusView() {
  document.body.classList.toggle('focus');
  scale();controls();
}
function showHelp() {
  if ($('keys').open) return $('keys').close();
  if (view==='answer') openPage(page,true);
  $('keys').showModal();
}
$('scenes').onclick=e=>{
  const btn=e.target.closest('[data-id]');
  if (btn) chooseScene(Number(btn.dataset.id));
};
Object.entries({language:switchLanguage,speak,enter,back,prev:()=>step(-1),next:()=>step(1),sound:toggleSound,focus:focusView,quitFocus:focusView,
  reset,history:historyToggle,help:showHelp,closeHelp:showHelp}).forEach(([id,action])=>$(id).onclick=action);
$('keys').onclick=e=>{
  const rect=$('keys').getBoundingClientRect();
  if (e.clientX<rect.left || e.clientX>rect.right || e.clientY<rect.top || e.clientY>rect.bottom) $('keys').close();
};
document.addEventListener('keydown',e=>{
  if(e.metaKey||e.altKey||e.ctrlKey||$('keys').open) return;
  if(e.key==='Enter' && tabMode && e.target.matches('button:focus-visible')) return;
  const key=e.key.toLowerCase();
  const fn=({' ':speak,enter,escape:back,arrowright:()=>step(1),arrowdown:()=>step(1),arrowleft:()=>step(-1),
    arrowup:()=>step(-1),f:focusView,h:historyToggle,r:reset,'?':showHelp})[key] ||
    (/^[1-6]$/.test(key)?()=>chooseScene(Number(key)-1):null);
  if(!fn)return;
  e.preventDefault();
  if(!e.repeat) fn();
});
let tabMode=false;
document.addEventListener('keydown',e=>{if(e.key==='Tab') tabMode=true;else if(e.key!=='Enter') tabMode=false;});
document.addEventListener('pointerdown',()=>{tabMode=false;});
let swipe=null, moved=false;
const lens=$('lens');
lens.addEventListener('pointerdown',e=>{
  moved=false;swipe=[e.clientX,e.clientY];
});
lens.addEventListener('pointercancel',()=>swipe=null);
lens.addEventListener('pointerup',e=>{
  if(!swipe)return;
  const dx=e.clientX-swipe[0],dy=e.clientY-swipe[1];
  swipe=null;
  if(Math.max(Math.abs(dx),Math.abs(dy))<35)return;
  moved=true;
  step((Math.abs(dx)>Math.abs(dy)?dx:dy)>0?-1:1);
});
let wheel=0, wheelTimer=0, wheelLocked=false;
lens.addEventListener('wheel',e=>{
  if(range()[1]<2||e.ctrlKey)return;
  e.preventDefault();
  clearTimeout(wheelTimer);
  wheelTimer=setTimeout(()=>{wheel=0;wheelLocked=false;},145);
  if(wheelLocked)return;
  const d=Math.abs(e.deltaX)>Math.abs(e.deltaY)?e.deltaX:e.deltaY;
  wheel+=d*(e.deltaMode===1?30:1);
  if(Math.abs(wheel)>25) {step(Math.sign(wheel));wheelLocked=true;}
},{passive:false});
lens.addEventListener('click',e=>{
  if(moved){moved=false;return;}
  const target=e.target.closest('button');
  if (target?.dataset.choice!==undefined && choosing()) return confirmChoice(Number(target.dataset.choice));
  if (target?.dataset.record!==undefined && view==='history') return recall(Number(target.dataset.record));
  if(view==='home'||isWaiting()||hasImage()) return enter();
  if(isAnswer()&&!choosing()&&current.pages.length>1) {
    const box=lens.getBoundingClientRect();
    step(e.clientX-box.x<box.width/2?-1:1);
  }
});
new ResizeObserver(scale).observe(document.querySelector('.optics'));
setInterval(()=>{const clock=screen.querySelector('time');if(clock)clock.textContent=timeLabel();},1000);
synth?.getVoices();
refreshCopy();
soundButton();
scale();
home();
