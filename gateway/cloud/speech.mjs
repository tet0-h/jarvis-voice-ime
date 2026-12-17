// Cloud Run only. This image contains no fixed responder or operator commands.
import {createServer} from 'node:http';
import {validWav} from '../wav.mjs';

export async function serviceToken(signal) {
  const r=await fetch('http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token',
    {headers:{'Metadata-Flavor':'Google'},redirect:'error',signal});
  if (!r.ok || r.headers.get('metadata-flavor')!=='Google') throw Error('No service identity');
  return (await r.json()).access_token;
}

// The 0.7 entry point alone loads this adapter. It is absent from the personal image.
export function serveSpeech({key,...options}) {
  if (options.path!=='/v1/voice' || !key) throw Error('Invalid trial');
  return serveRelay({...options,prepare:async()=>{
    const {geminiUrl,transcriptionRequest,transcript}=await import('../interaction.mjs');
    return {url:geminiUrl,request:(wav,signal)=>transcriptionRequest(wav,key,signal),transcript};
  }});
}

async function recognize(wav,provider,signal) {
  signal.throwIfAborted();
  const request=provider.request(wav,signal);
  wav.fill(0);
  const response=await fetch(provider.url,request);
  if (response.status!==200) {
    await response.body?.cancel();
    throw Error('Provider rejected request');
  }
  const chunks=[];
  let n=0;
  for await (const chunk of response.body) {
    n+=chunk.length;
    if (n>65536) throw Error('Oversized response');
    chunks.push(chunk);
  }
  const text=provider.transcript(JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(Buffer.concat(chunks))));
  if (!text) throw Error('No transcript');
  return text;
}

export function serveRelay({port,db,prepare,path,mode,cutoff=Infinity,admit,register,ready}) {
  let busy=false;
  const server=createServer({headersTimeout:5000,requestTimeout:10000,keepAliveTimeout:1000},async(req,res)=>{
    const send=(code,text='rejected')=>{
      if (!res.destroyed) res.writeHead(code,{'Content-Type':'text/plain; charset=utf-8',
        'Cache-Control':'no-store',Connection:'close'}).end(text);
    };
    const h=req.headers;
    const pairing=!!register && req.url==='/v1/personal/register';
    if (req.method!=='POST' || (!pairing && req.url!==path)) return send(404);
    if (h['x-forwarded-proto']!=='https') return send(403);
    if (Date.now()>=cutoff) return send(410);
    if (req.headersDistinct.authorization?.length!==1 || !/^Bearer [a-f0-9]{64}$/.test(h.authorization)) return send(401);
    if (h['x-jarvis-mode']!==(pairing?'personal-enroll':mode)) return send(409);
    if (h['content-type']!==(pairing?'text/plain':'audio/wav')) return send(415);
    const size=Number(h['content-length']);
    if (!Number.isInteger(size) || size<46 || size>768044 || size%2) return send(413);
    if (pairing && size!==64) return send(413);
    if (busy) return send(429);
    busy=true;
    const cancelled=new AbortController();
    const signal=AbortSignal.any([cancelled.signal,AbortSignal.timeout(12000)]);
    const token=h.authorization.slice(7);
    const abort=()=>res.destroy();
    signal.addEventListener('abort',abort,{once:true});
    res.once('close',()=>cancelled.abort());
    let wav,timer,upstream=false;
    try {
      let access;
      if (!pairing) {
        access=admit(await db.inspect(signal),token,h.host);
        if (access.status!==200) return send(access.status);
        if (Date.now()>=access.deadline) return send(410);
        timer=setTimeout(()=>cancelled.abort(),access.deadline-Date.now());
      }
      wav=Buffer.alloc(size);
      let offset=0;
      for await (const part of req) {
        signal.throwIfAborted();
        if (offset+part.length>size) return send(413);
        offset+=part.copy(wav,offset);
        part.fill(0);
      }
      if (offset!==size) return send(400);
      signal.throwIfAborted();
      if (pairing) {
        const device=wav.toString('latin1');
        const until=h['x-jarvis-expires'];
        if (!/^[a-f0-9]{64}$/.test(device) || !/^[0-9]{13}$/.test(until)) return send(400);
        const code=await db.transaction(s=>register(s,h.host,token,device,until),signal);
        signal.throwIfAborted();
        if (code!==200) return send(code);
        return Date.now()>=Number(until) ? send(410) : send(204,'');
      }
      if (!validWav(wav)) return send(400);
      const reserved=await db.transaction(access.reserve,signal);
      if (reserved!==200) return send(reserved);
      // A lost commit acknowledgement burns the slot. Never dispatch until confirmed.
      // The final slot is already ours, so subsequent checks must allow remaining=0.
      async function stillAllowed() {
        signal.throwIfAborted();
        const state=await db.inspect(signal);
        signal.throwIfAborted();
        if (Date.now()>=access.deadline) return 410;
        return access.current(state);
      }
      // Obtain upstream credentials before the last revocation check, never after it.
      signal.throwIfAborted();
      const provider=await prepare(signal);
      const allowed=await stillAllowed();
      if (allowed!==200) return send(allowed);
      upstream=true;
      const text=await recognize(wav,provider,signal);
      upstream=false;
      const after=await stillAllowed();
      if (after!==200) return send(after);
      send(200,text);
    } catch {
      send(upstream ? 502 : 503);
    } finally {
      clearTimeout(timer);
      signal.removeEventListener('abort',abort);
      wav?.fill(0);
      busy=false;
    }
  });
  server.setTimeout(12000);
  server.maxConnections=8;
  server.once('error',()=>{process.exitCode=1; console.error('Voice listener unavailable');});
  server.listen(port,'0.0.0.0',()=>console.log(ready));
  process.once('SIGTERM',()=>{server.close();server.closeAllConnections();});
}
