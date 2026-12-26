import {test} from 'node:test';
import {createHash,randomBytes} from 'node:crypto';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {mkdtempSync,readFileSync,rmSync,statSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {spawn,execFile,spawnSync} from 'node:child_process';
import {promisify} from 'node:util';
import {once} from 'node:events';
import {store} from './cloud/firestore.mjs';

const project='demo-jarvis-host', trial='local-test-01';
const domain='jarvis-test-123456789.asia-northeast1.run.app';
const admin=fileURLToPath(new URL('./cloud/admin.mjs',import.meta.url));
const entry=fileURLToPath(new URL('./cloud/run.mjs',import.meta.url));

async function listen(server) {
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  return server.address().port;
}

// Deliberately small REST double, not the Firestore emulator. Transaction
// snapshots plus version checks make overlapping commits conflict.
async function fakeStore(t,path='/jarvisHostTrials/'+trial) {
  const base='/v1/projects/'+project+'/databases/(default)/documents';
  const transactions=new Map();
  let revision=0, seq=0;
  const state={doc:null,calls:0,fail:false,block:false,waiting:[],writes:0};
  const server=createServer(async (req,res)=>{
    const reply=(code,result={})=>res.writeHead(code,{'Content-Type':'application/json'}).end(JSON.stringify(result));
    state.calls++;
    if (state.fail || req.headers.authorization) return reply(503);
    const url=new URL(req.url,'http://127.0.0.1');
    if (!url.pathname.startsWith(base)) return reply(404);
    const op=url.pathname.slice(base.length);
    let raw='';
    for await (const chunk of req) raw+=chunk;
    const body=raw && JSON.parse(raw);
    if (op===':beginTransaction' && body?.options?.readWrite) {
      const transaction=Buffer.from('tx'+(++seq)).toString('base64');
      transactions.set(transaction,revision);
      return reply(200,{transaction});
    }
    if (op===':rollback') {
      transactions.delete(body.transaction);
      return reply(200);
    }
    if (op===path && req.method==='GET') {
      const tx=url.searchParams.get('transaction');
      if (tx && !transactions.has(tx)) return reply(400);
      if (!state.doc) return reply(404);
      const doc=state.doc;
      if (state.block && tx) {
        state.waiting.push(()=>reply(200,doc));
        if (state.waiting.length===2) {
          state.block=false;
          state.waiting.splice(0).forEach(release=>release());
        }
        return;
      }
      return reply(200,doc);
    }
    if (op!==':commit' || body?.writes?.length!==1) return reply(400);
    const {transaction:tx,writes:[w]}=body;
    if ((w.update?.name ?? w.delete)!==base.slice(4)+path) return reply(400);
    if (!tx) {
      if (w.currentDocument?.exists!==false || state.doc) return reply(409);
    } else {
      const version=transactions.get(tx);
      transactions.delete(tx);
      if (version!==revision || w.currentDocument?.updateTime!==state.doc?.updateTime) return reply(409);
    }
    const commitTime=new Date(++revision*1000).toISOString();
    state.doc=w.delete ? null : {...w.update,updateTime:commitTime};
    state.writes++;
    if (state.lostAck) return reply(503);
    return reply(200,{commitTime,writeResults:[{}]});
  });
  state.port=await listen(server);
  t.after(()=>{server.close();server.closeAllConnections();});
  return state;
}

function wav() {
  const w=Buffer.alloc(46);
  w.write('RIFF'); w.writeUInt32LE(38,4); w.write('WAVEfmt ',8); w.writeUInt32LE(16,16);
  w.writeUInt16LE(1,20); w.writeUInt16LE(1,22); w.writeUInt32LE(16000,24); w.writeUInt32LE(32000,28);
  w.writeUInt16LE(2,32); w.writeUInt16LE(16,34); w.write('data',36); w.writeUInt32LE(2,40); w.writeInt16LE(123,44);
  return w;
}

async function harness(t,port,trialId=trial) {
  const dir=mkdtempSync(join(tmpdir(),'jarvis-run-test-'));
  const env={JARVIS_PROJECT:project,JARVIS_TRIAL:trialId,FIRESTORE_EMULATOR_HOST:'127.0.0.1:'+port};
  const children=new Set();
  let log='';
  t.after(async()=>{
    for (const child of children) await stop(child);
    rmSync(dir,{recursive:true,force:true});
  });
  async function stop(child) {
    if (child.exitCode===null && child.signalCode===null) {
      const done=once(child,'close');
      child.kill('SIGTERM');
      await done;
    }
    children.delete(child);
  }
  async function launch(cutoff=Date.now()+600000) {
    const probe=createServer();
    const port=await listen(probe);
    await new Promise(resolve=>probe.close(resolve));
    const c=spawn(process.execPath,[entry,'--local'],{env:{...env,PORT:String(port),JARVIS_CLOSE_MS:String(cutoff)},stdio:['ignore','pipe','pipe']});
    children.add(c);
    c.port=port;
    await new Promise((resolve,reject)=>{
      c.once('error',reject);
      c.once('exit',()=>reject(Error('service failed to start')));
      c.stdout.on('data',chunk=>{log+=chunk;if (chunk.toString().includes('ready')) resolve();});
      c.stderr.on('data',chunk=>{log+=chunk;});
    });
    return c;
  }
  const cli=async (...args)=>{
    const {stdout,stderr}=await promisify(execFile)(process.execPath,[admin,'--local',...args],{env,timeout:9000});
    log+=stdout+stderr;
  };
  const issue=async id=>{
    const file=join(dir,id+'.jarvis-host');
    await cli('issue',id,file);
    assert.equal(statSync(file).mode&0o077,0);
    const [format,url,token,deadline,tail]=readFileSync(file,'utf8').split('\n');
    assert.equal(format,'JARVIS-HOST-TEST-1');
    assert.equal(url,'https://'+domain+'/v1/transcribe');
    assert.ok(/^[a-f0-9]{64}$/.test(token) && tail==='');
    assert.ok(Number(deadline)>Date.now() && Number(deadline)<=Date.now()+300000);
    return token;
  };
  return {launch,stop,cli,issue,log:()=>log,bundlePath:id=>join(dir,id+'.jarvis-host')};
}

async function send(child,token,headers={},audio=wav()) {
  // Simulate the request presented after TLS termination.
  const {request}=await import('node:http');
  return new Promise((resolve,reject)=>{
    const req=request({host:'127.0.0.1',port:child.port,path:'/v1/transcribe',method:'POST',
      headers:{Host:domain,'X-Forwarded-Proto':'https','Content-Type':'audio/wav','X-Jarvis-Mode':'host-test',
        'Content-Length':audio.length,...(token?{Authorization:'Bearer '+token}:{}),...headers}},res=>{
      let body='';
      res.setEncoding('utf8');
      res.on('data',chunk=>{body+=chunk;});
      res.on('end',()=>{if (res.statusCode===200 && body!=='ホスト中継のテスト応答です。') reject(Error('unexpected body'));
        else resolve(res.statusCode);});
    });
    req.on('error',reject);
    req.end(audio);
  });
}

test('operator CLI waits for delayed stdin and rejects malformed or oversized input before fetch',
  {timeout:30000},async t=>{
    const f=await fakeStore(t);
    const h=await harness(t,f.port);
    // Only the local REST double can receive a request. Strip even the dummy credential.
    const transport='data:text/javascript,'+encodeURIComponent(`
      const localFetch=globalThis.fetch;
      globalThis.fetch=(url,options)=>{
        console.log('request');
        const base='https://firestore.googleapis.com/v1/';
        if (!url.startsWith(base) || options.headers.Authorization!=='Bearer dummy-operator' ||
            options.redirect!=='error') throw Error('unexpected request');
        return localFetch('http://127.0.0.1:${f.port}/v1/'+url.slice(base.length),{
          ...options,headers:{'Content-Type':'application/json'}
        });
      };
      console.log('ready');
    `);
    async function pipe(args,first,last,expectedRequests) {
      const child=spawn(process.execPath,['--import',transport,admin,'--cloud',...args],{
        env:{JARVIS_PROJECT:project,JARVIS_TRIAL:trial},timeout:10000,stdio:'pipe'});
      const done=once(child,'close');
      let out='',err='';
      child.stdout.on('data',c=>out+=c);
      child.stderr.on('data',c=>err+=c);
      child.stdin.on('error',e=>{if (e.code!=='EPIPE') throw e;});
      // Delay both writes until after the CLI has had time to start reading.
      child.stdout.once('data',()=>{
        setTimeout(()=>child.stdin.write(first),60);
        setTimeout(()=>child.stdin.end(last),120);
      });
      const [code]=await done;
      assert.equal(code,expectedRequests ? 0 : 1);
      assert.equal(out,'ready\n'+'request\n'.repeat(expectedRequests));
      if (expectedRequests) assert.equal(err,'');
      else assert.match(err,/^Trial operation failed\.[^\n]*\n$/);
      assert.ok(!err.includes('dummy-operator'));
    }
    const init=['init','https://'+domain];
    await pipe(init,'dummy-','operator\r\n',1);
    const file=h.bundlePath('aura');
    await pipe(['issue','aura',file],'dummy-','operator\n',3);
    assert.equal(statSync(file).mode&0o077,0);
    assert.ok(!readFileSync(file,'utf8').includes('dummy-operator'));
    await pipe(init,'','',0);
    await pipe(init,'dummy-operator\n','extra\n',0);
    await pipe(init,'x'.repeat(4096),'x'.repeat(4097),0);
    assert.equal(f.writes,2);
  });

test('Cloud Run CLI and Android 0.6 wire format, shared limit across restarts and racing replicas',
  {timeout:20000},async t=>{
    const f=await fakeStore(t);
    const h=await harness(t,f.port);
    await h.cli('init','https://'+domain);
    await assert.rejects(h.cli('init','https://'+domain));
    const alice=await h.issue('aura'),bob=await h.issue('second');
    const a=await h.launch(),b=await h.launch();
    const before=f.calls;
    assert.equal(await send(a,null),401);
    assert.equal(await send(a,alice,{'X-Forwarded-Proto':'http'}),403);
    assert.equal(await send(a,alice,{'X-Jarvis-Mode':'gemini'}),409);
    assert.equal(await send(a,alice,{'Content-Type':'text/plain'}),415);
    assert.equal(f.calls,before);
    assert.equal(await send(a,'a'.repeat(64)),401);
    assert.equal(await send(a,alice,{Host:'other.run.app'}),401);
    assert.equal(await send(a,alice,{},Buffer.alloc(46)),400);
    assert.equal(await send(a,alice),200);
    await h.cli('revoke','aura');
    assert.equal(await send(b,alice),401);
    await h.stop(a);
    const c=await h.launch();
    assert.equal(await send(c,alice),401);
    assert.equal(await send(c,bob),200);
    assert.equal(await send(b,bob),200);
    const writes=f.writes;
    f.block=true;
    assert.deepEqual((await Promise.all([send(b,bob),send(c,bob)])).sort(),[200,503]);
    assert.equal(f.writes,writes+1);
    assert.equal(await send(c,bob),429);
    for (const value of [alice,bob,'RIFF','ホスト中継のテスト応答です。',wav().toString('base64')]) {
      assert.ok(!JSON.stringify(f.doc).includes(value) && !h.log().includes(value));
    }
    await assert.rejects(h.cli('delete'));
    await h.cli('stop');
    assert.equal(await send(b,bob),410);
    await h.cli('delete');
    assert.equal(f.doc,null);
    assert.equal(await send(b,bob),503);
  });

test('storage outage, bad state and expiration reject before any successful charge',async t=>{
  const f=await fakeStore(t);
  const h=await harness(t,f.port);
  await h.cli('init','https://'+domain);
  const token=await h.issue('aura'),c=await h.launch();
  const writes=f.writes;
  const closed=await h.launch(Date.now()-1);
  const calls=f.calls;
  assert.equal(await send(closed,token),410);
  assert.equal(f.calls,calls);
  f.fail=true;
  assert.equal(await send(c,token),503);
  f.fail=false;
  const field=f.doc.fields.state;
  const state=JSON.parse(field.stringValue);
  field.stringValue='{}';
  assert.equal(await send(c,token),503);
  field.stringValue=JSON.stringify({...state,start:state.start-300001,deadline:state.deadline-300001});
  assert.equal(await send(c,token),410);
  assert.equal(f.writes,writes);
});

test('no credential or emulator fallback, no production upstream in the container',async()=>{
  assert.throws(()=>store({project,trial,emulator:'external.example:8080'}));
  assert.throws(()=>store({project:'production',trial,emulator:'127.0.0.1:8080'}));
  await assert.rejects(promisify(execFile)(process.execPath,[entry],{env:{PORT:'8080'}}));
  const docker=readFileSync(new URL('Dockerfile',import.meta.url),'utf8');
  assert.ok(!docker.includes('server.mjs') && !docker.includes('admin.mjs'));
  for (const file of ['cloud/run.mjs','cloud/firestore.mjs','wav.mjs'])
    assert.doesNotMatch(readFileSync(new URL(file,import.meta.url),'utf8'),/gemini|generativelanguage|GEMINI_API_KEY/i);
});

const emulatorPort=process.env.JARVIS_LOCAL_EMULATOR_PORT;
test('optional Firestore emulator: full disposable demo trial', {skip:!emulatorPort,timeout:30000},async t=>{
  assert.match(emulatorPort,/^[1-9][0-9]{0,4}$/);
  const h=await harness(t,emulatorPort,'demo-'+Date.now());
  await h.cli('init','https://'+domain);
  try {
    const token=await h.issue('sample');
    const c=await h.launch();
    assert.equal(await send(c,token),200);
    await h.cli('revoke','sample');
    assert.equal(await send(c,token),401);
  } finally {
    await h.cli('stop');
    await h.cli('delete');
  }
});

test('operator probe accepts only the approved origin and sends one synthetic clip',async()=>{
  const {probe}=await import('./cloud/probe.mjs');
  const {validWav}=await import('./wav.mjs');
  const url='https://'+domain;
  const bundle='JARVIS-HOST-TEST-1\n'+url+'/v1/transcribe\n'+'a'.repeat(64)+'\n'+(Date.now()+90000)+'\n';
  let count=0;
  const fake=async (target,init)=>{
    count++;
    assert.equal(target,url+'/v1/transcribe');
    assert.equal(init.headers['X-Jarvis-Mode'],'host-test');
    assert.equal(init.redirect,'error');
    assert.ok(validWav(init.body));
    return new Response('ホスト中継のテスト応答です。');
  };
  await assert.rejects(probe('https://other.run.app',bundle,fake));
  assert.equal(await probe(url,bundle,fake),200);
  assert.equal(count,1);
});

test('container entry point and probe CLI under isolated loopback transport', {timeout:15000},async t=>{
  const f=await fakeStore(t);
  const h=await harness(t,f.port);
  await h.cli('init','https://'+domain);
  await h.issue('probe');
  const origin='https://'+domain;
  const preload=source=>'data:text/javascript,'+encodeURIComponent(source);
  // Replace the two Google services in the child before importing the real entry point.
  // The process must request the correct PORT and bind address, but only loopback is opened.
  const transport=preload(`
    import {Server} from 'node:net';
    const listen=Server.prototype.listen;
    Server.prototype.listen=function(port,host,callback){
      if(host!=='0.0.0.0'||port!==8080) throw Error('wrong bind');
      return listen.call(this,0,'127.0.0.1',()=>{
        console.log(this.address().port);
        callback();
      });
    };
    const localFetch=globalThis.fetch;
    globalThis.fetch=async (url,options)=>{
      if(options.redirect!=='error') throw Error('redirect');
      if(url==='http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token'
          && options.headers['Metadata-Flavor']==='Google')
        return Response.json({access_token:'dummy-only'},{headers:{'Metadata-Flavor':'Google'}});
      const base='https://firestore.googleapis.com/v1/';
      if(!url.startsWith(base)||options.headers.Authorization!=='Bearer dummy-only') throw Error('unexpected request');
      return localFetch('http://127.0.0.1:${f.port}/v1/'+url.slice(base.length),{
        ...options,headers:{'Content-Type':'application/json'}
      });
    };
  `);
  const child=spawn(process.execPath,['--import',transport,entry],{
    env:{K_SERVICE:'fixture',K_REVISION:'test',PORT:'8080',JARVIS_PROJECT:project,
      JARVIS_TRIAL:trial,JARVIS_CLOSE_MS:String(Date.now()+60000)},stdio:['ignore','pipe','pipe']});
  try {
    const port=await new Promise((resolve,reject)=>{
      child.once('exit',()=>reject(Error('entry failed')));
      child.once('error',reject);
      child.stdout.once('data',chunk=>resolve(Number(chunk.toString().split('\n')[0])));
    });
    assert.ok(Number.isInteger(port)&&port>0);
    const localProxy=preload(`
      import {request} from 'node:http';
      globalThis.fetch=async (url,options)=>{
        if(url!=='${origin}/v1/transcribe'||options.redirect!=='error') throw Error('unexpected destination');
        return new Promise((resolve,reject)=>{
          const req=request({host:'127.0.0.1',port:${port},path:'/v1/transcribe',method:options.method,
            headers:{...options.headers,'Content-Length':options.body.length,Host:'${domain}','X-Forwarded-Proto':'https'}},
            res=>{let text='';res.setEncoding('utf8');res.on('data',c=>{text+=c;});
              res.on('end',()=>resolve(new Response(text,{status:res.statusCode})));});
          req.on('error',reject);
          req.end(options.body);
        });
      };
    `);
    const smoke=()=>promisify(execFile)(process.execPath,['--import',localProxy,
      fileURLToPath(new URL('./cloud/probe.mjs',import.meta.url)),'--cloud',origin,h.bundlePath('probe')],
      {env:{},timeout:5000});
    assert.equal((await smoke()).stdout.trim(),'Host test HTTP 200');
    await h.cli('revoke','probe');
    await assert.rejects(smoke(),e=>e.code===1 && e.stdout.trim()==='Host test HTTP 401');
    await h.cli('stop');
    await h.cli('delete');
  } finally { await h.stop(child); }
});

test('missing, malformed or overly distant absolute cutoff prevents starting',async()=>{
  const {start}=await import('./cloud/run.mjs');
  const env={JARVIS_PROJECT:project,JARVIS_TRIAL:trial,PORT:'8080',FIRESTORE_EMULATOR_HOST:'127.0.0.1:8081'};
  for (const value of [undefined,'NaN','0',String(Date.now()+3600000)])
    assert.throws(()=>start({...env,JARVIS_CLOSE_MS:value},['--local']),/shutdown time/);
});

// Spawn both real voice CLIs. Replace only the three outbound destinations and
// the listener address before the entry modules load. No credentials inherited.
async function voiceFixture(t,personal=false) {
  const id='voice-local-test';
  const f=await fakeStore(t,personal?'/jarvisPersonal/owner-v1':'/jarvisVoiceTrials/'+id);
  const dir=mkdtempSync(join(tmpdir(),'jarvis-voice-'));
  const children=[];
  const name=personal?'personal':'voice';
  const voice=fileURLToPath(new URL('./cloud/'+name+'.mjs',import.meta.url));
  const operator=fileURLToPath(new URL('./cloud/'+name+'-admin.mjs',import.meta.url));
  const env=personal?{JARVIS_PROJECT:project,JARVIS_PERSONAL_URL:'https://'+domain,
    FIXTURE_MS:String(Date.UTC(2026,11,12,14,50))}:{JARVIS_PROJECT:project,JARVIS_TRIAL:id};
  const base={...env,K_SERVICE:'fixture',K_REVISION:'fixture-1',PORT:'8080'};
  const runtime=personal?{...base,JARVIS_ENABLE_PERSONAL:'vertex-gemini-3.5-transcribe-global'}:{...base,
    JARVIS_CLOSE_MS:String(Date.now()+120000),JARVIS_ENABLE_TRANSCRIBE:'gemini-3.5-transcribe',
    JARVIS_VOICE_API_KEY:'dummy-provider-only'};
  const payload='音声を下書きに追加します。';
  const state=()=>JSON.parse(f.doc.fields.state.stringValue);
  const api={calls:[],mode:'ok',log:'',unexpected:0};
  const speechPath='/v1/projects/'+project+'/locations/global/publishers/google/models/gemini-3.5-transcribe:generateContent';
  const speechUrl='https://aiplatform.googleapis.com'+speechPath;
  const editPath='/v1/projects/'+project+'/locations/global/publishers/google/models/gemini-3.5-flash-lite:generateContent';
  const editUrl='https://aiplatform.googleapis.com'+editPath;
  const fake=createServer(async(req,res)=>{
    if (personal && (req.method!=='POST' || (req.url!==speechPath && req.url!==editPath) ||
          req.headers.authorization!=='Bearer dummy-service' || req.headers['content-type']!=='application/json')) {
      api.unexpected++;
      return res.writeHead(403).end();
    }
    let body='';
    for await (const part of req) body+=part;
    api.calls.push({path:req.url,remaining:state().remaining,used:state().used,body:JSON.parse(body)});
    if (api.mode==='block') {
      api.arrived();
      await new Promise(resolve=>{api.release=resolve;res.once('close',()=>{api.disconnected?.();resolve();});});
    }
    if (api.mode==='error') return res.writeHead(503).end('sensitive provider error');
    if (api.mode==='oversize') return res.end('x'.repeat(65537));
    if (personal) {
      if (api.mode==='denied') return res.writeHead(403).end('sensitive provider error');
      if (api.mode==='redirect') return res.writeHead(307,{Location:'/unexpected'}).end();
      if (api.mode==='broken') return res.end('{');
      if (api.mode==='custom') return res.end(JSON.stringify(api.response));
      if (req.url===editPath) {
        return res.end(JSON.stringify(api.editResponse ?? {candidates:[{finishReason:'STOP',content:{role:'model',parts:[
          {text:JSON.stringify({status:'no_change',message:'変更は不要です',patches:[]})},
        ]}}]}));
      }
      return res.end(JSON.stringify({candidates:[{finishReason:'STOP',content:{role:'model',parts:[
        {text:'音声を'}, {audioTranscription:{text:'下書きに追加します。'}},
      ]}}]}));
    }
    res.end(JSON.stringify({status:'completed',steps:[{type:'model_output',content:[{type:'text',text:payload}]}]}));
  });
  const port=await listen(fake);
  t.after(async()=>{
    for (const c of children) if (c.exitCode===null && c.signalCode===null) c.kill('SIGKILL');
    fake.close();fake.closeAllConnections();
    rmSync(dir,{recursive:true,force:true});
    assert.equal(api.unexpected,0,'no unexpected upstream, invalid IAM or legacy fallback');
  });
  const transport='data:text/javascript,'+encodeURIComponent(`
    import {Server} from 'node:net';
    if(process.env.FIXTURE_MS) Date.now=()=>Number(process.env.FIXTURE_MS);
    const bind=Server.prototype.listen;
    Server.prototype.listen=function(port,host,cb){
      if(port!==8080 || host!=='0.0.0.0') throw Error('unexpected bind');
      return bind.call(this,0,'127.0.0.1',()=>{console.log(this.address().port);cb();});
    };
    const local=globalThis.fetch;
    globalThis.fetch=async(url,opts)=>{
      if(opts.redirect!=='error') throw Error('redirect allowed');
      if(url==='http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token'
          && opts.headers['Metadata-Flavor']==='Google')
        return Response.json({access_token:process.env.FIXTURE_NO_IAM?'':'dummy-service'},{headers:{'Metadata-Flavor':'Google'}});
      const fs='https://firestore.googleapis.com/v1/';
      const headers={'Content-Type':'application/json'};
      if(url.startsWith(fs)&&opts.headers.Authorization==='Bearer '+(process.env.K_SERVICE?'dummy-service':'dummy-admin'))
        return local('http://127.0.0.1:${f.port}/v1/'+url.slice(fs.length),{...opts,headers});
      if(${personal}) {
        if((url===${JSON.stringify(speechUrl)} || url===${JSON.stringify(editUrl)}) && opts.signal instanceof AbortSignal &&
           Object.keys(opts.headers).sort().join(',')==='Authorization,Content-Type')
          return local('http://127.0.0.1:${port}'+new URL(url).pathname,opts);
        return local('http://127.0.0.1:${port}/unexpected');
      }
      if(url==='https://generativelanguage.googleapis.com/v1beta/interactions' &&
        opts.method==='POST' && opts.headers['x-goog-api-key']==='dummy-provider-only' &&
        opts.headers['Api-Revision']==='2026-05-20')
        return local('http://127.0.0.1:${port}/', {...opts,headers});
      throw Error('unexpected destination');
    };
  `);
  const cli=async(...args)=>{
    const c=spawn(process.execPath,['--import',transport,operator,'--cloud',...args],{env,timeout:9000});
    const done=once(c,'close');
    c.stdout.on('data',s=>api.log+=s); c.stderr.on('data',s=>api.log+=s);
    c.stdin.end('dummy-admin\n');
    return (await done)[0];
  };
  async function issue(label) {
    const file=join(dir,label+'.jarvis-voice');
    assert.equal(await cli('issue',label,file),0);
    const [format,url,token,deadline,tail]=readFileSync(file,'utf8').split('\n');
    assert.equal(statSync(file).mode&0o077,0);
    assert.equal(format,'JARVIS-CLOUD-VOICE-1');
    assert.equal(url,'https://'+domain+'/v1/voice');
    assert.equal(tail,'');
    assert.equal(+deadline,state().deadline);
    assert.match(token,/^[a-f0-9]{64}$/);
    return token;
  }
  async function launch(extra={}) {
    const c=spawn(process.execPath,['--import',transport,voice],{env:{...runtime,...extra},stdio:['ignore','pipe','pipe']});
    children.push(c);
    c.stderr.on('data',s=>api.log+=s);
    c.port=await new Promise((resolve,reject)=>{
      c.once('exit',()=>reject(Error('voice entry failed')));
      c.stdout.once('data',s=>resolve(Number(s.toString().split('\n')[0])));
    });
    c.stdout.on('data',s=>api.log+=s);
    return c;
  }
  async function send(c,token,{headers={},path=personal?'/v1/personal/voice':'/v1/voice',body=wav(),signal}={}) {
    const {request}=await import('node:http');
    return new Promise((resolve,reject)=>{
      const req=request({host:'127.0.0.1',port:c.port,path,method:'POST',signal,headers:{
        Host:domain,'X-Forwarded-Proto':'https','X-Jarvis-Mode':personal?'personal-voice-vertex-v1':'cloud-voice','Content-Type':'audio/wav',
        'Content-Length':body.length,...(token?{Authorization:'Bearer '+token}:{}),...headers}},res=>{
        let text='';
        res.setEncoding('utf8');
        res.on('data',s=>text+=s);
        res.on('end',()=>{if(text!==(res.statusCode===200?payload:res.statusCode===204?'':'rejected')) reject(Error('unexpected reply'));
          else resolve(res.statusCode);});
      });
      req.on('error',reject); req.end(body);
    });
  }
  async function sendEdit(c,token,jsonBody,{headers={},path='/v1/personal/edit',signal}={}) {
    const {request}=await import('node:http');
    const body=Buffer.from(typeof jsonBody==='string'?jsonBody:JSON.stringify(jsonBody),'utf8');
    return new Promise((resolve,reject)=>{
      const req=request({host:'127.0.0.1',port:c.port,path,method:'POST',signal,headers:{
        Host:domain,'X-Forwarded-Proto':'https','X-Jarvis-Mode':'personal-edit-vertex-v1','Content-Type':'application/json',
        'Content-Length':body.length,...(token?{Authorization:'Bearer '+token}:{}),...headers}},res=>{
        let text='';
        res.setEncoding('utf8');
        res.on('data',s=>text+=s);
        res.on('end',()=>resolve({status:res.statusCode,text}));
      });
      req.on('error',reject); req.end(body);
    });
  }
  if(personal) {
    assert.equal(await cli('init'),0);
    return {f,api,cli,launch,send,sendEdit,state,payload,voice,runtime,transport,now:+env.FIXTURE_MS};
  }
  assert.equal(await cli('init','https://'+domain),0);
  const token=await issue('aura');
  return {f,api,cli,issue,launch,send,token,state,payload,voice,runtime,transport};
}

test('cloud voice: distinct enrollment and mode, four committed attempts across restarts and replicas',
  {timeout:30000},async t=>{
    const {api,cli,launch,send,token,state,payload,f,voice,runtime,transport}=await voiceFixture(t);
    for(const bad of [{JARVIS_ENABLE_TRANSCRIBE:''},{JARVIS_VOICE_API_KEY:''},
      {FIRESTORE_EMULATOR_HOST:'127.0.0.1:8081'},{JARVIS_TRIAL:trial},{JARVIS_CLOSE_MS:''}])
      await assert.rejects(promisify(execFile)(process.execPath,['--import',transport,voice],
        {env:{...runtime,...bad},timeout:3000}),e=>e.code===1);
    assert.equal(await cli('init','https://'+domain),1);
    const a=await launch();
    assert.equal(await send(a,null),401);
    assert.equal(await send(a,'0'.repeat(64)),401);
    assert.equal(await send(a,token,{path:'/v1/transcribe'}),404);
    for(const [headers,status] of [[{'X-Jarvis-Mode':'host-test'},409],[{Host:'other.run.app'},401],
      [{'X-Forwarded-Proto':'http'},403],[{'Content-Type':'text/plain'},415]])
      assert.equal(await send(a,token,{headers}),status);
    assert.equal(await send(a,token,{body:Buffer.alloc(46)}),400);
    assert.equal(await send(a,token,{headers:{'Content-Length':768046}}),413);
    assert.equal(api.calls.length,0);
    assert.equal(state().remaining,4);
    assert.equal(await send(a,token),200);
    assert.deepEqual(api.calls[0].body,{model:'models/gemini-3.5-transcribe',store:false,
      input:[{type:'audio',mime_type:'audio/wav',data:wav().toString('base64')}],
      generation_config:{transcription_config:{language_codes:['ja-JP'],mode:{type:'verbatim'},custom_vocabulary:['ジャービス']}}});
    api.mode='error';
    assert.equal(await send(a,token),502);
    api.mode='oversize';
    assert.equal(await send(a,token),502);
    const exited=once(a,'exit'); a.kill(); await exited;
    const b=await launch(),c=await launch();
    api.mode='ok'; f.block=true;
    assert.deepEqual((await Promise.all([send(b,token),send(c,token)])).sort(),[200,503]);
    assert.equal(await send(b,token),429);
    assert.deepEqual(api.calls.map(x=>x.remaining),[3,2,1,0]);
    assert.equal(await cli('stop'),0);
    assert.equal(await cli('delete'),1);
    assert.equal(await cli('init','https://'+domain),1);
    for (const value of [token,payload,'dummy-provider-only','dummy-admin','dummy-service',
      'sensitive provider error',wav().toString('base64')])
      assert.ok(!api.log.includes(value) && !JSON.stringify(f.doc).includes(value));
  });

test('cloud voice: expiry, store failure, lost acknowledgement, revocation, cancellation and stop',
  {timeout:30000},async t=>{
    const {api,f,state,cli,issue,launch,send,token}=await voiceFixture(t);
    const expired=await launch({JARVIS_CLOSE_MS:String(Date.now()-1)});
    assert.equal(await send(expired,token),410);
    const a=await launch();
    f.fail=true;
    assert.equal(await send(a,token),503);
    f.fail=false;f.lostAck=true;
    assert.equal(await send(a,token),503);
    assert.equal(state().remaining,3);
    assert.equal(api.calls.length,0);
    f.lostAck=false; api.mode='block';
    let arrived=new Promise(resolve=>api.arrived=resolve);
    const pending=send(a,token);
    await arrived;
    assert.equal(await cli('revoke','aura'),0);
    api.release();
    assert.equal(await pending,401);
    assert.equal(await send(a,token),401);
    const other=await issue('other');
    const controller=new AbortController();
    arrived=new Promise(resolve=>api.arrived=resolve);
    const disconnected=new Promise(resolve=>api.disconnected=resolve);
    const cancelled=send(a,other,{signal:controller.signal});
    await arrived;
    controller.abort();
    await assert.rejects(cancelled);
    await disconnected;
    const b=await launch();
    arrived=new Promise(resolve=>api.arrived=resolve);
    const stopped=send(b,other);
    await arrived;
    assert.equal(await cli('stop'),0);
    api.release();
    assert.equal(await stopped,410);
    assert.equal(await send(b,other),410);
    assert.equal(api.calls.length,3);
    assert.equal(state().remaining,0);
  });

async function tlsProxy(t,child) {
    const https=await import('node:https');
    const http=await import('node:http');
    const pem=spawnSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-days','1',
      '-subj','/CN='+domain,'-addext','subjectAltName=DNS:'+domain,'-keyout','-','-out','-'],
      {encoding:'utf8',timeout:5000});
    assert.equal(pem.status,0);
    const split=pem.stdout.indexOf('-----BEGIN CERTIFICATE-----');
    assert.ok(split>0);
    const cert=pem.stdout.slice(split);
    const proxy=https.createServer({key:pem.stdout.slice(0,split),cert},(req,res)=>{
      const relay=http.request({host:'127.0.0.1',port:child.port,path:req.url,method:req.method,
        headers:{...req.headers,'x-forwarded-proto':'https'}},reply=>{
        res.writeHead(reply.statusCode,reply.headers);
        reply.pipe(res);
      });
      relay.on('error',()=>res.destroy());
      req.pipe(relay);
    });
    const port=await listen(proxy);
    t.after(()=>{proxy.close();proxy.closeAllConnections();});
    function upload(trust,credential,{path='/v1/voice',headers={},body:audio=wav()}={}) {
      return new Promise((resolve,reject)=>{
        const req=https.request({host:'127.0.0.1',port,servername:domain,ca:trust,agent:false,
          method:'POST',path,headers:{Host:domain,'X-Jarvis-Mode':'cloud-voice',
            'Content-Type':'audio/wav','Content-Length':audio.length,...headers,
            ...(credential ? {Authorization:'Bearer '+credential} : {})}},res=>{
          let text='';
          res.setEncoding('utf8');
          res.on('data',part=>text+=part);
          res.on('end',()=>resolve([res.statusCode,text]));
        });
        req.on('error',reject);
        req.end(audio);
      });
    }
    return {upload,cert};
}

