// Operator smoke test: one synthetic 46-byte upload. Never reads microphone data.
import {readFileSync} from 'node:fs';
import {pathToFileURL} from 'node:url';
import {origin,windowMs} from './firestore.mjs';

export async function probe(url,bundle,request=fetch) {
  if (!origin.test(url) || bundle.length>1024) throw Error('Invalid target');
  const lines=bundle.replace(/\n$/,'').split('\n');
  const [format,endpoint,token,expiry]=lines;
  const now=Date.now();
  if (lines.length!==4 || format!=='JARVIS-HOST-TEST-1' || endpoint!==url+'/v1/transcribe' ||
      !/^[a-f0-9]{64}$/.test(token) || !/^[0-9]{13}$/.test(expiry) || +expiry<=now || +expiry>now+windowMs)
    throw Error('Invalid test bundle');
  const w=Buffer.alloc(46);
  w.write('RIFF'); w.writeUInt32LE(38,4); w.write('WAVEfmt ',8); w.writeUInt32LE(16,16);
  w.writeUInt16LE(1,20); w.writeUInt16LE(1,22); w.writeUInt32LE(16000,24); w.writeUInt32LE(32000,28);
  w.writeUInt16LE(2,32); w.writeUInt16LE(16,34); w.write('data',36); w.writeUInt32LE(2,40);
  const r=await request(endpoint,{redirect:'error',method:'POST',signal:AbortSignal.timeout(12000),
    headers:{Authorization:'Bearer '+token,'X-Jarvis-Mode':'host-test','Content-Type':'audio/wav'},body:w});
  if (r.status===200 && await r.text()!=='ホスト中継のテスト応答です。') throw Error('Unexpected result');
  return r.status;
}

if (process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  try {
    const [, ,flag,url,file]=process.argv;
    if (process.argv.length!==5 || flag!=='--cloud' || !file.endsWith('.jarvis-host')) throw Error();
    const status=await probe(url,readFileSync(file,'utf8'));
    console.log('Host test HTTP '+status);
    if (status!==200) process.exitCode=1;
  } catch { console.error('Host test probe failed');process.exitCode=1; }
}
