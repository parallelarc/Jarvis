// Two 600px cover designs for the image-comparison conversation.
function paintCover(canvas, index) {
  const c = canvas.getContext('2d');
  const rnd = seeded(index ? 41 : 50);
  const dawn = index === 0;
  const palette = dawn ? ['#181e41','#604974','#ea7461','#ffd18c','#ffecb2'] :
                         ['#051125','#133a69','#277a9e','#74c9cc','#d7fff3'];
  function sky(y, height, colors) {
    const g = c.createLinearGradient(0,y,0,y+height);
    colors.forEach((col,i)=>g.addColorStop(i/(colors.length-1),col));
    c.fillStyle=g;
    c.fillRect(0,y,600,height);
  }
  function dot(x,y,r,color) {
    c.fillStyle=color;c.beginPath();c.arc(x,y,r,0,Math.PI*2);c.fill();
  }
  sky(0,370,palette);
  for (let i=0;i<370;i++){
    const x=rnd()*600,y=rnd()*275;
    c.globalAlpha=(1-y/275)*rnd()*(dawn?.5:1);
    dot(x,y,rnd()*.9+.25,'#fcfbff');
  }
  c.globalAlpha=1;
  const sx = dawn ? 372 : 224, sy = dawn ? 244 : 160;
  const halo=c.createRadialGradient(sx,sy,0,sx,sy,214);
  halo.addColorStop(0,dawn?'#fff9b9b0':'#a4eeff66');
  halo.addColorStop(1,dawn?'#ffcb5100':'#99ccff00');
  c.fillStyle=halo;c.fillRect(0,0,600,368);
  dot(sx,sy,dawn?75:50,palette[4]);
  for (let i=0;i<32;i++){
    c.fillStyle=dawn?'#ffc59b26':'#b5ebff12';
    const x=rnd()*700-100,y=108+rnd()*191;
    c.beginPath();c.ellipse(x,y,12+130*rnd(),.42+rnd()*1.75,-.035,0,Math.PI*2);c.fill();
  }
  function trail(y,amp,bias,colour,seed) {
    let h=0;
    c.fillStyle=colour;c.beginPath();c.moveTo(0,600);
    for(let x=0;x<=600;x++){
      h=.92*h+(rnd()-.5)*3;
      const v=(x/600-.5);
      const slope=Math.cos(.016*x+seed)+.46*Math.sin(.035*x+seed)+.12*Math.cos(.15*x);
      c.lineTo(x,y-bias*v+amp*(slope-.4)*(.33+Math.abs(v))+h);
    }
    c.lineTo(600,600);c.fill();
  }
  const layers=dawn?['#c96c62','#9c5061','#733d5d','#422e52','#232242']:['#498b9d','#36738a','#1e5977','#103b59','#0b2946'];
  const sign = dawn?1:-1;
  layers.forEach((col,i)=>trail(277+23*i,25-i*2,(i%2===1?98:-62)*sign,col,i*2));
  sky(376,224,[dawn?'#ffae7a':'#70bdd3',dawn?'#885971':'#25567e','#101c36']);
  for(let i=0;i<2700;i++){
    const dy=rnd()*213, x=rnd()*600, width=1+rnd()*(4+dy*.18);
    c.globalAlpha=.08+rnd()*.42;
    c.fillStyle=Math.abs(sx-x-width*.5)<rnd()*(28+dy*.42)?palette[4]:rnd()>.45?layers[4]:layers[2];
    c.fillRect(x,376+dy,width,.45+rnd()*.85);
  }
  c.globalAlpha=1;
  function pine(x,y,h,col){
    c.fillStyle=col;c.fillRect(x-h*.008,y-h,h*.018,h);
    for (let i=0;i<36;i++){
      const j=i/36, w=h*(.018+.17*j)*(.45+rnd()*.55), b=y-h+j*h*.93;
      c.beginPath();c.moveTo(x,b-h*.09);c.lineTo(x-w,b+3);c.lineTo(x,b);c.lineTo(x+w*(.6+rnd()*.55),b+4);c.fill();
    }
  }
  for(let pass=0;pass<2;pass++){
    const col=pass?'#050e1b':'#0b1930';
    for(let x=0;x<601;x++){
      const u=(sign===1?x:600-x)/600;
      const y=pass?570-105*u**4-140*(1-u)**7+15*Math.sin(u*9):532-113*u**5-130*(1-u)**4+16*Math.sin(u*14);
      c.fillStyle=col;c.fillRect(x,y,1,600-y);
      if(rnd()>.83)pine(x,y+5,6+rnd()*(14+83*Math.pow(Math.abs(u-.5)*2,5)),col);
    }
  }
  for (let i=0;i<50000;i++){
    c.fillStyle=rnd()>.5?'#ffcdb414':'#06133114';
    c.fillRect(rnd()*600,rnd()*600,.9,.9);
  }
}
