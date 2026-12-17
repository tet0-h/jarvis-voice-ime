// Local host rehearsal only. No provider configuration or external listener.
import {DatabaseSync} from 'node:sqlite';
import {createHash, randomBytes, randomInt} from 'node:crypto';
import {mkdirSync, readFileSync, statSync, writeFileSync, unlinkSync, existsSync} from 'node:fs';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';
import {gateway} from './server.mjs';
import {identity} from './wifi-mock.mjs';

const loopback = '127.0.0.1';
const file = 'host-test.sqlite';
const digest = token => createHash('sha256').update(token).digest('hex');
const privateFile = {flag:'wx',mode:0o600};

export function initialize(dir, endpoint) {
  const port = randomInt(20000,60000);
  if (endpoint !== undefined) {
    // An operator may prepare a bundle for a separately managed TLS front end.
    const url = new URL(endpoint);
    if (url.hostname.length > 253 || url.protocol !== 'https:' || url.username || url.password ||
        !/^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/.test(url.hostname) ||
        url.port === '0' || endpoint !== url.origin+'/v1/transcribe') throw Error('Invalid endpoint');
  }
  mkdirSync(dir,{mode:0o700}); // never reset or overwrite an existing budget
  const {key,cert} = identity(loopback);
  writeFileSync(join(dir,'tls.key'),key,privateFile);
  writeFileSync(join(dir,'tls.pem'),cert,privateFile);
  const db = new DatabaseSync(join(dir,file));
  try {
    db.exec(`CREATE TABLE budget (id INTEGER PRIMARY KEY CHECK(id=1), port INTEGER NOT NULL, endpoint TEXT NOT NULL,
             deadline INTEGER NOT NULL, remaining INTEGER NOT NULL CHECK(remaining BETWEEN 0 AND 8));
             CREATE TABLE devices (name TEXT PRIMARY KEY, digest TEXT UNIQUE NOT NULL);`);
    db.prepare('INSERT INTO budget VALUES (1,?,?,?,8)').run(port,
      endpoint ?? `https://${loopback}:${port}/v1/transcribe`,Date.now()+600_000);
  } finally { db.close(); }
}

export function openPolicy(dir, now = Date.now) {
  const path = join(dir,file);
  if ((statSync(dir).mode & 0o077) || !statSync(path).isFile()) throw Error('Invalid state directory');
  const db = new DatabaseSync(path);
  db.exec('PRAGMA busy_timeout = 1000');
  const budget = db.prepare('SELECT * FROM budget WHERE id=1');
  const known = db.prepare('SELECT 1 FROM devices WHERE digest=?');
  const reserve = db.prepare(`UPDATE budget SET remaining=remaining-1 WHERE id=1 AND remaining>0
    AND deadline>? AND EXISTS (SELECT 1 FROM devices WHERE digest=?)`);
  const settings = budget.get();
  if (!settings || !Number.isInteger(settings.port) || !Number.isSafeInteger(settings.deadline))
    throw Error('Invalid budget');
  const bundle = name => {
    if (!/^[a-z0-9-]{1,32}$/.test(name ?? '')) throw Error('Invalid device label');
    return join(dir,name+'.jarvis-host');
  };
  return {
    port:settings.port,
    deadline:settings.deadline,
    close:()=>db.close(),
    issue(name) {
      const target = bundle(name);
      const token = randomBytes(32).toString('hex');
      const {endpoint, deadline, remaining} = budget.get();
      if (now() >= deadline || remaining < 1) throw Error('Budget exhausted');
      db.prepare('INSERT INTO devices VALUES (?,?)').run(name,digest(token));
      try {
        writeFileSync(target,`JARVIS-HOST-TEST-1\n${endpoint}\n${token}\n${deadline}\n`,privateFile);
      } catch (error) {
        db.prepare('DELETE FROM devices WHERE digest=?').run(digest(token));
        throw error;
      }
    },
    revoke(name) {
      const target = bundle(name);
      const removed = db.prepare('DELETE FROM devices WHERE name=?').run(name);
      if (removed.changes && existsSync(target)) unlinkSync(target);
    },
    authorize(header, charge = false) {
      if (!/^Bearer [a-f0-9]{64}$/.test(header)) return 401;
      const hash = digest(header.slice(7));
      if (!known.get(hash)) return 401;
      const tick = now();
      if (tick >= settings.deadline) return 410;
      // A single conditional update reserves before dispatch, across processes.
      if (charge && reserve.run(tick,hash).changes !== 1) return 429;
      return 200;
    },
  };
}

async function run([action,dir,name,...extra]) {
  if (!dir || extra.length || !['init','issue','revoke','serve'].includes(action) ||
      (action === 'serve' && name !== undefined) ||
      (['issue','revoke'].includes(action) && !name)) throw Error('Invalid arguments');
  process.umask(0o077);
  if (action === 'init') return initialize(dir,name);
  const policy = openPolicy(dir);
  if (action !== 'serve') {
    try { policy[action](name); } finally { policy.close(); }
    return;
  }
  if (policy.deadline <= Date.now()) throw Error('Expired');
  const server = gateway({mode:'host-test', hostPolicy:policy, maxRequests:8,
    tls:{key:readFileSync(join(dir,'tls.key')),cert:readFileSync(join(dir,'tls.pem')),minVersion:'TLSv1.2'}});
  server.maxConnections = 4;
  server.setTimeout(10_000);
  await new Promise((resolve,reject)=>{
    server.once('error',reject);
    server.listen(policy.port,loopback,resolve);
  });
  const stop = () => { server.close(); server.closeAllConnections(); };
  const timer = setTimeout(stop,Math.min(600_000,policy.deadline-Date.now()));
  server.once('close',()=>{ clearTimeout(timer); policy.close(); });
  process.once('SIGINT',stop);
  process.once('SIGTERM',stop);
  console.log(`Host test ready on loopback port ${policy.port}. Fake upstream only.`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  run(process.argv.slice(2)).catch(()=>{
    console.error('Host test failed. Check arguments, private state, time limit and TLS.');
    process.exitCode = 1;
  });
}
