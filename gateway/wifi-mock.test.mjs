import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {request} from 'node:https';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {allowedHost, startMock} from './wifi-mock.mjs';
import {mockText} from './server.mjs';

const launcher = fileURLToPath(new URL('wifi-mock.mjs',import.meta.url));

test('mock binding requires an explicit private IPv4 or local test address', () => {
  for (const host of ['127.0.0.1','10.1.2.3','172.16.1.3','172.31.1.4','192.168.1.8'])
    assert.equal(allowedHost(host),true);
  for (const host of ['0.0.0.0','::','::1','172.15.1.2','172.32.0.1','8.8.8.8','192.168.0.1:80',
    '10.0.0.1\n','10.01.1.1','10.0.0.256','localhost','https://example.invalid'])
    assert.equal(allowedHost(host),false);
});

function send(url,ca,token,mode = 'mock') {
  const w = Buffer.alloc(48);
  w.write('RIFF'); w.writeUInt32LE(40,4); w.write('WAVEfmt ',8);
  w.writeUInt32LE(16,16); w.writeUInt16LE(1,20); w.writeUInt16LE(1,22);
  w.writeUInt32LE(16000,24); w.writeUInt32LE(32000,28); w.writeUInt16LE(2,32);
  w.writeUInt16LE(16,34); w.write('data',36); w.writeUInt32LE(4,40);
  return new Promise((resolve,reject) => {
    const headers = {'Content-Type':'audio/wav','Content-Length':w.length,'X-Jarvis-Mode':mode};
    if (token) headers.Authorization = 'Bearer ' + token;
    const req = request(url, {method:'POST',agent:false,ca,headers},res=>{
      let text = '';
      res.setEncoding('utf8');
      res.on('data',chunk=>{ text+=chunk; });
      res.on('end',()=>resolve({status:res.statusCode,text}));
    });
    req.on('error',reject);
    req.end(w);
  });
}

test('Wi-Fi launch, private provisioning, authenticated TLS, limits and shutdown', {timeout:15000}, async () => {
  const dir = await mkdtemp(join(tmpdir(),'jarvis-wifi-'));
  const stub = join(dir,'adb');
  let child;
  try {
    await writeFile(stub,`#!/bin/sh
[ "$1" = -d ] && [ "$2" = shell ] && [ "$3" = -T ] && [ "$#" = 4 ] || exit 1
case "$4" in
  "run-as dev.jarvis.ime sh -c "*'files/jarvis-wifi-mock'*) ;;
  *) exit 1 ;;
esac
umask 077
cat > "$OUTPUT"
`,{mode:0o700});
    const output = join(dir,'config');
    const started = Date.now();
    child = spawn(process.execPath,[launcher,'127.0.0.1'],{
      env:{ADB:stub,OUTPUT:output,PATH:process.env.PATH,JARVIS_MODE:'gemini',
        GEMINI_API_KEY:'test-placeholder'},stdio:['ignore','pipe','pipe']
    });
    let log = '';
    const ready = new Promise((resolve,reject)=>{
      child.once('error',reject);
      child.once('close',()=>reject(Error('launcher exited before ready')));
      child.stdout.on('data',chunk=>{ log+=chunk; if (log.includes('ready')) resolve(); });
      child.stderr.on('data',chunk=>{ log+=chunk; });
    });
    await ready;
    const [url,token,deadline,...cert] = (await readFile(output,'utf8')).split('\n');
    assert.ok(/^https:\/\/127\.0\.0\.1:[0-9]+\/v1\/transcribe$/.test(url));
    assert.ok(/^[a-f0-9]{64}$/.test(token));
    assert.ok(Number(deadline) >= started + 600000 && Number(deadline) <= Date.now()+600000);
    const ca = cert.join('\n');
    await assert.rejects(send(url,undefined,token),{code:'DEPTH_ZERO_SELF_SIGNED_CERT'});
    assert.equal((await send(url,ca)).status,401);
    assert.equal((await send(url,ca,'d'.repeat(64))).status,401);
    assert.equal((await send(url,ca,token,'gemini')).status,409);
    for (let i=0;i<8;i++) {
      const response = await send(url,ca,token);
      assert.equal(response.status,200);
      assert.ok(response.text === mockText);
    }
    assert.equal((await send(url,ca,token)).status,429);
    const closed = once(child,'close');
    child.kill('SIGTERM');
    await closed;
    await assert.rejects(send(url,ca,token),{code:'ECONNREFUSED'});
    assert.ok(!log.includes(token) && !log.includes(mockText) && !log.includes('test-placeholder') &&
      !log.includes('BEGIN') && !log.includes('RIFF'));
  } finally {
    if (child?.exitCode === null) child.kill('SIGTERM');
    await rm(dir,{recursive:true,force:true});
  }
});