test('cloud voice HTTPS termination: trust, device bearer, transcript and expiry during recognition',
  {timeout:20000},async t=>{
    const {api,f,launch,token,state,payload}=await voiceFixture(t);
    const {upload,cert}=await tlsProxy(t,await launch());
    await assert.rejects(upload(undefined,token),e=>e.code==='DEPTH_ZERO_SELF_SIGNED_CERT');
    assert.deepEqual(await upload(cert,null),[401,'rejected']);
    assert.equal(api.calls.length,0);
    assert.deepEqual(await upload(cert,token),[200,payload]);
    api.mode='block';
    const arrived=new Promise(resolve=>api.arrived=resolve);
    const pending=upload(cert,token);
    await arrived;
    const s=state();
    f.doc.fields.state.stringValue=JSON.stringify({...s,start:s.start-300001,deadline:s.deadline-300001});
    api.release();
    assert.deepEqual(await pending,[410,'rejected']);
    assert.deepEqual(await upload(cert,token),[410,'rejected']);
    assert.deepEqual(api.calls.map(x=>x.remaining),[3,2]);
  });

// Independent client implementation of the public confirmation code. Only the
// commitment is given to the operator. Neither secret appears in a command line.
function pairClient(now) {
  const sha=x=>createHash('sha256').update(x).digest('hex');
  const secret=randomBytes(32).toString('hex'),token=randomBytes(32).toString('hex');
  const device=sha('jarvis-device-v1\n'+token);
  const until=String(now+300000);
  const proof=sha(['jarvis-pair-v1','https://'+domain,until,secret,device].join('\n'));
  const request={path:'/v1/personal/register',body:Buffer.from(device),headers:{
    'Content-Type':'text/plain','X-Jarvis-Mode':'personal-enroll','X-Jarvis-Expires':until}};
  return {secret,token,ticket:until+'.'+proof,request};
}

