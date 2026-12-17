// Synchronous recognition only. Both the resource and host are pinned to Singapore.
const location='asia-southeast1';

export function chirp(project,token) {
  if (typeof token!=='string' || !/^[!-~]{1,16384}$/.test(token)) throw Error('Missing service identity');
  return {
    url:`https://${location}-speech.googleapis.com/v2/projects/${project}/locations/${location}/recognizers/_:recognize`,
    request(wav,signal) {
      return {
        method:'POST',redirect:'error',signal,
        headers:{Authorization:'Bearer '+token,'Content-Type':'application/json'},
        body:JSON.stringify({
          config:{
            autoDecodingConfig:{},model:'chirp_2',languageCodes:['ja-JP'],
            adaptation:{phraseSets:[{inlinePhraseSet:{phrases:[{value:'ジャービス'}]}}]},
          },
          content:wav.toString('base64'),
        }),
      };
    },
    transcript,
  };
}

function transcript(response) {
  if (!Array.isArray(response?.results) || 'error' in response) return null;
  let text='';
  for (const result of response.results) {
    // Never turn a partial or alternate hypothesis into a local voice command.
    if (!Array.isArray(result?.alternatives) || result.error ||
        (result.channelTag!==undefined && result.channelTag!==1)) return null;
    const part=result.alternatives[0]?.transcript;
    if (typeof part!=='string' || !part.trim() || text.length+part.length>4000 ||
        !part.isWellFormed() || /[\u0000-\u001f\u007f]/u.test(part)) return null;
    // Sequential Japanese fragments need no inserted spaces. Preserve provider spacing.
    text+=part;
  }
  return text.trim() || null;
}
