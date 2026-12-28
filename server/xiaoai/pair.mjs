// Provision one speaker locally. Only speaker.json is transferred to the speaker.
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { isIPv4 } from 'node:net';
import { homedir } from 'node:os';
import { join } from 'node:path';

const [host, selection = '--direct', portText = '18769'] = process.argv.slice(2);
const route = selection === '--direct' ? { mode: 'direct' } : { prefix: selection };
const port = Number(portText);
if (!isIPv4(host) || host === '0.0.0.0' || !Number.isInteger(port) || port < 1024 || port > 65535 ||
    !selection.trim() || selection !== selection.trim() || selection.length > 32) {
  throw new Error('用法：node pair.mjs <Mac 的固定 IPv4 地址> [--direct 或旧呼叫词] [端口]');
}
const support = process.env.JARVIS_APP_SUPPORT || join(homedir(), 'Library/Application Support/Jarvis');
const target = join(support, 'xiaoai');
if (existsSync(target)) throw new Error('已有配对目录，请先保留原有配对，避免覆盖。');
process.umask(0o077);
mkdirSync(support, { recursive: true });
const dir = mkdtempSync(join(support, '.xiaoai-'));
try {
  const secret = randomBytes(32).toString('hex');
  writeFileSync(join(dir, 'cert.conf'), [
    '[req]', 'distinguished_name = dn', 'prompt = no', 'x509_extensions = server',
    '[dn]', 'CN = Jarvis', '[server]', 'subjectAltName = IP:' + host,
    'extendedKeyUsage = serverAuth', 'basicConstraints = critical,CA:FALSE', '',
  ].join('\n'));
  execFileSync('openssl', [
    'req', '-newkey', 'rsa:2048', '-x509', '-nodes', '-days', '365',
    '-keyout', 'server.key', '-out', 'server.crt', '-config', 'cert.conf',
  ], { cwd: dir, stdio: 'ignore' });
  rmSync(join(dir, 'cert.conf'));
  const cert = readFileSync(join(dir, 'server.crt'), 'utf8');
  const url = 'https://' + host + ':' + port + '/utterance';
  writeFileSync(join(dir, 'speaker.json'), JSON.stringify({ url, cert, secret, ...route }));
  writeFileSync(join(dir, 'server.json'), JSON.stringify({ host, port, secret, ...route }));
  renameSync(dir, target);
  console.log('已生成小爱配对文件。只将 speaker.json 交给音箱。重启 jarvisd 后生效。');
} finally {
  if (existsSync(dir)) rmSync(dir, { recursive: true, force: true });
}