test('personal: only an approved, short-lived proof enrolls once, including a race and restart',
  {timeout:60000},async t=>{
    const {now,cli,api,f,launch,send,voice,runtime,transport,state,payload}=await voiceFixture(t,true);
    for(const bad of [{JARVIS_ENABLE_PERSONAL:''},{JARVIS_PERSONAL_API_KEY:''},{JARVIS_PROJECT:''},
      {JARVIS_ENABLE_PERSONAL:'gemini-3.5-transcribe'},{JARVIS_ENABLE_PERSONAL:'chirp_2-asia-southeast1'},{JARVIS_PERSONAL_API_KEY:'dummy-provider-only'},
      {GEMINI_API_KEY:'dummy-provider-only'},{JARVIS_VOICE_API_KEY:'dummy-provider-only'},
      {JARVIS_PERSONAL_URL:'http://bad.run.app'},{JARVIS_TRIAL:'voice-local-test'},{FIRESTORE_EMULATOR_HOST:'127.0.0.1:8081'}])
      await assert.rejects(promisify(execFile)(process.execPath,['--import',transport,voice],
        {env:{...runtime,...bad},timeout:6000}),e=>e.code===1);
    assert.equal(await cli('init'),1);
    const a=await launch(),b=await launch();
    const d=pairClient(now),other=pairClient(now);
    assert.equal(await send(a,null),401);
    assert.equal(await send(a,null,d.request),401);
    assert.equal(await send(a,d.secret,d.request),401);
    assert.equal(await send(a,d.token),401);
    assert.equal(await cli('approve','aura',d.ticket),0);
    assert.equal(await cli('approve','other',d.ticket),1);
    assert.equal(await send(a,d.secret,other.request),401);
    assert.equal(await send(a,d.secret,{...d.request,headers:{...d.request.headers,'X-Forwarded-Proto':'http'}}),403);
    assert.equal(await send(a,d.secret,{...d.request,headers:{...d.request.headers,Host:'wrong.run.app'}}),401);
    const expired=await launch({FIXTURE_MS:String(now+300000)});
    assert.equal(await send(expired,d.secret,d.request),410);
    f.block=true;
    assert.deepEqual((await Promise.all([send(a,d.secret,d.request),send(b,d.secret,d.request)])).sort(),[204,503]);
    assert.equal(await send(a,d.secret,d.request),401);
    assert.equal(await send(b,d.secret),401);
    assert.equal(await send(a,d.token,{path:'/v1/voice'}),404);
    assert.equal(await send(a,d.token,{headers:{'X-Jarvis-Mode':'cloud-voice'}}),409);
    assert.equal(await send(a,d.token,{headers:{'X-Jarvis-Mode':'personal-voice'}}),409);
    assert.equal(state().used,0);
    assert.equal(await send(a,d.token,{body:Buffer.alloc(46)}),400);
    assert.equal(api.calls.length,0);
    // A new process, after the pairing deadline, still accepts the protected device secret.
    assert.equal(await send(expired,d.token),200);
    assert.equal(state().used,1);
    assert.equal(api.calls.length,1);
    assert.deepEqual(api.calls[0].body,{
      contents:[{role:'user',parts:[{inlineData:{mimeType:'audio/wav',data:wav().toString('base64')}}]}],
      generationConfig:{audioTranscriptionConfig:{
        languageCodes:['ja-JP'],customVocabulary:['ジャービス'],
      }},
    });
    assert.equal(await cli('revoke','aura'),0);
    assert.equal(await cli('approve','aura',d.ticket),1);
    assert.equal(await send(a,d.token),401);
    for(const marker of [d.secret,d.token,payload,'dummy-provider-only','dummy-admin','dummy-service',wav().toString('base64')])
      assert.ok(!api.log.includes(marker) && !JSON.stringify(f.doc).includes(marker));
  });

