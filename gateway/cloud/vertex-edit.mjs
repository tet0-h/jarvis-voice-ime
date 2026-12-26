// One synchronous structured-edit request to Google Cloud Gemini 3.5 Flash-Lite,
// authenticated as the Cloud Run service. Never returns arbitrary executable commands.
import {MAX_VOCABULARY_TERMS,validVocabularyTerm} from './vertex-transcribe.mjs';

export const EDIT_MODEL='gemini-3.5-flash-lite';
export const MAX_DRAFT_LENGTH=4000;
export const MAX_INSTRUCTION_LENGTH=200;
export const MAX_MESSAGE_LENGTH=200;
export const MAX_PATCHES=20;
const ALLOWED_STATUS=new Set(['proposal','clarify','no_change']);

const RESPONSE_SCHEMA={
  type:'OBJECT',
  required:['status','message','patches'],
  properties:{
    status:{type:'STRING',enum:['proposal','clarify','no_change']},
    message:{type:'STRING'},
    patches:{
      type:'ARRAY',
      items:{
        type:'OBJECT',
        required:['start','end','original','replacement'],
        properties:{
          start:{type:'INTEGER'},
          end:{type:'INTEGER'},
          original:{type:'STRING'},
          replacement:{type:'STRING'},
        },
      },
    },
  },
};

const SYSTEM_INSTRUCTION=[
  'You are a strict text-patch assistant for a Japanese/English voice IME draft.',
  'Edit ONLY the provided draft according to the user instruction.',
  'Never invent new facts, never answer questions, and never output anything outside the JSON schema.',
  'Return UTF-16 code unit offsets (start, end) into draft such that draft.slice(start, end) === original.',
  'Patches must be non-overlapping, sorted by start ascending, and must not split UTF-16 surrogate pairs.',
  'If the instruction is ambiguous or risks changing the user meaning, return status="clarify", patches=[], and a brief Japanese question in message.',
  'If the draft already satisfies the instruction, return status="no_change", patches=[], and a brief Japanese message.',
  'Otherwise return status="proposal" with 1 to 20 minimal patches and a brief Japanese summary in message.',
].join('\n');

function isPlainObject(value) {
  return value!==null && typeof value==='object' && !Array.isArray(value);
}

function validMultilineText(value,maxLength) {
  return typeof value==='string' && value.length<=maxLength &&
    value.isWellFormed() && !/[\u0000-\u0009\u000b-\u001f\u007f]/u.test(value);
}

function validSingleLineText(value,maxLength) {
  return typeof value==='string' && value.length>=1 && value.length<=maxLength &&
    value.isWellFormed() && !/[\u0000-\u001f\u007f]/u.test(value);
}

function splitsSurrogatePair(text,index) {
  if (index<=0 || index>=text.length) return false;
  const prev=text.charCodeAt(index-1);
  const next=text.charCodeAt(index);
  return prev>=0xd800 && prev<=0xdbff && next>=0xdc00 && next<=0xdfff;
}

export function validateEditRequest(raw) {
  if (!isPlainObject(raw)) return null;
  for (const key of Object.keys(raw)) {
    if (key!=='draft' && key!=='instruction' && key!=='vocabulary') return null;
  }
  const {draft,instruction}=raw;
  if (!validMultilineText(draft,MAX_DRAFT_LENGTH) || draft.trim().length===0) return null;
  if (typeof instruction!=='string') return null;
  const cleanInstruction=instruction.trim();
  if (!validSingleLineText(cleanInstruction,MAX_INSTRUCTION_LENGTH)) return null;
  const vocabulary=[];
  if (raw.vocabulary!==undefined) {
    if (!Array.isArray(raw.vocabulary) || raw.vocabulary.length>MAX_VOCABULARY_TERMS) return null;
    const seen=new Set();
    for (const item of raw.vocabulary) {
      const term=validVocabularyTerm(item);
      if (!term) return null;
      if (seen.has(term)) continue;
      seen.add(term);
      vocabulary.push(term);
    }
  }
  return {draft,instruction:cleanInstruction,vocabulary};
}

