import {createServer} from 'node:http';
import {createServer as createTlsServer} from 'node:https';
import {readFileSync} from 'node:fs';
import {timingSafeEqual} from 'node:crypto';
import {pathToFileURL} from 'node:url';

const geminiUrl = 'https://generativelanguage.googleapis.com/v1beta/interactions';
function transcript(result) {
  if (result?.status !== 'completed' || !Array.isArray(result.steps)) return null;
  let text = '';
  for (const step of result.steps) {
    if (step?.type !== 'model_output' || !Array.isArray(step.content)) continue;
    for (const part of step.content) {
      if (part?.type !== 'text' || typeof part.text !== 'string') continue;
      if (text.length + part.text.length > 4000) return null;
      text += part.text;
    }
  }
  return text.trim() || null;
}

export const mockText = 'これは中継サーバーのテスト応答です。';
export function validWav(w) {
  if (w.length < 46 || w.length > 44 + 48000 * 8 * 2 || w.length % 2) return false;
  if (w.toString('ascii', 0, 4) !== 'RIFF' || w.toString('ascii', 8, 16) !== 'WAVEfmt ' ||
      w.toString('ascii', 36, 40) !== 'data') return false;
  const rate = w.readUInt32LE(24);
  return [16000, 44100, 48000].includes(rate) && w.length <= 44 + rate * 8 * 2 &&
    w.readUInt32LE(4) === w.length - 8 && w.readUInt32LE(16) === 16 &&
    w.readUInt16LE(20) === 1 && w.readUInt16LE(22) === 1 &&
    w.readUInt32LE(28) === rate * 2 && w.readUInt16LE(32) === 2 && w.readUInt16LE(34) === 16 &&
    w.readUInt32LE(40) === w.length - 44;
}

