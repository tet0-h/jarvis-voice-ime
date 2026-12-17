// Operator-only CLI. Excluded from the runtime image. No remote management routes.
import {randomBytes} from 'node:crypto';
import {writeFileSync,existsSync} from 'node:fs';
import {addAbortSignal} from 'node:stream';
import {pathToFileURL} from 'node:url';
import {store,digest,origin,label,windowMs,maxClips} from './firestore.mjs';

const fixed={suffix:'.jarvis-host',header:'JARVIS-HOST-TEST-1',path:'/v1/transcribe'};

export async function manage(db,[command,id,file,...extra],local=false,format=fixed) {
  const signal=AbortSignal.timeout(8000);
  if (extra.length || !Object.hasOwn({init:1,issue:1,revoke:1,stop:1,delete:1},command))
    throw Error('Unknown command');
  if (command==='init') {
    if (!origin.test(id ?? '') || file!==undefined) throw Error('Invalid Run origin');
    const start=Date.now();
    await db.create({url:id,start,deadline:start+windowMs,active:true,remaining:maxClips,devices:{}},signal);
    return;
  }
  const issuing=command==='issue';
  const device=issuing || command==='revoke';
  if ((device ? !label.test(id ?? '') : id!==undefined) ||
      (issuing ? (!file?.endsWith(format.suffix) || existsSync(file)) : file!==undefined))
    throw Error('Invalid device or destination');
  // Emulator bundles contain a deterministic dummy, never a cloud credential.
  const token=issuing ? (local ? digest('fixture:'+id) : randomBytes(32).toString('hex')) : null;
  let bundle;
  const code=await db.transaction(s=>{
    if (command==='stop') {
      s.active=false;
      s.devices={};
    } else if (command==='delete') {
      return s.active ? 409 : 204;
    } else if (command==='revoke') {
      if (!Object.hasOwn(s.devices,id)) return 404;
      delete s.devices[id];
    } else {
      if (!s.active || Date.now()<s.start || Date.now()>=s.deadline || !s.remaining ||
          Object.hasOwn(s.devices,id) || Object.keys(s.devices).length>=4) return 409;
      s.devices[id]=digest(token);
      bundle=`${format.header}\n${s.url}${format.path}\n${token}\n${s.deadline}\n`;
    }
    return 200;
  },signal);
  if (code!==200 && code!==204) throw Error('Rejected');
  if (issuing) writeFileSync(file,bundle,{flag:'wx',mode:0o600});
}

export async function readOperatorToken(signal) {
  // The producer may still be starting when Node opens its nonblocking pipe.
  // latin1 preserves byte lengths. Only a single visible ASCII token is valid.
  let input='';
  for await (const chunk of addAbortSignal(signal,process.stdin)) {
    if (input.length+chunk.length>8192) throw Error('Operator input too large');
    input+=chunk.toString('latin1');
  }
  const token=input.replace(/\r?\n$/,'');
  if (!/^[\x21-\x7e]+$/.test(token)) throw Error('Invalid operator input');
  return token;
}

async function cli([target,...args],env) {
  const local=target==='--local';
  if (env.K_SERVICE || (local ? !env.FIRESTORE_EMULATOR_HOST :
      (target!=='--cloud' || env.FIRESTORE_EMULATOR_HOST || process.stdin.isTTY)))
    throw Error('Explicit operator target required');
  let tokenPromise;
  const db=store({project:env.JARVIS_PROJECT,trial:env.JARVIS_TRIAL,
    emulator:local ? env.FIRESTORE_EMULATOR_HOST : undefined,
    accessToken:local ? undefined : signal=>tokenPromise ??= readOperatorToken(signal)});
  await manage(db,args,local);
}
if (process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  cli(process.argv.slice(2),process.env).catch(()=>{
    console.error('Trial operation failed. Verify state before repeating. Revoke any uncertain issue.');
    process.exitCode=1;
  });
}
