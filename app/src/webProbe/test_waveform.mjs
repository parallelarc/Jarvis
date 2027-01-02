import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import assert from 'node:assert/strict';

const asset = file => readFileSync(new URL('../main/assets/live/' + file, import.meta.url), 'utf8');
const html = asset('index.html').replace('/*LENS_CSS*/', asset('lens.css'));

test('launcher, splash, notification and README reuse the lens header waveform', () => {
  const read = file => readFileSync(new URL(file, import.meta.url), 'utf8');
  const resource = file => read('../main/res/' + file + '.xml');
  const [, width, cap, path] = html.match(/class="lens-id">\s*<svg[^>]*stroke-width="([^"]+)" stroke-linecap="([^"]+)"><path d="([^"]+)"/);
  const cyan = html.match(/#lens\s*\{--cyan:(#[\da-f]+)/i)[1].toUpperCase();
  const mark = resource('values/mark');
  assert.ok(mark.includes(`>${path}</string>`));
  assert.ok(mark.includes(`>${cyan}</color>`));
  const svg = read('../../../docs/logo/jarvis-wave.svg');
  for (const value of [`d="${path}"`, `stroke="${cyan}"`, `stroke-width="${width}"`, `stroke-linecap="${cap}"`]) {
    assert.ok(svg.includes(value), value);
  }
  for (const name of ['ic_launcher_foreground', 'splash_icon', 'ic_stat_jarvis']) {
    const xml = resource('drawable/' + name);
    assert.equal(xml.match(/<path\s/g).length, 1);
    assert.ok(xml.includes('android:pathData="@string/jarvis_wave_path"'));
    assert.ok(xml.includes(`android:strokeWidth="${width}"`));
    assert.ok(xml.includes(`android:strokeLineCap="${cap}"`));
  }
  assert.ok(resource('drawable/ic_launcher_foreground').includes('android:strokeColor="@color/jarvis_wave"'));
});
