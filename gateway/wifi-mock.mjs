import {randomBytes} from 'node:crypto';
import {spawnSync} from 'node:child_process';
import {isIPv4} from 'node:net';
import {pathToFileURL} from 'node:url';
import {gateway} from './server.mjs';

const lifetime = 600_000;

export function allowedHost(host) {
  if (!isIPv4(host)) return false;
  const [a, b] = host.split('.').map(Number);
  return host === '127.0.0.1' || a === 10 || (a === 192 && b === 168) ||
    (a === 172 && b >= 16 && b <= 31);
}

// A fresh self-signed leaf is provisioned out of band. No private key files.
export function identity(host) {
  if (!allowedHost(host)) throw Error('Invalid local address');
  const input = `[req]
distinguished_name=dn
x509_extensions=ext
prompt=no
[dn]
CN=JARVIS Wi-Fi mock
[ext]
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=IP:${host}
`;
  const result = spawnSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes',
    '-sha256', '-days', '1', '-config', '-', '-keyout', '-','-out','-'],
    {input, encoding:'utf8', timeout:10_000});
  const start = result.stdout?.indexOf('-----BEGIN CERTIFICATE-----');
  if (result.status !== 0 || !(start > 0)) throw Error('TLS setup failed');
  return {key:result.stdout.slice(0,start), cert:result.stdout.slice(start).trim(), minVersion:'TLSv1.2'};
}

export async function startMock(host, provision) {
  if (!allowedHost(host)) throw Error('Select a private IPv4 address');
  const tls = identity(host);
  const token = randomBytes(32).toString('hex');
  const deadline = Date.now() + lifetime;
  const server = gateway({tls, token, mode:'mock', maxRequests:8, sessionMs:lifetime});
  server.maxConnections = 4;
  // Bound even rejected/unfinished connections on this development listener.
  let accepted = 0;
  server.on('connection', () => { if (++accepted === 32) server.close(); });
  server.setTimeout(10_000);
  const close = () => {
    server.close();
    server.closeAllConnections();
  };
  await new Promise((resolve,reject) => {
    server.once('error',reject);
    server.listen(0,host,resolve);
  });
  const timer = setTimeout(close, lifetime);
  server.once('close', () => clearTimeout(timer));
  try {
    const url = `https://${host}:${server.address().port}/v1/transcribe`;
    provision(`${url}\n${token}\n${deadline}\n${tls.cert}\n`);
    return close;
  } catch {
    close();
    throw Error('Provisioning failed');
  }
}

function toDevice(input) {
  const target = process.env.JARVIS_ADB_SERIAL ? ['-s',process.env.JARVIS_ADB_SERIAL] : ['-d'];
  const file = 'files/jarvis-wifi-mock';
  const command = `run-as dev.jarvis.ime sh -c 'umask 077; mkdir -p files && cat > ${file}.tmp && mv ${file}.tmp ${file}'`;
  const result = spawnSync(process.env.ADB || 'adb', [...target,'shell','-T',command],
    {input, timeout:10_000, stdio:['pipe','ignore','ignore']});
  if (result.status !== 0) throw Error('Device unavailable');
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv.length !== 3 || !allowedHost(process.argv[2])) {
    console.error('Usage: node gateway/wifi-mock.mjs <private IPv4>');
    process.exitCode = 2;
  } else {
    try {
      const close = await startMock(process.argv[2], toDevice);
      process.once('SIGINT', close);
      process.once('SIGTERM', close);
      console.log('Wi-Fi mock ready. 10 minutes / 8 clips. Ctrl+C to stop.');
    } catch {
      console.error('Wi-Fi mock unavailable. Check the local IP, OpenSSL and ADB debug app.');
      process.exitCode = 1;
    }
  }
}