test('personal HTTPS: one device can use 60 daily clips and clip 61 never reaches Gemini',
  {timeout:60000},async t=>{
    const {now,cli,api,launch,state,payload}=await voiceFixture(t,true);
    const {cert,upload}=await tlsProxy(t,await launch());
    const d=pairClient(now);
    assert.equal(await cli('approve','aura',d.ticket),0);
    assert.deepEqual(await upload(cert,d.secret,d.request),[204,'']);
    const request={path:'/v1/personal/voice',headers:{'X-Jarvis-Mode':'personal-voice-vertex-v1'}};
    for (let clip=1;clip<=60;clip++) {
      assert.deepEqual(await upload(cert,d.token,request),[200,payload]);
      assert.equal(api.calls.length,clip);
      assert.equal(api.calls.at(-1).used,clip);
    }
    assert.deepEqual(await upload(cert,d.token,request),[429,'rejected']);
    assert.equal(api.calls.length,60);
    assert.equal(state().devices.aura.used,60);
    assert.equal(state().used,60);
  });

test('personal: per-device and aggregate JST limits survive re-enrollment, lost ack, replicas and restarts',
  {timeout:60000},async t=>{
    const {now,cli,api,f,launch,send,state}=await voiceFixture(t,true);
    const a=await launch();
    async function enroll(id) {
      const d=pairClient(now);
      assert.equal(await cli('approve',id,d.ticket),0);
      assert.equal(await send(a,d.secret,d.request),204);
      return d.token;
    }
    const one=await enroll('aura'),two=await enroll('second');
    api.mode='error';
    assert.equal(await send(a,one),502);
    assert.equal(api.calls.length,1);
    api.mode='ok';
    for(let i=1;i<30;i++) assert.equal(await send(a,one),200);
    assert.equal(await cli('revoke','aura'),0);
    const replacement=await enroll('aura');
    const exit=once(a,'exit');a.kill();await exit;
    const b=await launch(),c=await launch();
    assert.equal(await send(b,one),401);
    assert.equal(state().devices.aura.used,30);
    for(let i=0;i<29;i++) assert.equal(await send(b,two),200);
    assert.equal(state().used,59);
    // Two devices on different replicas read the same final available slot.
    f.block=true;
    const race=await Promise.all([send(b,replacement),send(c,two)]);
    assert.deepEqual([...race].sort(),[200,503]);
    assert.equal(state().used,60);
    assert.equal(state().devices.aura.used,30+Number(race[0]===200));
    assert.equal(state().devices.second.used,29+Number(race[1]===200));
    assert.equal(await send(b,replacement),429);
    assert.equal(await send(c,two),429);
    assert.deepEqual(api.calls.map(x=>x.used),Array.from({length:60},(_,i)=>i+1));
    assert.equal(await cli('stop'),0);
    assert.equal(await cli('resume'),0);
    assert.equal(await send(b,two),429);
    const next=await launch({FIXTURE_MS:String(now+600000)});
    f.lostAck=true;
    assert.equal(await send(next,two),503);
    f.lostAck=false;
    assert.equal(api.calls.length,60);
    assert.equal(state().used,1);
    assert.equal(await send(c,two),410); // clock rollback cannot reset counters
    assert.equal(await send(next,replacement),200);
    assert.equal(state().used,2);
    assert.equal(api.calls.length,61);
    assert.ok(!api.log.includes('sensitive provider error'));
  });

