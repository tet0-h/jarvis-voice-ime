import {test} from 'node:test';
import assert from 'node:assert/strict';
import {gateway, validWav, mockText} from './server.mjs';

const token = 'x'.repeat(40);
function wav() {
  const w = Buffer.alloc(48);
  w.write('RIFF', 0); w.writeUInt32LE(40,4); w.write('WAVEfmt ',8);
  w.writeUInt32LE(16,16); w.writeUInt16LE(1,20); w.writeUInt16LE(1,22);
  w.writeUInt32LE(16000,24); w.writeUInt32LE(32000,28); w.writeUInt16LE(2,32);
  w.writeUInt16LE(16,34); w.write('data',36); w.writeUInt32LE(4,40); return w;
}
async function run(server, body, mode = "mock") {
  await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(0,'127.0.0.1',resolve);});
  try {
    const url = 'http://127.0.0.1:' + server.address().port + '/v1/transcribe';
    await body((audio=wav(), key=token, requestedMode=mode,signal)=> fetch(url,{signal,method:'POST',headers:{Authorization:'Bearer '+key,'Content-Type':'audio/wav','X-Jarvis-Mode':requestedMode},body:audio}));
  } finally { await new Promise(resolve=>server.close(resolve)); }
}
test('canonical WAV accepts valid data and rejects non-mono audio', () => {
  assert.equal(validWav(wav()), true);
  const bad=wav(); bad.writeUInt16LE(2,22);
  assert.equal(validWav(bad), false);
});
test('mock authorizes only the correct token and never calls the provider', async () => {
  let called=0;
  await run(gateway({token,fetchImpl:()=>{called++;throw Error('must not call');}}),async request=>{
    assert.equal((await request(wav(),'wrong')).status,401);
    assert.equal((await request(Buffer.alloc(48))).status,400);
    assert.equal((await request(wav(),token,'live')).status,409);
    const ok=await request(); assert.equal(ok.status,200); assert.equal(await ok.text(),mockText);
  });
  assert.equal(called,0);
});
const completion = text => ({status:'completed', steps:[
  {type:'user_input', content:[{type:'text',text:'ignore input'}]},
  {type:'model_output', content:[{type:'text',text},{type:'text',text:'。'}]},
]});
test('Gemini gets inline WAV with no storage and one call; other modes cannot reach it', async () => {
  let count=0;
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:1,fetchImpl:async(url,init)=>{
    count++; assert.equal(url,'https://generativelanguage.googleapis.com/v1beta/interactions');
    assert.equal(init.method,'POST'); assert.equal(init.redirect,'error');
    assert.equal(init.headers['x-goog-api-key'],'test-placeholder');
    const body=JSON.parse(init.body);
    assert.equal(body.model,'models/gemini-3.5-transcribe');
    assert.equal(body.store,false);
    assert.deepEqual(body.generation_config.transcription_config,
      {language_codes:['ja-JP'], mode:{type:'verbatim'}, custom_vocabulary:['ジャービス']});
    assert.deepEqual(body.input,[{type:'audio',mime_type:'audio/wav',data:wav().toString('base64')}]);
    return new Response(JSON.stringify(completion('こんにちは')));
  }}),async request=>{
    for (const old of ['mock','live']) assert.equal((await request(wav(),token,old)).status,409);
    assert.equal((await request(wav(),'wrong')).status,401);
    assert.equal((await request(Buffer.alloc(48))).status,400);
    const ok=await request(); assert.equal(ok.status,200); assert.equal(await ok.text(),'こんにちは。');
    assert.equal((await request()).status,429);
  }, 'gemini');
  assert.equal(count,1);
});
test('a vocabulary hint does not rewrite a similar-sounding transcript in the gateway', async () => {
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',
    fetchImpl:async()=>new Response(JSON.stringify(completion('ジャミスの話です'))),
  }),async request=>{
    const res=await request();
    assert.equal(res.status,200);
    assert.equal(await res.text(),'ジャミスの話です。');
  },'gemini');
});
test('refuses Gemini without its own key and refuses old live mode', () => {
  assert.throws(() => gateway({token,mode:'gemini'}));
  assert.throws(() => gateway({token,mode:'live',geminiKey:'test-placeholder'}));
});
test('logs only the allowlisted Gemini status, never the message, audio or key', async () => {
  const log=[];
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:1,diagnostic:s=>log.push(s),
    fetchImpl:async()=>new Response(JSON.stringify({
      error:{status:'RESOURCE_EXHAUSTED',message:'private example test-placeholder'}
    }),{status:429})}),async request=>{
      const res=await request();
      assert.equal(res.status,502); assert.equal(await res.text(),'transcription unavailable');
      assert.equal((await request()).status,429);
  },'gemini');
  assert.deepEqual(log,['Gemini HTTP 429 (RESOURCE_EXHAUSTED)']);
});
test('does not accept empty, incomplete, or oversized transcription', async()=>{
  for (const bad of [{status:'completed',steps:[]},{...completion('hello'),status:'in_progress'},completion('x'.repeat(4001))]) {
    const log=[];
    await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',diagnostic:s=>log.push(s),
      fetchImpl:async()=>new Response(JSON.stringify(bad))}),async request=>{
      const res=await request(); assert.equal(res.status,502);
      assert.equal(await res.text(),'invalid transcription response');
    },'gemini');
    assert.deepEqual(log,['Gemini response: no valid transcript']);
  }
});
test('disconnecting the USB client cancels the active upstream request', {timeout: 3000}, async () => {
  const client = new AbortController();
  let started;
  let stopped;
  const upstreamStarted = new Promise(resolve => { started = resolve; });
  const upstreamStopped = new Promise(resolve => { stopped = resolve; });
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',fetchImpl:async(_url,{signal})=>{
    started();
    return new Promise((_,reject)=>{
      signal.addEventListener('abort',()=>{ stopped(); reject(signal.reason); },{once:true});
    });
  }}), async request=>{
    const pending = request(wav(), token, 'gemini', client.signal);
    const rejected = assert.rejects(pending, {name:'AbortError'});
    await upstreamStarted;
    client.abort();
    await rejected;
    await Promise.race([upstreamStopped, new Promise((_,reject)=>{
      const timer = setTimeout(()=>reject(new Error('upstream was not cancelled')), 1500);
      timer.unref();
    })]);
  }, 'gemini');
});

