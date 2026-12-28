// Only the paired speaker talks HTTPS. jarvisd owns the Codex conversation and both pipes.
import { timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createServer } from 'node:https';
import { isIPv4 } from 'node:net';
import { createInterface } from 'node:readline';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const maxRequest = 16 * 1024;
const packet = fields => JSON.stringify(fields) + '\n';

export function sentences(speak) {
  let tail = '';
  let ticks = 0;
  let code = false;
  function flush() {
    const speech = tail
      .replace(/\[([^\]]+)\]\([^)]+\)/gu, '$1')
      .replace(/https?:\/\/[^\s，。！？]+/gu, '链接')
      .replace(/[*#`~]+/gu, '').replace(/[>|]+/gu, ' ')
      .replace(/\s+/gu, ' ').trim();
    if (speech) speak(speech);
    tail = '';
  }
  return (text, final = false) => {
    for (const ch of text) {
      if (ch === '`') {
        if (++ticks === 3) {
          if (!code) tail += ' 代码已保留在对话里。';
          code = !code;
          ticks = 0;
        }
        continue;
      }
      ticks = 0;
      if (code) continue;
      tail += ch;
      if (/[。！？!?；\n]/u.test(ch) || tail.length >= 180) flush();
    }
    if (final) flush();
  };
}

function authorized(header, key) {
  const got = Buffer.from(header || '');
  const expected = Buffer.from('Bearer ' + key);
  return got.length === expected.length && timingSafeEqual(got, expected);
}

async function readTurn(req) {
  const buffers = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > maxRequest) throw new Error('too large');
    buffers.push(chunk);
  }
  return JSON.parse(Buffer.concat(buffers).toString('utf8'));
}

export function gateway({ key, cert, secret, mode = '', prefix = '' }, dispatch) {
  // Direct input is explicit on both peers. A missing legacy prefix is a malformed pairing.
  const direct = mode === 'direct' && prefix === '';
  const legacy = mode === '' && typeof prefix === 'string' && prefix.trim() !== '';
  if (!secret || secret.length < 32 || !(direct || legacy)) throw new Error('incomplete pairing');
  const seen = new Set();
  let active;
  const server = createServer({ key, cert, minVersion: 'TLSv1.2' }, async (req, res) => {
    const reject = status => res.writeHead(status, { Connection: 'close' }).end();
    if (req.method !== 'POST' || req.url !== '/utterance') return reject(404);
    if (!authorized(req.headers.authorization, secret)) return reject(401);
    if (req.headers['content-type'] !== 'application/json') return reject(415);
    if (Number(req.headers['content-length']) > maxRequest) return reject(413);
    let turn;
    try { turn = await readTurn(req); } catch { return reject(400); }
    const { id, text } = turn || {};
    if (typeof id !== 'string' || !/^[a-f0-9]{32}$/.test(id) ||
        typeof text !== 'string' || text.length > 2048 || (legacy && !text.startsWith(prefix))) return reject(400);
    const question = text.slice(prefix.length).replace(/^[\s，,。！？、：:]+/u, '').trim();
    if (!question || question.includes('\0') || res.destroyed) return reject(400);
    if (seen.has(id)) return reject(409);
    if (active) return reject(429);
    seen.add(id);
    if (seen.size > 512) seen.delete(seen.values().next().value);
    res.writeHead(200, { 'Content-Type': 'application/x-ndjson', 'Cache-Control': 'no-store' });
    res.flushHeaders();
    const split = sentences(say => {
      if (!res.destroyed && res.writableLength < 65536) res.write(packet({ say }));
      else res.destroy();
    });
    // A lost speaker must not interrupt the Mac task or deliver its answer to another request.
    active = { id, res, split };
    dispatch({ id, question });
  });
  server.requestTimeout = 15000;
  server.headersTimeout = 10000;
  server.keepAliveTimeout = 5000;
  return {
    server,
    receive(message) {
      if (!active || active.id !== message?.id) return;
      const { split, res } = active;
      if (typeof message.delta === 'string') split(message.delta);
      if (message.done || message.error) {
        active = undefined;
        if (res.destroyed) return;
        if (!message.error) split('', true);
        res.end(packet(message.error ? { error: message.error } : { done: true }));
      }
    },
  };
}

if (resolve(process.argv[1] || '.') === fileURLToPath(import.meta.url)) {
  const dir = process.argv[2];
  const config = JSON.parse(readFileSync(join(dir, 'server.json'), 'utf8'));
  if (!isIPv4(config.host) || config.host === '0.0.0.0' || !Number.isInteger(config.port)) {
    throw new Error('invalid gateway address');
  }
  const app = gateway({
    ...config, key: readFileSync(join(dir, 'server.key')), cert: readFileSync(join(dir, 'server.crt')),
  }, event => process.stdout.write(packet(event)));
  const input = createInterface({ input: process.stdin });
  input.on('line', line => app.receive(JSON.parse(line)));
  input.on('close', () => {
    app.server.close();
    app.server.closeAllConnections();
  });
  app.server.listen(config.port, config.host, () => {
    process.stdout.write(packet({ ready: true, port: app.server.address().port }));
  });
}
