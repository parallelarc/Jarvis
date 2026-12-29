import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {test} from 'node:test';

const source = readFileSync(new URL('../main/kotlin/com/parallelarc/jarvis/core/media/DisplayOverlay.kt', import.meta.url), 'utf8');
const shader = name => source.split('const val ' + name + ' = """')[1].split('"""')[0];

test('Display overlay keeps local contrast without displaced glyphs, global tint or codec padding', async () => {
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
      texture(0, 'uTexSampler', 1, 1, new Uint8Array([220,220,220,255]));
      return [600,608].map(width => {
        // A single white pixel exposes every displaced copy. White padding must never leak into the last column.
        const hud = new Uint8Array(width * 600 * 4);
        // Include a dim patch like the outer glow of the home animation on an otherwise black frame.
        hud.fill(12, width * 100 * 4, width * 120 * 4);
        const dot = (300 * width + 300) * 4;
        hud.fill(255, dot, dot + 4);
        for (let y = 0; y < 600; ++y) hud.fill(255, (width*y+600)*4, width*(y+1)*4);
        texture(1, 'uHudSampler', width, 600, hud);
        gl.uniform1f(uniform('uHudCropX'), 600 / width);
        gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
        const out = new Uint8Array(600 * 600 * 4);
        gl.readPixels(0, 0, 600, 600, gl.RGBA, gl.UNSIGNED_BYTE, out);
        const red = (x, y) => out[(y * 600 + x) * 4];
        let stray = 0;
        for (let y = 0; y < 600; ++y) for (let x = 0; x < 600; ++x) {
          if (Math.abs(x-300) <= 1 && Math.abs(y-300) <= 1) continue;
          if (Math.abs(red(x,y) - 220) > 1) ++stray;
        }
        return {width, center:red(300,300), edge:red(301,300), stray};
      });
    }, {
      vertex:shader('VERTEX'),
      // Feed raw pixels instead of Android's SurfaceTexture. Keep the entire compositing calculation intact.
      fragment:shader('FRAGMENT').replace('#extension GL_OES_EGL_image_external : require', '').replace('samplerExternalOES','sampler2D'),
    });
    for (const {width, center, edge, stray} of result) {
      assert.ok(center >= 250 && edge < 200, width + 'px HUD needs a bright stroke and a contrasting edge');
      assert.equal(stray, 0, width + 'px HUD changed the background beyond a one-pixel edge');
    }
  } finally {
    await browser.close();
  }
});
