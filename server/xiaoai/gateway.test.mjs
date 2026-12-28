import test from 'node:test';
import assert from 'node:assert/strict';
import { gateway, sentences } from './gateway.mjs';

test('an incomplete or ambiguous pairing never enables direct input', () => {
  for (const fields of [{}, { prefix: ' ' }, { mode: 'unknown' }, { mode: 'direct', prefix: '贾维斯' }]) {
    assert.throws(() => gateway({ secret: 'x'.repeat(32), ...fields }), /incomplete pairing/);
  }
});

test('speak the first complete sentence immediately and flush the tail once', () => {
  const played = [];
  const add = sentences(text => played.push(text));
  add('**十一');
  assert.deepEqual(played, []);
  add('**。下一句');
  assert.deepEqual(played, ['十一。']);
  add('', true);
  add('', true);
  assert.deepEqual(played, ['十一。', '下一句']);
});

test('code fences may straddle deltas, but the source stays in history', () => {
  const played = [];
  const add = sentences(text => played.push(text));
  for (const ch of '这里是代码\n```js\nlog("忽略。")\n```\n查看[文档](https://example.invalid/)。') add(ch);
  add('', true);
  assert.deepEqual(played, ['这里是代码', '代码已保留在对话里。', '查看文档。']);
});

test('never split a surrogate pair in long answers', () => {
  const played = [];
  const answer = '甲'.repeat(179) + '🌙'.repeat(200);
  sentences(text => played.push(text))(answer, true);
  assert.equal(played.join(''), answer);
  assert.ok(played.length > 1 && played.every(s => s.isWellFormed()));
});