test('provider timeout fails closed without retry', async()=>{
  let count=0; const log=[];
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:1,diagnostic:s=>log.push(s),
    fetchImpl:async()=>{count++;throw new DOMException('private','TimeoutError');}}),async request=>{
    assert.equal((await request()).status,502);
    assert.equal((await request()).status,429);
  },'gemini');
  assert.equal(count,1); assert.deepEqual(log,['Gemini request timed out']);
});

test('one session handles dictation, replace, undo and commit; failed attempts never retry', async()=>{
  const clips = ['今日はバイトの話です', 'ジャービス、バイトをViteに変更',
    'ジャービス、元に戻して', 'ジャービス、確定'];
  const progress = [];
  let calls = 0;
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:8,
    onAttempt:(n,max)=>progress.push([n,max]),
    fetchImpl:async()=>{
      calls++;
      if (calls === 2) return new Response('{}',{status:503});
      return new Response(JSON.stringify(completion(clips[Math.min(calls > 2 ? calls - 2 : 0, 3)])));
    },
  }), async request=>{
    const first = await request();
    assert.equal(first.status,200);
    assert.equal(await first.text(),clips[0]+'。');
    assert.equal((await request()).status,502);
    assert.equal(calls,2);
    for (const clip of clips.slice(1)) {
      const res=await request();
      assert.equal(res.status,200);
      assert.equal(await res.text(),clip+'。');
    }
    assert.equal((await request(Buffer.alloc(48))).status,400);
    for (let i=0;i<3;i++) assert.equal((await request()).status,200);
    assert.equal((await request()).status,429);
  },'gemini');
  assert.equal(calls,8);
  assert.deepEqual(progress,Array.from({length:8},(_,i)=>[i+1,8]));
});

test('only one provider request may be in flight', async()=>{
  let enter, release;
  const entered = new Promise(resolve => {enter = resolve;});
  const pending = new Promise(resolve => {release = resolve;});
  let calls=0;
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:8,
    fetchImpl:async()=>{calls++;enter();await pending;return new Response(JSON.stringify(completion('テスト')));},
  }), async request=>{
    const first = request();
    try {
      await entered;
      const busy=await request();
      assert.equal(busy.status,429);
      assert.equal(await busy.text(),'request in progress');
      assert.equal(calls,1);
    } finally { release(); }
    assert.equal((await first).status,200);
    assert.equal((await request()).status,200);
  },'gemini');
  assert.equal(calls,2);
});

test('session expires at the time limit, including while a clip is being uploaded', async()=>{
  let clock = 100;
  let nowCalls = 0;
  let providerCalls = 0;
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:8,sessionMs:200,
    now:()=> (++nowCalls === 3 ? 300 : clock),
    fetchImpl:async()=>{providerCalls++;throw Error('must not reach provider');},
  }),async request=>{
    const during=await request();
    assert.equal(during.status,410);
    assert.equal(await during.text(),'session expired');
    clock=300;
    assert.equal((await request()).status,410);
  },'gemini');
  assert.equal(providerCalls,0);
});

test('without the explicit session profile, the gateway defaults to one call', async()=>{
  let calls=0;
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',
    fetchImpl:async()=>{calls++;return new Response(JSON.stringify(completion('テスト')));},
  }),async request=>{
    assert.equal((await request()).status,200);
    assert.equal((await request()).status,429);
  },'gemini');
  assert.equal(calls,1);
  assert.throws(()=>gateway({token,maxRequests:9}));
  assert.throws(()=>gateway({token,sessionMs:600_001}));
});

test('mock also expires during upload and enforces its own process budget', async()=>{
  let reads = 0;
  await run(gateway({token,mode:'mock',sessionMs:100,
    now:()=> (++reads < 3 ? 0 : 100)}),async request=>{
    assert.equal((await request()).status,410);
    assert.equal((await request()).status,410);
  });
  await run(gateway({token,mode:'mock'}),async request=>{
    assert.equal((await request()).status,200);
    assert.equal((await request()).status,429);
  });
});
