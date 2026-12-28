// Local, deterministic artwork. No downloaded images or recorded media.
function seeded(seed) {
  return () => ((seed = Math.imul(seed, 1664525) + 1013904223 >>> 0) / 4294967296);
}

function animateOrb(canvas, mode, compact = false) {
  const ctx = canvas.getContext('2d');
  const reduced = matchMedia('(prefers-reduced-motion: reduce)').matches;
  const rand = seeded(71);
  const stars = Array.from({length: 540}, () => [rand() * 6.283, rand(), rand(), rand()]);
  const pi = Math.PI;
  const tint = ctx.createLinearGradient(115,100,465,290);
  tint.addColorStop(0,'#59ffed');
  tint.addColorStop(.32,'#13e3ff');
  tint.addColorStop(.63,'#058dff');
  tint.addColorStop(.92,'#6854ff');
  const glow = ctx.createRadialGradient(300,200,15,300,200,192);
  for (const [p,c] of [[0,'#06336518'],[.45,'#0079f52b'],[.68,'#0076ec15'],[1,'#0066cc00']]) glow.addColorStop(p,c);
  const start = performance.now();
  let last = -100, af;
  function draw(now) {
    if (!reduced) af = requestAnimationFrame(draw);
    if (now-last < (compact ? 92 : 40)) return;
    last = now;
    const t = (now-start) * (mode === 'think' ? .0016 : mode === 'listen' ? .002 : .00052);
    ctx.clearRect(0,0,600,400);
    ctx.globalAlpha = 1;
    ctx.globalCompositeOperation = 'source-over';
    ctx.fillStyle = glow;
    ctx.fillRect(0,0,600,400);
    ctx.globalCompositeOperation = 'lighter';
    ctx.fillStyle = tint;
    const breath = mode === 'listen' ? 1+.08*Math.sin(5*t) : 1+.032*Math.sin(2*t);
    for (const [a,r,b,f] of stars) {
      const rad = (99+144*r*r)*breath;
      const ang = a+t*(.05+f*.14);
      const x = 300+rad*Math.cos(ang), y = 200+rad*Math.sin(ang)*.82;
      ctx.globalAlpha = (.08 + .5*b) * (1-r*.92) * (.65+.35*Math.sin(a*19+t*3));
      ctx.fillRect(x,y,.6+1.35*f,.6+1.35*f);
    }
    // Draw thin illuminated contours on the front and back of a moving torus.
    ctx.strokeStyle = tint;
    const slices = compact ? 70 : 164, points = compact ? 122 : 196;
    for (let i=0; i<slices; i++) {
      const b = i*2*pi/slices;
      const z = Math.cos(b);
      ctx.globalAlpha = (compact ? .195+.09*z : .105+.055*z)+(i%14===0?.2:0);
      ctx.lineWidth = i%14===0?1.22:.69;
      ctx.beginPath();
      for (let j=0; j<=points; j++) {
        const a = j*2*pi/points;
        const d = b + 2*a + .54*Math.sin(a*3 - t*.85) + t*.5;
        const r = (100+32*Math.cos(d) + 10*Math.sin(3*a-t) + 5*Math.sin(4*a+1.3*b+t))*breath;
        const h = 41*Math.sin(d)+17*Math.cos(2*a+t)+6*Math.sin(5*a-.8*b-t);
        const x = r*Math.cos(a)+.32*h+7*Math.sin(b+t);
        const y = r*Math.sin(a)*.8 + .76*h;
        ctx.lineTo(300+x*.966 + y*.259,200+y*.966 - x*.259);
      }
      ctx.closePath();
      ctx.stroke();
    }
    ctx.globalAlpha = 1;
    ctx.globalCompositeOperation='source-over';
  }
  draw(start);
  return () => cancelAnimationFrame(af);
}