test('USB mock launcher still provisions the existing mode, cert and token', {timeout:15000}, async () => {
  const dir = await mkdtemp(join(tmpdir(),'jarvis-mock-usb-'));
  let child;
  try {
    const adb = join(dir,'fake-adb');
    await writeFile(adb,`#!/bin/sh
umask 077
case "$*" in
  *"shell -T "*"cat > files/jarvis-usb-cert.pem"*) cat > "$TEST_DIR/cert" ;;
  *"shell -T "*"cat > files/jarvis-usb-token"*) cat > "$TEST_DIR/token" ;;
  *"shell -T "*"cat > files/jarvis-mode"*) cat > "$TEST_DIR/mode" ;;
  *"reverse --no-rebind tcp:8787 tcp:8787") touch "$TEST_DIR/forward" ;;
  *"reverse --remove tcp:8787") touch "$TEST_DIR/removed" ;;
esac
`,{mode:0o700});
    // Only the test child uses an ephemeral port, never the user's USB listener.
    await writeFile(join(dir,'node'),`#!/bin/sh
if [ "$1" = gateway/server.mjs ]; then
  export PORT=0
  exec "$NODE_EXE" --import "$TEST_DIR/port.mjs" "$@"
fi
exec "$NODE_EXE" "$@"
`,{mode:0o700});
    await writeFile(join(dir,'port.mjs'),`import {Server} from 'node:net';
import {writeFileSync} from 'node:fs';
const listen = Server.prototype.listen;
Server.prototype.listen = function (...args) {
  this.once('listening',()=>writeFileSync(process.env.TEST_DIR+'/port',String(this.address().port)));
  return listen.apply(this,args);
};
`);
    child = spawn('/bin/bash',[fileURLToPath(new URL('../scripts/start-usb.sh',import.meta.url)),'mock'],{
      env:{ADB:adb,TEST_DIR:dir,TMPDIR:dir,PATH:dir+':'+process.env.PATH,NODE_EXE:process.execPath},
      stdio:['ignore','pipe','pipe']
    });
    let log = '';
    await new Promise((resolve,reject)=>{
      child.once('error',reject);
      child.once('close',()=>reject(Error('USB mock exited before ready')));
      child.stdout.on('data',chunk=>{ log+=chunk; if (log.includes('ready on loopback')) resolve(); });
      child.stderr.on('data',chunk=>{ log+=chunk; });
    });
    const read = async name => (await readFile(join(dir,name),'utf8')).trim();
    assert.equal(await read('mode'),'mock');
    assert.equal(await read('forward'),'');
    const token = await read('token');
    const url = 'https://127.0.0.1:' + await read('port') + '/v1/transcribe';
    const result = await send(url,await read('cert'),token);
    assert.ok(result.status === 200 && result.text === mockText);
    const closed = once(child,'close');
    child.kill('SIGTERM');
    await closed;
    assert.equal(await read('removed'),'');
    assert.ok(!log.includes(token) && !log.includes(mockText));
  } finally {
    if (child?.exitCode === null) child.kill('SIGTERM');
    await rm(dir,{recursive:true,force:true});
  }
});

test('timed-out partial TLS upload releases the slot without producing a result', {timeout:5000}, async()=>{
  let settings;
  const close = await startMock('127.0.0.1', data=>{ settings = data.split('\n'); });
  try {
    const [url,token,,...cert] = settings;
    const ca = cert.join('\n');
    const partial = request(url,{method:'POST',agent:false,ca,headers:{
      'Content-Type':'audio/wav','Content-Length':48,'X-Jarvis-Mode':'mock',
      Authorization:'Bearer '+token,
    }});
    let received = false;
    partial.on('response',()=>{ received = true; });
    partial.on('error',()=>{});
    const timedOut = new Promise(resolve=>partial.setTimeout(150,()=>{
      partial.destroy();
      resolve();
    }));
    partial.write(Buffer.alloc(2));
    await timedOut;
    const result = await send(url,ca,token);
    assert.equal(result.status,200);
    assert.equal(received,false);
  } finally { close(); }
});
