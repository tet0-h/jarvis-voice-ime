// Cloud Run only. This image contains no fixed responder or operator commands.
import {createServer} from 'node:http';
import {validWav} from '../wav.mjs';

const METADATA_TOKEN_URL='http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token';

export function createServiceTokenCache({fetchImpl=fetch,now=()=>Date.now()}={}) {
  let cached=null;
  return async function getServiceToken(signal) {
    signal?.throwIfAborted();
    if (cached && now()<cached.expiresAt) return cached.token;
    const r=await fetchImpl(METADATA_TOKEN_URL,
      {headers:{'Metadata-Flavor':'Google'},redirect:'error',signal});
    if (!r.ok || r.headers.get('metadata-flavor')!=='Google') throw Error('No service identity');
    const body=await r.json();
    const token=body?.access_token;
    if (typeof token!=='string' || !/^[!-~]{1,16384}$/.test(token)) throw Error('No service identity');
    const expiresIn=Number(body?.expires_in);
    const ttlSec=Number.isFinite(expiresIn) && expiresIn>0
      ? (expiresIn>60 ? Math.min(expiresIn-60,3000) : Math.max(0,expiresIn-5))
      : 60;
    cached=ttlSec>0 ? {token,expiresAt:now()+ttlSec*1000} : null;
    return token;
  };
}

const defaultServiceToken=createServiceTokenCache();

export function serviceToken(signal) {
  return defaultServiceToken(signal);
}

// The 0.7 entry point alone loads this adapter. It is absent from the personal image.
export function serveSpeech({key,...options}) {
  if (options.path!=='/v1/voice' || !key) throw Error('Invalid trial');
  return serveRelay({...options,prepare:async()=>{
    const {geminiUrl,transcriptionRequest,transcript}=await import('../interaction.mjs');
    return {url:geminiUrl,request:(wav,signal)=>transcriptionRequest(wav,key,signal),transcript};
  }});
}

const MAX_VOCABULARY_HEADER_BYTES=4096;
const MAX_VOCABULARY_TERMS=50;
const MAX_VOCABULARY_TERM_LENGTH=60;

export function parseVocabularyHeader(headerValues) {
  if (headerValues===undefined) return [];
  if (!Array.isArray(headerValues) || headerValues.length!==1) return null;
  const raw=headerValues[0];
  if (typeof raw!=='string' || raw.length===0 || raw.length>MAX_VOCABULARY_HEADER_BYTES ||
      !/^[A-Za-z0-9_-]+$/.test(raw)) return null;
  let parsed;
  try {
    const bytes=Buffer.from(raw,'base64url');
    if (bytes.length===0 || bytes.length>MAX_VOCABULARY_HEADER_BYTES) return null;
    parsed=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
  } catch {
    return null;
  }
  if (!Array.isArray(parsed) || parsed.length>MAX_VOCABULARY_TERMS) return null;
  const terms=[];
  const seen=new Set();
  for (const item of parsed) {
    if (typeof item!=='string') return null;
    const term=item.trim();
    if (!term || term.length>MAX_VOCABULARY_TERM_LENGTH ||
        !term.isWellFormed() || /[\u0000-\u001f\u007f]/u.test(term)) return null;
    if (seen.has(term)) continue;
    seen.add(term);
    terms.push(term);
  }
  return terms;
}

async function recognize(wav,provider,signal,vocabulary) {
  signal.throwIfAborted();
  const request=provider.request(wav,signal,{vocabulary});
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

async function proposeEdit(payload,provider,signal) {
  signal.throwIfAborted();
  const request=provider.request(payload,signal);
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
  const proposal=provider.parse(
    JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(Buffer.concat(chunks))),
    payload.draft,
  );
  if (!proposal) throw Error('Invalid edit proposal');
  return proposal;
}

