import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {test} from 'node:test';

const source = readFileSync(new URL('../main/kotlin/com/parallelarc/jarvis/core/media/DisplayOverlay.kt', import.meta.url), 'utf8');
// Use raw pixel textures for both stages in place of Android's SurfaceTexture.
const shader = name => source.split('const val ' + name + ' = """')[1].split('"""')[0]
  .replace('#extension GL_OES_EGL_image_external : require', '').replace('samplerExternalOES','sampler2D');

test('Display keeps the scene visible through its tint, preserves bright glyphs and hides sleeping panels', async () => {
  const {chromium} = createRequire(import.meta.url)(process.env.PLAYWRIGHT_CORE || 'playwright-core');
  const browser = await chromium.launch({executablePath:process.env.CHROMIUM_PATH});
  try {
    const page = await browser.newPage();
    const result = await page.evaluate(({vertex, fragment}) => {
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = 600;
      const gl = canvas.getContext('webgl', {antialias:false});
      const program = gl.createProgram();
      for (const [type, src] of [[gl.VERTEX_SHADER, vertex], [gl.FRAGMENT_SHADER, fragment]]) {
        const stage = gl.createShader(type);
        gl.shaderSource(stage, src);
        gl.compileShader(stage);
        if (!gl.getShaderParameter(stage, gl.COMPILE_STATUS)) throw Error(gl.getShaderInfoLog(stage));
        gl.attachShader(program, stage);
      }
      gl.linkProgram(program);
      if (!gl.getProgramParameter(program, gl.LINK_STATUS)) throw Error(gl.getProgramInfoLog(program));
      gl.useProgram(program);
      const pos = gl.getAttribLocation(program, 'aFramePosition');
      gl.bindBuffer(gl.ARRAY_BUFFER, gl.createBuffer());
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1,-1, 1,-1, -1,1, 1,1]), gl.STATIC_DRAW);
      gl.enableVertexAttribArray(pos);
      gl.vertexAttribPointer(pos, 2, gl.FLOAT, false, 0, 0);
      const uniform = name => gl.getUniformLocation(program, name);
      gl.uniformMatrix4fv(uniform('uHudTransform'), false, [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]);
      gl.uniform4f(uniform('uHudRect'), 0, 0, 1, 1);
      gl.uniform1f(uniform('uHasHud'), 1);
      function texture(unit, name, width, height, pixels) {
        gl.activeTexture(gl.TEXTURE0 + unit);
        const t = gl.TEXTURE_2D;
        gl.bindTexture(t, gl.createTexture());
        for (const key of [gl.TEXTURE_MIN_FILTER, gl.TEXTURE_MAG_FILTER]) gl.texParameteri(t, key, gl.LINEAR);
        for (const key of [gl.TEXTURE_WRAP_S, gl.TEXTURE_WRAP_T]) gl.texParameteri(t, key, gl.CLAMP_TO_EDGE);
        gl.texImage2D(t, 0, gl.RGBA, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, pixels);
        gl.uniform1i(uniform(name), unit);
      }
      return [600,608].map(width => {
        const hud = new Uint8Array(width * 600 * 4);
        // Macroblock padding must neither wake the panel nor leak into its last column.
        for (let y = 0; y < 600; ++y) hud.fill(255, (width*y+600)*4, width*(y+1)*4);
        gl.uniform1f(uniform('uHudCropX'), 600 / width);
        function render(bg, ready = true) {
          texture(0, 'uTexSampler', 1, 1, new Uint8Array([bg,bg,bg,255]));
          texture(1, 'uHudSampler', width, 600, hud);
          gl.uniform1f(uniform('uHasHud'), ready ? 1 : 0);
          gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
          const out = new Uint8Array(600 * 600 * 4);
          gl.readPixels(0, 0, 600, 600, gl.RGBA, gl.UNSIGNED_BYTE, out);
          return (x, y) => out[(y * 600 + x) * 4];
        }
        const blank = render(220);
        hud.fill(12, width * 100 * 4, width * 120 * 4);
        const glow = render(220);
        // A dark fade like the scrolling launcher beneath Search, plus an isolated bright glyph.
        const levels = [0, 6, 12, 18, 24, 32, 48, 80, 160, 255];
        levels.forEach((v, i) => hud.fill(v, width * (100+i*10) * 4, width * (110+i*10) * 4));
        const dot = (300 * width + 300) * 4;
        hud.fill(255, dot, dot + 4);
        const icon = (220 * width + 300) * 4;
        hud[icon + 2] = 255;
        const waiting = render(220, false);
        const light = render(220), dark = render(20);
        const ramp = read => levels.map((_, i) => read(300, 105+i*10));
        let stray = 0, tinted = 0;
        for (let y = 0; y < 600; ++y) for (let x = 0; x < 600; ++x) {
          if ([blank, glow, waiting].some(read => Math.abs(read(x,y) - 220) > 1)) ++tinted;
          if (y >= 250 && y < 350 && !(x === 300 && y === 300)) {
            // The rounded mask has a soft outer edge. Both sides must fade identically.
            const expected = x < 3 || x >= 597 ? light(599-x,y) : light(100,300);
            if (Math.abs(light(x,y) - expected) > 1) ++stray;
          }
        }
        return {width, light:ramp(light), dark:ramp(dark), center:light(300,300), corner:light(0,0),
          redInBlue:light(300,220), stray, tinted};
      });
    }, {vertex:shader('VERTEX'), fragment:shader('FRAGMENT')});
    for (const {width, light, dark, center, corner, redInBlue, stray, tinted} of result) {
      assert.equal(tinted, 0, width + 'px sleeping or unlatched display tinted the scene');
      assert.equal(stray, 0, width + 'px HUD duplicated the glyph or sampled padding');
      assert.ok(center >= 245 && corner === 220, width + 'px HUD lost its glyph or rounded corners');
      assert.ok(Math.abs(light[0] - 123) <= 1 && Math.abs(dark[0] - 11) <= 1,
        width + 'px black backing should transmit 56% of the underlying scene');
      assert.ok(dark.at(-1) >= 235 && redInBlue < 12, width + 'px HUD text or icon color washed out');
      for (let i = 1; i < light.length; ++i) {
        assert.ok(light[i] > light[i-1] && dark[i] > dark[i-1], width + 'px HUD lost dark gradient detail');
      }
    }
  } finally {
    await browser.close();
  }
});
