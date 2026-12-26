// One synchronous request to Google Cloud, authenticated as the Cloud Run service.
export const BASE_VOCABULARY=['ジャービス'];
export const MAX_VOCABULARY_TERMS=50;
export const MAX_VOCABULARY_TERM_LENGTH=60;

export function validVocabularyTerm(term) {
  if (typeof term!=='string') return null;
  const trimmed=term.trim();
  if (!trimmed || trimmed.length>MAX_VOCABULARY_TERM_LENGTH ||
      !trimmed.isWellFormed() || /[\u0000-\u001f\u007f]/u.test(trimmed)) return null;
  return trimmed;
}

export function mergeVocabulary(extra=[]) {
  if (!Array.isArray(extra)) throw Error('Invalid vocabulary');
  const merged=[...BASE_VOCABULARY];
  const seen=new Set(merged);
  for (const raw of extra) {
    const term=validVocabularyTerm(raw);
    if (!term) throw Error('Invalid vocabulary term');
    if (seen.has(term)) continue;
    if (merged.length>=MAX_VOCABULARY_TERMS) break;
    seen.add(term);
    merged.push(term);
  }
  return merged;
}

export function vertexTranscribe(project,token) {
  if (!/^[a-z][a-z0-9-]{4,28}[a-z0-9]$/.test(project ?? '')) throw Error('Invalid project');
  if (typeof token!=='string' || !/^[!-~]{1,16384}$/.test(token)) throw Error('Missing service identity');
  return {
    url:`https://aiplatform.googleapis.com/v1/projects/${project}/locations/global/publishers/google/models/gemini-3.5-transcribe:generateContent`,
    request(wav,signal,options) {
      return {
        method:'POST',redirect:'error',signal,
        headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},
        body:JSON.stringify({
          contents:[{role:'user',parts:[{inlineData:{mimeType:'audio/wav',data:wav.toString('base64')}}]}],
          generationConfig:{audioTranscriptionConfig:{
            languageCodes:['ja-JP'],customVocabulary:mergeVocabulary(options?.vocabulary ?? []),
          }},
        }),
      };
    },
    transcript,
  };
}

export function transcript(response) {
  if (!Array.isArray(response?.candidates) || response.candidates.length!==1 ||
      'error' in response || response.promptFeedback?.blockReason) return null;
  const {finishReason,content}=response.candidates[0] ?? {};
  if (finishReason!=='STOP' || content?.role!=='model' || !Array.isArray(content.parts)) return null;
  let text='';
  for (const part of content.parts) {
    if (part?.thought || part?.functionCall || part?.executableCode || part?.inlineData) return null;
    const segment=part?.text ?? part?.audioTranscription?.text;
    if (typeof segment!=='string' || !segment.trim() || text.length+segment.length>4000 ||
        !segment.isWellFormed() || /[\u0000-\u001f\u007f]/u.test(segment)) return null;
    text+=segment;
  }
  return text.trim() || null;
}