export function serveRelay({port,db,prepare,path,mode,cutoff=Infinity,admit,register,edit,ready}) {
  let busy=false;
  const server=createServer({headersTimeout:5000,requestTimeout:10000,keepAliveTimeout:30000},async(req,res)=>{
    const send=(code,text='rejected',contentType='text/plain; charset=utf-8')=>{
      if (!res.destroyed) {
        const headers={'Content-Type':contentType,'Cache-Control':'no-store'};
        if (code>=400) headers.Connection='close';
        res.writeHead(code,headers).end(text);
      }
    };
    const h=req.headers;
    const pairing=!!register && req.url==='/v1/personal/register';
    const editing=!!edit && req.url===edit.path;
    if (req.method!=='POST' || (!pairing && !editing && req.url!==path)) return send(404);
    if (h['x-forwarded-proto']!=='https') return send(403);
    if (Date.now()>=cutoff) return send(410);
    if (req.headersDistinct.authorization?.length!==1 || !/^Bearer [a-f0-9]{64}$/.test(h.authorization)) return send(401);
    const expectedMode=pairing ? 'personal-enroll' : editing ? edit.mode : mode;
    if (h['x-jarvis-mode']!==expectedMode) return send(409);
    const expectedType=pairing ? 'text/plain' : editing ? 'application/json' : 'audio/wav';
    if (h['content-type']!==expectedType) return send(415);
    const size=Number(h['content-length']);
    if (editing) {
      if (!Number.isInteger(size) || size<2 || size>16384) return send(413);
    } else {
      if (!Number.isInteger(size) || size<46 || size>768044 || size%2) return send(413);
      if (pairing && size!==64) return send(413);
    }
    if (busy) return send(429);
    busy=true;
    const cancelled=new AbortController();
    const signal=AbortSignal.any([cancelled.signal,AbortSignal.timeout(12000)]);
    const token=h.authorization.slice(7);
    const abort=()=>res.destroy();
    signal.addEventListener('abort',abort,{once:true});
    res.once('close',()=>cancelled.abort());
    let bodyBuf,timer,upstream=false;
    try {
      let access;
      if (!pairing) {
        access=admit(await db.inspect(signal),token,h.host);
        if (access.status!==200) return send(access.status);
        if (Date.now()>=access.deadline) return send(410);
        timer=setTimeout(()=>cancelled.abort(),access.deadline-Date.now());
      }
      bodyBuf=Buffer.alloc(size);
      let offset=0;
      for await (const part of req) {
        signal.throwIfAborted();
        if (offset+part.length>size) return send(413);
        offset+=part.copy(bodyBuf,offset);
        part.fill(0);
      }
      if (offset!==size) return send(400);
      signal.throwIfAborted();
      if (pairing) {
        if (req.headersDistinct['x-jarvis-vocabulary']!==undefined) return send(400);
        const device=bodyBuf.toString('latin1');
        const until=h['x-jarvis-expires'];
        if (!/^[a-f0-9]{64}$/.test(device) || !/^[0-9]{13}$/.test(until)) return send(400);
        const code=await db.transaction(s=>register(s,h.host,token,device,until),signal);
        signal.throwIfAborted();
        if (code!==200) return send(code);
        return Date.now()>=Number(until) ? send(410) : send(204,'');
      }
      if (editing) {
        if (req.headersDistinct['x-jarvis-vocabulary']!==undefined) return send(400);
        let parsed;
        try {
          parsed=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bodyBuf));
        } catch {
          return send(400);
        }
        const payload=edit.validate(parsed);
        if (!payload) return send(400);
        signal.throwIfAborted();
        const provider=await edit.prepare(signal);
        const reserved=await db.transaction(access.reserve,signal);
        if (reserved!==200) return send(reserved);
        signal.throwIfAborted();
        if (Date.now()>=access.deadline) return send(410);
        upstream=true;
        const proposal=await proposeEdit(payload,provider,signal);
        upstream=false;
        signal.throwIfAborted();
        const state=await db.inspect(signal);
        signal.throwIfAborted();
        if (Date.now()>=access.deadline) return send(410);
        const after=access.current(state);
        if (after!==200) return send(after);
        return send(200,JSON.stringify(proposal),'application/json; charset=utf-8');
      }
      const vocabulary=parseVocabularyHeader(req.headersDistinct['x-jarvis-vocabulary']);
      if (vocabulary===null || !validWav(bodyBuf)) return send(400);
      // Obtain upstream credentials before the atomic revocation & quota reservation.
      signal.throwIfAborted();
      const provider=await prepare(signal);
      // A lost commit acknowledgement burns the slot. Never dispatch until confirmed.
      const reserved=await db.transaction(access.reserve,signal);
      if (reserved!==200) return send(reserved);
      signal.throwIfAborted();
      if (Date.now()>=access.deadline) return send(410);
      upstream=true;
      const text=await recognize(bodyBuf,provider,signal,vocabulary);
      upstream=false;
      // Post-recognition check still fails closed on hot revoke, stop/resume, or deadline expiry.
      signal.throwIfAborted();
      const state=await db.inspect(signal);
      signal.throwIfAborted();
      if (Date.now()>=access.deadline) return send(410);
      const after=access.current(state);
      if (after!==200) return send(after);
      send(200,text);
    } catch {
      send(upstream ? 502 : 503);
    } finally {
      clearTimeout(timer);
      signal.removeEventListener('abort',abort);
      bodyBuf?.fill(0);
      busy=false;
    }
  });
  server.setTimeout(12000);
  server.maxConnections=8;
  server.once('error',()=>{process.exitCode=1; console.error('Voice listener unavailable');});
  server.listen(port,'0.0.0.0',()=>console.log(ready));
  process.once('SIGTERM',()=>{server.close();server.closeAllConnections();});
}