export function validateProposalObject(raw,draft) {
  if (!isPlainObject(raw)) return null;
  for (const key of Object.keys(raw)) {
    if (key!=='status' && key!=='message' && key!=='patches') return null;
  }
  const {status,message,patches}=raw;
  if (typeof status!=='string' || !ALLOWED_STATUS.has(status)) return null;
  if (typeof message!=='string') return null;
  const cleanMessage=message.trim();
  if (!validSingleLineText(cleanMessage,MAX_MESSAGE_LENGTH)) return null;
  if (!Array.isArray(patches)) return null;
  if (status!=='proposal') {
    if (patches.length!==0) return null;
    return {status,message:cleanMessage,patches:[]};
  }
  if (patches.length<1 || patches.length>MAX_PATCHES) return null;
  const normalized=[];
  for (const patch of patches) {
    if (!isPlainObject(patch)) return null;
    for (const key of Object.keys(patch)) {
      if (key!=='start' && key!=='end' && key!=='original' && key!=='replacement') return null;
    }
    const {start,end,original,replacement}=patch;
    if (!Number.isInteger(start) || !Number.isInteger(end)) return null;
    if (start<0 || end<=start || end>draft.length) return null;
    if (splitsSurrogatePair(draft,start) || splitsSurrogatePair(draft,end)) return null;
    if (typeof original!=='string' || draft.slice(start,end)!==original) return null;
    if (!validMultilineText(replacement,MAX_DRAFT_LENGTH)) return null;
    if (original===replacement) return null;
    normalized.push({start,end,original,replacement});
  }
  normalized.sort((a,b)=>a.start-b.start);
  for (let i=1;i<normalized.length;i++) {
    if (normalized[i-1].end>normalized[i].start) return null;
  }
  let result=draft;
  for (let i=normalized.length-1;i>=0;i--) {
    const p=normalized[i];
    result=result.slice(0,p.start)+p.replacement+result.slice(p.end);
  }
  if (result.length>MAX_DRAFT_LENGTH || result===draft || !result.isWellFormed()) return null;
  return {status,message:cleanMessage,patches:normalized};
}

export function validateEditProposal(response,draft) {
  if (!Array.isArray(response?.candidates) || response.candidates.length!==1 ||
      'error' in response || response.promptFeedback?.blockReason) return null;
  const {finishReason,content}=response.candidates[0] ?? {};
  if (finishReason!=='STOP' || content?.role!=='model' || !Array.isArray(content.parts)) return null;
  let jsonText='';
  for (const part of content.parts) {
    if (part?.thought || part?.functionCall || part?.executableCode || part?.inlineData) return null;
    if (typeof part?.text!=='string' || jsonText.length+part.text.length>32768 || !part.text.isWellFormed()) return null;
    jsonText+=part.text;
  }
  let parsed;
  try {
    parsed=JSON.parse(jsonText);
  } catch {
    return null;
  }
  return validateProposalObject(parsed,draft);
}

export function vertexEdit(project,token) {
  if (!/^[a-z][a-z0-9-]{4,28}[a-z0-9]$/.test(project ?? '')) throw Error('Invalid project');
  if (typeof token!=='string' || !/^[!-~]{1,16384}$/.test(token)) throw Error('Missing service identity');
  return {
    url:`https://aiplatform.googleapis.com/v1/projects/${project}/locations/global/publishers/google/models/${EDIT_MODEL}:generateContent`,
    request(payload,signal) {
      const userPrompt=JSON.stringify({
        draft:payload.draft,
        instruction:payload.instruction,
        ...(payload.vocabulary.length>0 ? {vocabulary:payload.vocabulary} : {}),
      });
      return {
        method:'POST',redirect:'error',signal,
        headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},
        body:JSON.stringify({
          systemInstruction:{parts:[{text:SYSTEM_INSTRUCTION}]},
          contents:[{role:'user',parts:[{text:userPrompt}]}],
          generationConfig:{
            temperature:0,
            maxOutputTokens:2048,
            thinkingConfig:{thinkingLevel:'MINIMAL'},
            responseMimeType:'application/json',
            responseSchema:RESPONSE_SCHEMA,
          },
        }),
      };
    },
    parse:validateEditProposal,
  };
}
