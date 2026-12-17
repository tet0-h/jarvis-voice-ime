import {createServer} from 'node:http';
import {pathToFileURL} from 'node:url';
import {validWav} from '../wav.mjs';
import {store,digest,check} from './firestore.mjs';

async function serviceToken(signal) {
  const r = await fetch('http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token',
    {headers:{'Metadata-Flavor':'Google'},redirect:'error',signal});
  if (!r.ok || r.headers.get('metadata-flavor') !== 'Google') throw Error('No service identity');
  return (await r.json()).access_token;
}

function fixedServer(db, cutoff) {
  let busy = false;
  const server = createServer({headersTimeout:5000,requestTimeout:10000,keepAliveTimeout:1000},async (req,res)=>{
    const send = code => {
      if (!res.destroyed) res.writeHead(code,{'Content-Type':'text/plain; charset=utf-8',
        'Cache-Control':'no-store',Connection:'close'}).end(code===200 ? 'ホスト中継のテスト応答です。' : 'rejected');
    };
    const h = req.headers;
    if (req.method!=='POST' || req.url!=='/v1/transcribe') return send(404);
    if (h['x-forwarded-proto']!=='https') return send(403);
    if (Date.now()>=cutoff) return send(410);
    if (req.headersDistinct.authorization?.length!==1 || !/^Bearer [a-f0-9]{64}$/.test(h.authorization)) return send(401);
    if (h['x-jarvis-mode']!=='host-test') return send(409);
    if (h['content-type']!=='audio/wav') return send(415);
    const size=Number(h['content-length']);
    if (!Number.isInteger(size) || size<46 || size>768044 || size%2) return send(413);
    if (busy) return send(429);
    busy=true;
    const cancelled=new AbortController();
    const signal=AbortSignal.any([cancelled.signal,AbortSignal.timeout(10000)]);
    const cancel=()=>cancelled.abort();
    const timeout=()=>res.destroy();
    res.once('close',cancel);
    signal.addEventListener('abort',timeout,{once:true});
    const hash=digest(h.authorization.slice(7));
    let wav;
    try {
      const before=check(await db.inspect(signal),hash,h.host);
      if (before!==200) return send(before);
      wav=Buffer.alloc(size);
      let n=0;
      for await (const part of req) {
        signal.throwIfAborted();
        if (part.length+n>size) return send(413);
        n+=part.copy(wav,n);
        part.fill(0);
      }
      if (n!==size || !validWav(wav)) return send(400);
      wav.fill(0);
      signal.throwIfAborted();
      let deadline;
      const code=await db.transaction(state=>{
        const status=check(state,hash,h.host);
        if (status!==200) return status;
        if (Date.now()>=cutoff) return 410;
        deadline=state.deadline;
        state.remaining--;
        return 200;
      },signal);
      signal.throwIfAborted();
      send(code===200 && Date.now()>=Math.min(deadline,cutoff) ? 410 : code);
    } catch {
      send(503);
    } finally {
      wav?.fill(0);
      signal.removeEventListener('abort',timeout);
      res.off('close',cancel);
      busy=false;
    }
  });
  server.setTimeout(10000);
  server.maxConnections=8;
  return server;
}

export function start(env,args) {
  const local=args.length===1 && args[0]==='--local';
  if (local ? (!env.FIRESTORE_EMULATOR_HOST || env.K_SERVICE) :
      (args.length || !env.K_SERVICE || !env.K_REVISION || env.FIRESTORE_EMULATOR_HOST))
    throw Error('Invalid runtime');
  const port=Number(env.PORT);
  if (!Number.isInteger(port) || port<1 || port>65535) throw Error('Invalid port');
  const db=store({project:env.JARVIS_PROJECT,trial:env.JARVIS_TRIAL,
    emulator:local ? env.FIRESTORE_EMULATOR_HOST : undefined, accessToken:local ? undefined : serviceToken});
  // Fixed across cold starts. After this point even well-formed requests skip Firestore.
  const cutoff=Number(env.JARVIS_CLOSE_MS);
  if (!Number.isSafeInteger(cutoff) || cutoff<1 || cutoff>Date.now()+900_000)
    throw Error('A fixed shutdown time within 15 minutes is required');
  const server=fixedServer(db,cutoff);
  server.once('error',()=>{ process.exitCode=1; console.error('Listener unavailable'); });
  server.listen(port,local?'127.0.0.1':'0.0.0.0',()=>console.log('Fixed response test ready'));
  process.once('SIGTERM',()=>{server.close();server.closeAllConnections();});
  return server;
}

if (process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  try { start(process.env,process.argv.slice(2)); }
  catch { console.error('Invalid fixed test configuration'); process.exitCode=1; }
}
