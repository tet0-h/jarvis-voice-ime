import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawn, spawnSync} from 'node:child_process';
import {once} from 'node:events';
import {mkdtempSync,readFileSync,rmSync,statSync} from 'node:fs';
import {request} from 'node:https';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {initialize,openPolicy} from './host-test.mjs';
import {gateway} from './server.mjs';

const launcher = fileURLToPath(new URL('host-test.mjs',import.meta.url));
const env = {PATH:process.env.PATH, JARVIS_MODE:'gemini', GEMINI_API_KEY:'unused-test-value'};
function state(t) {
  const root = mkdtempSync(join(tmpdir(),'jarvis-host-'));
  t.after(()=>rmSync(root,{recursive:true,force:true}));
  return join(root,'private');
}
function credential(dir, name) {
  const path = join(dir,name+'.jarvis-host');
  assert.equal(statSync(path).mode & 0o077,0);
  const [version,url,token,deadline] = readFileSync(path,'utf8').split('\n');
  assert.equal(version,'JARVIS-HOST-TEST-1');
  assert.ok(/^[a-f0-9]{64}$/.test(token) && Number(deadline) > Date.now());
  return {url,token,ca:readFileSync(join(dir,'tls.pem'))};
}
function send({url,token,ca},mode='host-test',invalid=false) {
  const w = Buffer.alloc(46);
  if (!invalid) {
    w.write('RIFF'); w.writeUInt32LE(38,4); w.write('WAVEfmt ',8);
    w.writeUInt32LE(16,16); w.writeUInt16LE(1,20); w.writeUInt16LE(1,22);
    w.writeUInt32LE(16000,24); w.writeUInt32LE(32000,28); w.writeUInt16LE(2,32);
    w.writeUInt16LE(16,34); w.write('data',36); w.writeUInt32LE(2,40);
  }
  return new Promise((resolve,reject)=>{
    const headers={'Content-Type':'audio/wav','Content-Length':w.length,'X-Jarvis-Mode':mode};
    if (token) headers.Authorization='Bearer '+token;
    const req=request(url,{method:'POST',agent:false,ca,headers},res=>{
      let body='';
      res.setEncoding('utf8');
      res.on('data',chunk=>{body+=chunk;});
      res.on('end',()=>resolve({status:res.statusCode,body}));
    });
    req.on('error',reject);
    req.end(w);
  });
}

test('host CLI issues private bundles, authenticates, revokes live and preserves budget on restart',
  {timeout:20000},async t=>{
    const dir = state(t);
    let log = '';
    function cli(command,...args) {
      const r = spawnSync(process.execPath,[launcher,command,dir,...args],{env,encoding:'utf8',timeout:5000});
      log+=r.stdout+r.stderr;
      return r.status;
    }
    let child;
    const start = async () => {
      child = spawn(process.execPath,[launcher,'serve',dir],{env,stdio:['ignore','pipe','pipe']});
      await new Promise((resolve,reject)=>{
        child.once('error',reject);
        child.once('exit',()=>reject(Error('host exited before ready')));
        child.stderr.on('data',chunk=>{log+=chunk;});
        child.stdout.on('data',chunk=>{log+=chunk; if (chunk.toString().includes('ready')) resolve();});
      });
    };
    const stop = async () => {
      const stopped=once(child,'close');
      child.kill('SIGTERM');
      await stopped;
      child=null;
    };
    try {
      assert.equal(cli('init'),0);
      assert.notEqual(cli('init'),0);
      assert.notEqual(cli('serve','gemini'),0);
      assert.equal(cli('issue','aura'),0);
      assert.equal(cli('issue','other'),0);
      const a=credential(dir,'aura'), b=credential(dir,'other');
      assert.ok(a.token!==b.token);
      await start();
      await assert.rejects(send({...a,ca:undefined}),{code:'DEPTH_ZERO_SELF_SIGNED_CERT'});
      assert.equal((await send({...a,token:null})).status,401);
      for (const mode of ['gemini','mock']) assert.equal((await send(a,mode)).status,409);
      assert.equal((await send(a,'host-test',true)).status,400);
      const first=await send(a);
      assert.equal(first.status,200);
      assert.ok(first.body==='ホスト中継のテスト応答です。');
      assert.equal(cli('revoke','aura'),0);
      assert.equal((await send(a)).status,401);
      assert.equal((await send(b)).status,200);
      await stop();
      await start();
      assert.equal((await send(a)).status,401);
      for (let n=0;n<6;n++) assert.equal((await send(b)).status,200);
      assert.equal((await send(b)).status,429);
      await stop();
      for (const sensitive of [a.token,b.token,first.body,'RIFF','BEGIN','unused-test-value'])
        assert.ok(!log.includes(sensitive));
    } finally {
      if (child?.exitCode===null) await stop();
    }
  });

