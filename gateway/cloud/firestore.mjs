import {createHash, timingSafeEqual} from 'node:crypto';

export const windowMs = 300_000;
export const maxClips = 4;
export const digest = token => createHash('sha256').update(token).digest('hex');
export const label = /^[a-z][a-z0-9-]{0,23}$/;
export const origin = /^https:\/\/[a-z0-9][a-z0-9-]{0,62}(?:\.[a-z0-9-]+)*\.run\.app$/;

function validate(s) {
  if (!s || !Number.isSafeInteger(s.start) || s.deadline !== s.start + windowMs ||
      !Number.isInteger(s.remaining) || s.remaining < 0 || s.remaining > maxClips ||
      typeof s.active !== 'boolean' || typeof s.url !== 'string' || !origin.test(s.url) ||
      !s.devices || typeof s.devices !== 'object' || Array.isArray(s.devices) ||
      Object.keys(s.devices).length > 4 ||
      !Object.entries(s.devices).every(([id,h])=>label.test(id) && typeof h==='string' && /^[0-9a-f]{64}$/.test(h)))
    throw Error('Invalid trial state');
  return s;
}

export function authorize(s, hash, host, now = Date.now()) {
  if (!s.active || now < s.start || now >= s.deadline) return 410;
  if (s.url !== 'https://'+host || !Object.values(s.devices).some(h=>
    timingSafeEqual(Buffer.from(h),Buffer.from(hash)))) return 401;
  return 200;
}

export function check(s, hash, host, now = Date.now()) {
  const code=authorize(s,hash,host,now);
  return code===200 && s.remaining===0 ? 429 : code;
}

// A single document serializes device changes, stop and all instance reservations.
// No retries: a lost commit acknowledgement may already have consumed a clip.
export function store(options) {
  return documentStore(options,'jarvisHostTrials');
}

// Physically separate the two budgets and device credentials.
export function voiceStore(options) {
  if (!/^voice-[a-z0-9-]{8,40}$/.test(options.trial ?? '') || options.emulator !== undefined ||
      typeof options.accessToken !== 'function') throw Error('Invalid voice trial');
  return documentStore(options,'jarvisVoiceTrials');
}

// One immutable document path per dedicated personal project. No process-local fallback.
export function personalStore({project,accessToken},validatePersonal) {
  if (typeof accessToken!=='function' || typeof validatePersonal!=='function') throw Error('Invalid personal store');
  return documentStore({project,trial:'owner-v1',accessToken},'jarvisPersonal',validatePersonal);
}

function documentStore({project, trial, emulator, accessToken, fetchImpl=fetch},collection,validateState=validate) {
  if (!/^[a-z][a-z0-9-]{4,28}[a-z0-9]$/.test(project ?? '') ||
      !/^[a-z0-9-]{8,48}$/.test(trial ?? '')) throw Error('Missing project or trial');
  if (emulator !== undefined && (!/^127\.0\.0\.1:[1-9][0-9]{0,4}$/.test(emulator) ||
      !project.startsWith('demo-') || accessToken)) throw Error('Invalid local emulator');
  const api = emulator ? 'http://'+emulator : 'https://firestore.googleapis.com';
  const db = `projects/${project}/databases/(default)/documents`;
  const path = '/'+collection+'/'+trial;
  const name = db+path;

  async function call(suffix, body, signal) {
    const headers = {'Content-Type':'application/json'};
    if (!emulator) {
      const token = await accessToken(signal);
      if (!token || typeof token !== 'string') throw Error('Missing service identity');
      headers.Authorization = 'Bearer '+token;
    }
    const response = await fetchImpl(api+'/v1/'+db+suffix, {
      headers, redirect:'error', signal, method:body ? 'POST':'GET', body:JSON.stringify(body),
    });
    if (!response.ok) {
      await response.body?.cancel();
      throw Error('Store unavailable');
    }
    return response.json();
  }
  async function read(signal, tx) {
    const doc = await call(path+(tx ? '?transaction='+encodeURIComponent(tx) : ''), undefined, signal);
    if (doc.name !== name || !doc.updateTime) throw Error('Missing trial');
    return {state:validateState(JSON.parse(doc.fields.state.stringValue)), updateTime:doc.updateTime};
  }
  function update(state, currentDocument) {
    return {update:{name, fields:{state:{stringValue:JSON.stringify(validateState(state))}}}, currentDocument};
  }
  async function commit(write, signal, transaction) {
    const ack = await call(':commit',{writes:[write],transaction},signal);
    if (!ack.commitTime || ack.writeResults?.length !== 1) throw Error('Commit not acknowledged');
  }
  return {
    async create(state, signal) {
      await commit(update(state,{exists:false}),signal);
    },
    async inspect(signal) { return (await read(signal)).state; },
    async transaction(change, signal) {
      const {transaction:tx} = await call(':beginTransaction',{options:{readWrite:{}}},signal);
      if (!tx || typeof tx !== 'string') throw Error('Missing transaction');
      let committing = false;
      try {
        const {state,updateTime} = await read(signal,tx);
        const code = change(state);
        if (code !== 200 && code !== 204) return code;
        const write = code===204 ? {delete:name,currentDocument:{updateTime}} : update(state,{updateTime});
        signal.throwIfAborted();
        committing = true;
        await commit(write,signal,tx);
        return code;
      } finally {
        if (!committing) {
          await call(':rollback',{transaction:tx},AbortSignal.timeout(1200)).catch(()=>{});
        }
      }
    },
  };
}