export function gateway({
  token, mode = 'mock', geminiKey, maxRequests = 1, sessionMs = 600_000,
  fetchImpl = fetch, tls, diagnostic = () => {}, onAttempt = () => {},
  now = () => performance.now(),
} = {}) {
  if (!/^[A-Za-z0-9_-]{32,256}$/.test(token ?? '')) throw new Error('A dedicated gateway token is required.');
  if (!['mock', 'gemini'].includes(mode) || (mode === 'gemini' && !geminiKey)) throw new Error('Invalid gateway configuration.');
  if (!Number.isInteger(maxRequests) || maxRequests < 1 || maxRequests > 8) throw new Error('Invalid per-process request limit.');
  if (!Number.isInteger(sessionMs) || sessionMs < 1 || sessionMs > 600_000) throw new Error('Invalid session duration.');
  const expiresAt = now() + sessionMs;
  const expired = () => mode === 'gemini' && now() >= expiresAt;
  const auth = Buffer.from('Bearer ' + token);
  let chargedCalls = 0;
  let busy = false;
  const create = tls ? createTlsServer : createServer;
  return create({...tls, requestTimeout: 10000, headersTimeout: 5000, keepAliveTimeout: 1000}, async (req, res) => {
    const send = (code, message) => {
      if (!res.destroyed) res.writeHead(code, {'Content-Type': 'text/plain; charset=utf-8', 'Cache-Control':'no-store'}).end(message);
    };
    const actual = Buffer.from(req.headers.authorization ?? '');
    if (req.method !== 'POST' || req.url !== '/v1/transcribe') { send(404, 'not found'); return; }
    if (actual.length !== auth.length || !timingSafeEqual(auth, actual)) { send(401, 'unauthorized'); return; }
    if (req.headers['x-jarvis-mode'] !== mode) { send(409, 'mode mismatch'); return; }
    if (req.headers['content-type'] !== 'audio/wav') { send(415, 'WAV required'); return; }
    const len = Number(req.headers['content-length']);
    if (!Number.isInteger(len) || len < 46 || len > 44 + 48000 * 8 * 2) { send(413, 'size rejected'); return; }
    if (expired()) { send(410, 'session expired'); return; }
    if (busy) { send(429, 'request in progress'); return; }
    if (mode === 'gemini' && chargedCalls >= maxRequests) { send(429, 'session request limit reached'); return; }
    busy = true;
    const disconnected = new AbortController();
    const abort = () => { if (!res.writableEnded) disconnected.abort(); };
    res.once('close', abort);
    const frames = [];
    let wav;
    let phase = 'upload';
    try {
      let size = 0;
      for await (const chunk of req) {
        size += chunk.length;
        if (size > len) { send(413, 'size rejected'); return; }
        frames.push(chunk);
      }
      wav = Buffer.concat(frames, size);
      if (size !== len || !validWav(wav)) { send(400, 'invalid WAV'); return; }
      if (mode === 'mock') { send(200, mockText); return; }
      if (res.destroyed) return;
      // An upload that crosses the deadline cannot start a provider request.
      if (expired()) { send(410, 'session expired'); return; }
      chargedCalls++;
      phase = 'upstream';
      onAttempt(chargedCalls, maxRequests);
      const response = await fetchImpl(geminiUrl, {
        method: 'POST', redirect: 'error', signal: AbortSignal.any([disconnected.signal, AbortSignal.timeout(10000)]),
        headers: {
          'x-goog-api-key': geminiKey, 'Content-Type': 'application/json',
          'Api-Revision': '2026-05-20',
        },
        body: JSON.stringify({
          model: 'models/gemini-3.5-transcribe',
          store: false,
          input: [{type: 'audio', mime_type: 'audio/wav', data: wav.toString('base64')}],
          generation_config: {
            transcription_config: {
              language_codes: ['ja-JP'],
              mode: {type: 'verbatim'},
              custom_vocabulary: ['ジャービス'],
            },
          },
        }),
      });
      phase = 'response';
      if (!response.ok) {
        const error = await response.json().then(r => r?.error).catch(() => null);
        const known = new Set(['INVALID_ARGUMENT', 'UNAUTHENTICATED', 'PERMISSION_DENIED',
          'NOT_FOUND', 'RESOURCE_EXHAUSTED', 'FAILED_PRECONDITION',
          'UNAVAILABLE', 'DEADLINE_EXCEEDED', 'INTERNAL']);
        const label = known.has(error?.status) ? ' (' + error.status + ')' : '';
        diagnostic('Gemini HTTP ' + response.status + label);
        send(502, 'transcription unavailable'); return;
      }
      const text = transcript(await response.json());
      if (text === null) {
        diagnostic('Gemini response: no valid transcript');
        send(502, 'invalid transcription response'); return;
      }
      send(200, text);
    } catch (err) {
      if (mode === 'gemini' && !disconnected.signal.aborted) {
        const timedOut = err?.name === 'TimeoutError' || err?.cause?.code === 'UND_ERR_CONNECT_TIMEOUT';
        diagnostic(phase === 'upload' ? 'USB upload interrupted'
          : timedOut ? 'Gemini request timed out'
          : phase === 'upstream' ? 'Gemini connection failed' : 'Gemini response could not be read');
      }
      send(502, 'transcription unavailable');
    } finally {
      res.off('close', abort);
      frames.forEach(chunk => chunk.fill(0));
      wav?.fill(0);
      busy = false;
    }
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const cert = process.env.JARVIS_TLS_CERT;
  const secret = process.env.JARVIS_TLS_KEY;
  if (!cert || !secret) throw new Error('USB gateway requires local TLS.');
  gateway({tls:{cert:readFileSync(cert),key:readFileSync(secret),minVersion:'TLSv1.2'},token: process.env.JARVIS_GATEWAY_TOKEN, mode: process.env.JARVIS_MODE ?? 'mock',
    geminiKey: process.env.GEMINI_API_KEY, diagnostic: label => console.error('[JARVIS] ' + label),
    maxRequests: Number(process.env.JARVIS_MAX_REQUESTS ?? 1),
    onAttempt: (attempt, max) => console.log(`[JARVIS] Gemini request ${attempt}/${max}`)})
    .listen(Number(process.env.PORT ?? 8787), '127.0.0.1', () => console.log('JARVIS gateway ready on loopback.'));
}
