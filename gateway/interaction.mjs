export const geminiUrl = 'https://generativelanguage.googleapis.com/v1beta/interactions';
export function transcript(result) {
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

export function transcriptionRequest(wav, geminiKey, signal) {
  return {
    method: 'POST', redirect: 'error', signal,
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
  };
}