test('shared SQLite reservations allow exactly eight total attempts across two processes',async t=>{
  const dir=state(t);
  initialize(dir,'https://speech.example.org/v1/transcribe');
  const policy=openPolicy(dir);
  policy.issue('aura');
  const a=credential(dir,'aura');
  assert.equal(a.url,'https://speech.example.org/v1/transcribe');
  const worker = async () => {
    const script = `
      import {openPolicy} from '${new URL('host-test.mjs',import.meta.url).href}';
      import {readFileSync} from 'node:fs';
      const policy=openPolicy(process.argv[1]);
      const auth='Bearer '+readFileSync(process.argv[1]+'/aura.jarvis-host','utf8').split('\\n')[2];
      let count=0;
      for(let i=0;i<8;i++) if(policy.authorize(auth,true)===200) count++;
      policy.close();
      console.log(count);`;
    const child=spawn(process.execPath,['--input-type=module','-e',script,dir],{env});
    let out='';
    child.stdout.on('data',chunk=>{out+=chunk;});
    assert.equal((await once(child,'close'))[0],0);
    return Number(out);
  };
  try {
    const [first,second]=await Promise.all([worker(),worker()]);
    assert.equal(first+second,8);
    assert.equal(policy.authorize('Bearer '+a.token,true),429);
    const expired=openPolicy(dir,()=>policy.deadline);
    assert.equal(expired.authorize('Bearer '+a.token),410);
    expired.close();
    assert.ok(!readFileSync(join(dir,'host-test.sqlite')).includes(a.token));
  } finally { policy.close(); }
});

test('no host live mode, no plaintext listener, no missing state or invalid destinations',t=>{
  const dir=state(t);
  assert.throws(()=>openPolicy(dir));
  for (const url of ['http://example.org/v1/transcribe','https://user@example.org/v1/transcribe',
    'https://example.org/v1/transcribe?token=test','https://example.org:0/v1/transcribe'])
    assert.throws(()=>initialize(dir,url));
  assert.throws(()=>gateway({mode:'host-test',hostPolicy:{}}));
  assert.throws(()=>gateway({mode:'gemini',hostPolicy:{},token:'x'.repeat(64),geminiKey:'unused-test-value'}));
  assert.throws(()=>gateway({mode:'host-test',tls:{cert:true,key:true},hostPolicy:{},geminiKey:'unused-test-value'}));
});

test('revocation during upload and storage failure prevent any upstream dispatch',async t=>{
  const dir=state(t);
  initialize(dir);
  const stateDb=openPolicy(dir);
  stateDb.issue('aura');
  const client=credential(dir,'aura');
  const tls={key:readFileSync(join(dir,'tls.key')),cert:client.ca,minVersion:'TLSv1.2'};
  let attempts=0;
  const hostPolicy={
    authorize(header,reserve) {
      const result=stateDb.authorize(header,reserve);
      // Deterministic revocation after admission, before the WAV is reserved.
      if (!reserve && result===200) stateDb.revoke('aura');
      return result;
    },
  };
  const server=gateway({mode:'host-test',hostPolicy,tls,onAttempt:()=>attempts++});
  await new Promise((resolve,reject)=>{
    server.once('error',reject);
    server.listen(0,'127.0.0.1',resolve);
  });
  try {
    client.url=`https://127.0.0.1:${server.address().port}/v1/transcribe`;
    assert.equal((await send(client)).status,401);
    stateDb.close();
    assert.equal((await send(client)).status,503);
    assert.equal(attempts,0);
  } finally {
    await new Promise(resolve=>server.close(resolve));
  }
});
