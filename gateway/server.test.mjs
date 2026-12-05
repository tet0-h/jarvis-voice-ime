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
    await body((audio=wav(), key=token, requestedMode=mode)=> fetch(url,{method:'POST',headers:{Authorization:'Bearer '+key,'Content-Type':'audio/wav','X-Jarvis-Mode':requestedMode},body:audio}));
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
      {language_codes:['ja-JP'], mode:{type:'verbatim'}});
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
test('provider timeout fails closed without retry', async()=>{
  let count=0; const log=[];
  await run(gateway({token,mode:'gemini',geminiKey:'test-placeholder',maxRequests:1,diagnostic:s=>log.push(s),
    fetchImpl:async()=>{count++;throw new DOMException('private','TimeoutError');}}),async request=>{
    assert.equal((await request()).status,502);
    assert.equal((await request()).status,429);
  },'gemini');
  assert.equal(count,1); assert.deepEqual(log,['Gemini request timed out']);
});