test('personal: hot revoke, stop during recognition, cancellation and unavailable or inconsistent state fail closed',
  {timeout:60000},async t=>{
    const {now,cli,api,f,launch,send,state}=await voiceFixture(t,true);
    const a=await launch(),b=await launch();
    const d=pairClient(now),second=pairClient(now);
    for(const [label,client] of [['aura',d],['second',second]]) {
      assert.equal(await cli('approve',label,client.ticket),0);
      assert.equal(await send(a,client.secret,client.request),204);
    }
    f.fail=true;
    assert.equal(await send(a,d.token),503);
    f.fail=false;
    const saved=f.doc.fields.state.stringValue;
    f.doc.fields.state.stringValue=JSON.stringify({...state(),used:9});
    assert.equal(await send(a,d.token),503);
    f.doc.fields.state.stringValue=saved;
    assert.equal(api.calls.length,0);
    api.mode='block';
    let arrived=new Promise(resolve=>api.arrived=resolve);
    const revoked=send(a,d.token);
    await arrived;
    assert.equal(await send(a,second.token),429);
    assert.equal(await cli('revoke','aura'),0);
    api.release();
    assert.equal(await revoked,401);
    const controller=new AbortController();
    arrived=new Promise(resolve=>api.arrived=resolve);
    const disconnected=new Promise(resolve=>api.disconnected=resolve);
    const cancelled=send(a,second.token,{signal:controller.signal});
    await arrived;
    controller.abort();
    await assert.rejects(cancelled);
    await disconnected;
    arrived=new Promise(resolve=>api.arrived=resolve);
    const pending=send(b,second.token);
    await arrived;
    assert.equal(await cli('stop'),0);
    assert.equal(await send(a,second.token),410);
    assert.equal(await cli('resume'),0);
    api.release();
    assert.equal(await pending,410);
    assert.equal(api.calls.length,3);
    assert.equal(state().used,3);
  });

test('personal HTTPS: registration, recognition after pairing expiration, and individual revocation',
  {timeout:20000},async t=>{
    const {now,launch,api,cli,payload}=await voiceFixture(t,true);
    const device=pairClient(now);
    const registration=await tlsProxy(t,await launch());
    assert.equal(await cli('approve','aura',device.ticket),0);
    await assert.rejects(registration.upload(undefined,device.secret,device.request),
      e=>e.code==='DEPTH_ZERO_SELF_SIGNED_CERT');
    assert.deepEqual(await registration.upload(registration.cert,device.secret,device.request),[204,'']);
    assert.deepEqual(await registration.upload(registration.cert,device.secret,device.request),[401,'rejected']);
    const {cert,upload}=await tlsProxy(t,await launch({FIXTURE_MS:String(now+360000)}));
    const request={path:'/v1/personal/voice',headers:{'X-Jarvis-Mode':'personal-voice-vertex-v1'}};
    assert.deepEqual(await upload(cert,device.token,request),[200,payload]);
    assert.equal(await cli('revoke','aura'),0);
    assert.deepEqual(await upload(cert,device.token,request),[401,'rejected']);
    assert.equal(api.calls.length,1);
  });

test('personal: Android pairing vector, cancelled approvals and hard deadline',async()=>{
  const {initialState,operate,redeem,personalAccess}=await import('./cloud/personal-policy.mjs');
  // Same synthetic values as PersonalVoiceTest. No real device is involved.
  const url='https://voice-test.run.app', now=1800000000000;
  const ticket='1800000300000.aa6a4167c6983598779a8ecfeb6f9e7e969f3ac1653d971b47aced8aeb642e2f';
  const device='8b556f7c96f2afd434416cedfd4b4d26ec98e9101f3180c5ead6a0399ddeb4c9';
  const approve=(s,t)=>operate(s,['approve','aura',ticket],t);
  const exchange=s=>redeem(s,url,'a'.repeat(64),device,ticket.slice(0,13),now+1);
  const s=initialState(url);
  assert.equal(approve(s,now-1),409);
  assert.equal(approve(s,now+300000),409);
  assert.equal(approve(s,now),200);
  assert.equal(exchange(s),200);
  assert.equal(personalAccess(s,url,'b'.repeat(64)).status,200);
  for (const action of [['revoke','aura'],['stop']]) {
    const cancelled=initialState(url);
    assert.equal(approve(cancelled,now),200);
    assert.equal(operate(cancelled,action,now),200);
    if (action[0]==='stop') assert.equal(operate(cancelled,['resume'],now),200);
    assert.equal(approve(cancelled,now),409);
    assert.equal(exchange(cancelled),401);
    assert.equal(cancelled.used,0);
  }
});

test('personal: invalid Google Cloud Gemini responses never return partial commands, retry or switch provider',
  {timeout:30000},async t=>{
    const {now,cli,api,launch,send,state,f}=await voiceFixture(t,true);
    const a=await launch(),d=pairClient(now);
    assert.equal(await cli('approve','aura',d.ticket),0);
    assert.equal(await send(a,d.secret,d.request),204);
    const noIdentity=await launch({FIXTURE_NO_IAM:'1'});
    assert.equal(await send(noIdentity,d.token),503);
    assert.equal(api.calls.length,0);
    assert.equal(state().used,0);
    const command='ジャービス、確定';
    const candidate=(parts,finishReason='STOP')=>({finishReason,content:{role:'model',parts}});
    const result=(...parts)=>({candidates:[candidate(parts)]});
    let expected=0;
    async function reject(mode,response) {
      api.mode=mode;
      api.response=response;
      assert.equal(await send(a,d.token),502);
      assert.equal(api.calls.length,++expected);
      assert.equal(state().used,expected);
    }
    for (const mode of ['error','denied','redirect','broken','oversize']) await reject(mode);
    for (const response of [null,{}, {candidates:[]},result({text:'  '}),
      result({text:command},{}), result({thought:true,text:command}),
      {...result({text:command}),error:{code:403}},
      {...result({text:command}),promptFeedback:{blockReason:'SAFETY'}},
      result({text:'あ'.repeat(4000)},{text:'い'}),
      result({text:'x\u0000'}),result({text:'\ud800'}),
      {candidates:[candidate([{text:command}],'MAX_TOKENS')]},
      {candidates:[candidate([{text:'通常の発話'}]),candidate([{text:command}])]},
      {results:[{alternatives:[{transcript:command}]}]},
      {status:'completed',steps:[{type:'model_output',content:[{type:'text',text:command}]}]}])
      await reject('custom',response);
    assert.equal(api.unexpected,0);
    for (const marker of [command,'sensitive provider error','dummy-service',d.token,wav().toString('base64')])
      assert.ok(!api.log.includes(marker) && !JSON.stringify(f.doc).includes(marker));
  });

test('serviceToken cache reuses token within safety margin, refreshes after expiry, and never caches failures',async()=>{
  const {createServiceTokenCache}=await import('./cloud/speech.mjs');
  let clock=1_000_000,calls=0,mode='ok';
  const getToken=createServiceTokenCache({
    now:()=>clock,
    fetchImpl:async(url,opts)=>{
      calls++;
      assert.equal(opts.redirect,'error');
      assert.equal(opts.headers['Metadata-Flavor'],'Google');
      if (mode==='fail') return new Response('denied',{status:500,headers:{'Metadata-Flavor':'Google'}});
      if (mode==='no-flavor') return Response.json({access_token:'tok-bad',expires_in:3600});
      if (mode==='empty') return Response.json({access_token:'',expires_in:3600},{headers:{'Metadata-Flavor':'Google'}});
      return Response.json({access_token:`tok-${calls}`,expires_in:300},{headers:{'Metadata-Flavor':'Google'}});
    },
  });
  mode='fail';
  await assert.rejects(getToken());
  mode='no-flavor';
  await assert.rejects(getToken());
  mode='empty';
  await assert.rejects(getToken());
  assert.equal(calls,3);

  mode='ok';
  assert.equal(await getToken(),'tok-4');
  clock+=239_000; // within 300-60=240s cache window
  assert.equal(await getToken(),'tok-4');
  assert.equal(calls,4);
  clock+=1_000; // hits safety margin at 240s
  assert.equal(await getToken(),'tok-5');
  assert.equal(calls,5);
});

test('personal: X-Jarvis-Vocabulary relays user dictionary terms with fixed trigger, validates strictly, and never logs terms',
  {timeout:30000},async t=>{
    const {parseVocabularyHeader}=await import('./cloud/speech.mjs');
    const {mergeVocabulary}=await import('./cloud/vertex-transcribe.mjs');
    const encode=arr=>Buffer.from(JSON.stringify(arr),'utf8').toString('base64url');
    assert.deepEqual(parseVocabularyHeader(undefined),[]);
    assert.deepEqual(parseVocabularyHeader([encode(['Vite','TypeScript','Vite'])]),['Vite','TypeScript']);
    assert.equal(parseVocabularyHeader([encode(['a']),encode(['b'])]),null); // duplicate header
    assert.equal(parseVocabularyHeader(['not-base64!!!']),null);
    assert.equal(parseVocabularyHeader([encode({a:1})]),null);
    assert.equal(parseVocabularyHeader([encode([''])]),null);
    assert.equal(parseVocabularyHeader([encode(['bad\nline'])]),null);
    assert.equal(parseVocabularyHeader([encode(['x'.repeat(61)])]),null);
    assert.equal(parseVocabularyHeader([encode(Array.from({length:51},(_,i)=>`t${i}`))]),null);
    assert.equal(parseVocabularyHeader(['A'.repeat(4097)]),null);
    assert.deepEqual(
      mergeVocabulary(['ジャービス','Vite','TypeScript','Vite']),
      ['ジャービス','Vite','TypeScript'],
    );
    assert.equal(mergeVocabulary(Array.from({length:60},(_,i)=>`term-${i}`)).length,50);
    assert.equal(mergeVocabulary(Array.from({length:60},(_,i)=>`term-${i}`))[0],'ジャービス');

    const {now,cli,api,launch,send,state,f}=await voiceFixture(t,true);
    const a=await launch(),d=pairClient(now);
    assert.equal(await cli('approve','aura',d.ticket),0);
    // Pairing must reject X-Jarvis-Vocabulary.
    assert.equal(await send(a,d.secret,{
      ...d.request,
      headers:{...d.request.headers,'X-Jarvis-Vocabulary':encode(['Vite'])},
    }),400);
    assert.equal(await send(a,d.secret,d.request),204);

    // Malformed / oversized / duplicate headers return 400 without consuming quota.
    for (const bad of ['!!!',encode('not-array'),encode(['bad\tterm']),'A'.repeat(4097),encode(['x'.repeat(61)])]) {
      assert.equal(await send(a,d.token,{headers:{'X-Jarvis-Vocabulary':bad}}),400);
    }
    assert.equal(await send(a,d.token,{headers:{'X-Jarvis-Vocabulary':[encode(['Vite']),encode(['Vue'])]}}),400);
    assert.equal(api.calls.length,0);
    assert.equal(state().used,0);

    // No header keeps default ['ジャービス'] (backward compatible with older APKs).
    assert.equal(await send(a,d.token),200);
    assert.deepEqual(api.calls[0].body.generationConfig.audioTranscriptionConfig.customVocabulary,['ジャービス']);

    // Valid header merges terms after 'ジャービス' and never leaks to logs or Firestore.
    const secretTerm='PrivateProjectXyz';
    assert.equal(await send(a,d.token,{
      headers:{'X-Jarvis-Vocabulary':encode(['Vite',secretTerm,'ジャービス','TypeScript','Vite'])},
    }),200);
    assert.deepEqual(
      api.calls[1].body.generationConfig.audioTranscriptionConfig.customVocabulary,
      ['ジャービス','Vite',secretTerm,'TypeScript'],
    );
    assert.equal(state().used,2);
    assert.ok(!api.log.includes(secretTerm));
    assert.ok(!JSON.stringify(f.doc).includes(secretTerm));
  });

test('personal: opt-in structured LLM edit validates strictly, shares quota/revocation, and stays disabled by default',
  {timeout:30000},async t=>{
    const {validateEditRequest,validateProposalObject}=await import('./cloud/vertex-edit.mjs');
    const docker=readFileSync(new URL('personal.Dockerfile',import.meta.url),'utf8');
    const ignore=readFileSync(new URL('personal.Dockerfile.dockerignore',import.meta.url),'utf8');
    assert.ok(docker.includes('cloud/vertex-edit.mjs'));
    assert.ok(ignore.includes('!cloud/vertex-edit.mjs'));

    // Unit-level validator edge cases (including UTF-16 surrogate pair boundary).
    const emojiDraft='😀タイプスクリプトとバイト';
    assert.equal(validateEditRequest({draft:'',instruction:'直して'}),null);
    assert.equal(validateEditRequest({draft:'a'.repeat(4001),instruction:'直して'}),null);
    assert.equal(validateEditRequest({draft:'あ',instruction:'い'.repeat(201)}),null);
    assert.equal(validateEditRequest({draft:'あ',instruction:'直して',extra:1}),null);
    assert.equal(validateEditRequest({draft:'あ\u0007',instruction:'直して'}),null);
    assert.ok(validateEditRequest({draft:'一行目\n二行目',instruction:'直して',vocabulary:['Vite']}));
    // Surrogate split rejected (index 1 splits 😀).
    assert.equal(validateProposalObject({
      status:'proposal',message:'bad',
      patches:[{start:0,end:1,original:'\ud83d',replacement:'X'}],
    },emojiDraft),null);
    // Overlapping patches rejected.
    assert.equal(validateProposalObject({
      status:'proposal',message:'overlap',
      patches:[
        {start:2,end:6,original:'タイプス',replacement:'Type'},
        {start:5,end:10,original:'スクリプト',replacement:'Script'},
      ],
    },emojiDraft),null);
    // Original mismatch rejected.
    assert.equal(validateProposalObject({
      status:'proposal',message:'mismatch',
      patches:[{start:2,end:5,original:'ちがう',replacement:'X'}],
    },emojiDraft),null);
    // Non-empty patches on clarify rejected.
    assert.equal(validateProposalObject({
      status:'clarify',message:'確認',
      patches:[{start:2,end:10,original:'タイプスクリプト',replacement:'TypeScript'}],
    },emojiDraft),null);

    const {now,cli,api,launch,send,sendEdit,state,f,voice,runtime,transport}=await voiceFixture(t,true);
    // Unexpected edit flag must fail startup closed.
    await assert.rejects(promisify(execFile)(process.execPath,['--import',transport,voice],
      {env:{...runtime,JARVIS_ENABLE_PERSONAL_EDIT:'unexpected-model'},timeout:3000}),e=>e.code===1);

    const disabled=await launch();
    const d=pairClient(now);
    assert.equal(await cli('approve','aura',d.ticket),0);
    assert.equal(await send(disabled,d.secret,d.request),204);
    // Disabled by default -> 404, zero quota burned.
    assert.equal((await sendEdit(disabled,d.token,{draft:'テスト',instruction:'簡潔にして'})).status,404);
    assert.equal(state().used,0);
    assert.equal(api.calls.length,0);

    // Enable opt-in structured edit on a new replica.
    const enabled=await launch({JARVIS_ENABLE_PERSONAL_EDIT:'vertex-gemini-3.5-flash-lite-global'});
    // Invalid payloads / headers return 400/409/415 before consuming quota.
    assert.equal((await sendEdit(enabled,d.token,'{not-json')).status,400);
    assert.equal((await sendEdit(enabled,d.token,{draft:'',instruction:'簡潔にして'})).status,400);
    assert.equal((await sendEdit(enabled,d.token,{draft:'テスト',instruction:'簡潔にして'},
      {headers:{'X-Jarvis-Vocabulary':'W10'}})).status,400);
    assert.equal((await sendEdit(enabled,d.token,{draft:'テスト',instruction:'簡潔にして'},
      {headers:{'X-Jarvis-Mode':'personal-voice-vertex-v1'}})).status,409);
    assert.equal((await sendEdit(enabled,d.token,{draft:'テスト',instruction:'簡潔にして'},
      {headers:{'Content-Type':'text/plain'}})).status,415);
    assert.equal(state().used,0);
    assert.equal(api.calls.length,0);

    // Valid proposal returns normalized sorted patches and consumes 1 shared daily slot.
    const secretDraft='秘密の下書きタイプスクリプトとバイト';
    const secretInstruction='技術用語を英語表記にして';
    const wrap=obj=>({candidates:[{finishReason:'STOP',content:{role:'model',parts:[{text:JSON.stringify(obj)}]}}]})
    api.editResponse=wrap({
      status:'proposal',
      message:'技術用語を英語表記に変換しました',
      patches:[
        {start:15,end:18,original:'バイト',replacement:'Vite'},
        {start:6,end:14,original:'タイプスクリプト',replacement:'TypeScript'},
      ],
    });
    const ok=await sendEdit(enabled,d.token,{draft:secretDraft,instruction:secretInstruction,vocabulary:['TypeScript','Vite']});
    assert.equal(ok.status,200);
    const parsed=JSON.parse(ok.text);
    assert.equal(parsed.status,'proposal');
    assert.equal(parsed.patches.length,2);
    assert.equal(parsed.patches[0].start,6);
    assert.equal(parsed.patches[1].start,15);
    assert.equal(state().used,1);
    assert.equal(api.calls[0].body.generationConfig.responseMimeType,'application/json');
    assert.ok(api.calls[0].body.generationConfig.responseSchema);

    // Clarify and no_change both pass through cleanly.
    api.editResponse=wrap({status:'clarify',message:'どちらを短くしますか？',patches:[]});
    const clarify=await sendEdit(enabled,d.token,{draft:secretDraft,instruction:'短くして'});
    assert.equal(clarify.status,200);
    assert.equal(JSON.parse(clarify.text).status,'clarify');
    assert.equal(state().used,2);

    // Malformed LLM output fails closed with 502 (after slot reservation).
    api.editResponse=wrap({
      status:'proposal',message:'bad',
      patches:[{start:0,end:3,original:'ちがう',replacement:'X'}],
    });
    assert.equal((await sendEdit(enabled,d.token,{draft:secretDraft,instruction:'直して'})).status,502);
    assert.equal(state().used,3);

    // Revoking device immediately rejects /v1/personal/edit with 401.
    assert.equal(await cli('revoke','aura'),0);
    assert.equal((await sendEdit(enabled,d.token,{draft:secretDraft,instruction:'直して'})).status,401);

    // Never leak draft, instruction, or token to logs or Firestore.
    for (const marker of [secretDraft,secretInstruction,d.token,'TypeScript','Vite']) {
      assert.ok(!api.log.includes(marker));
      assert.ok(!JSON.stringify(f.doc).includes(marker));
    }
  });



