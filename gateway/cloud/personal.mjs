import {personalStore} from './firestore.mjs';
import {personalAccess,redeem,validOrigin,validatePersonal} from './personal-policy.mjs';
import {serveRelay,serviceToken} from './speech.mjs';
import {validateEditRequest,vertexEdit} from './vertex-edit.mjs';
import {vertexTranscribe} from './vertex-transcribe.mjs';

const EDIT_FLAG='vertex-gemini-3.5-flash-lite-global';

function start(env) {
  const port=Number(env.PORT);
  const url=env.JARVIS_PERSONAL_URL;
  const editFlag=env.JARVIS_ENABLE_PERSONAL_EDIT ?? '';
  if (process.argv.length!==2 || !env.K_SERVICE || !env.K_REVISION || env.FIRESTORE_EMULATOR_HOST ||
      env.JARVIS_TRIAL || env.JARVIS_ENABLE_TRANSCRIBE || !validOrigin(url) ||
      env.JARVIS_ENABLE_PERSONAL!=='vertex-gemini-3.5-transcribe-global' ||
      (editFlag!=='' && editFlag!==EDIT_FLAG) ||
      'JARVIS_PERSONAL_API_KEY' in env || 'JARVIS_VOICE_API_KEY' in env || 'GEMINI_API_KEY' in env ||
      !Number.isInteger(port) || port<1 || port>65535) throw Error('Invalid personal configuration');
  const db=personalStore({project:env.JARVIS_PROJECT,accessToken:serviceToken},validatePersonal);
  const edit=editFlag===EDIT_FLAG ? {
    path:'/v1/personal/edit',
    mode:'personal-edit-vertex-v1',
    validate:validateEditRequest,
    prepare:async signal=>vertexEdit(env.JARVIS_PROJECT,await serviceToken(signal)),
  } : undefined;
  serveRelay({db,port,prepare:async signal=>vertexTranscribe(env.JARVIS_PROJECT,await serviceToken(signal)),
    path:'/v1/personal/voice',mode:'personal-voice-vertex-v1',ready:'Personal voice ready',edit,
    admit:(initial,token,host)=>url==='https://'+host ? personalAccess(initial,url,token) : {status:401},
    register:(s,host,secret,device,until)=>url==='https://'+host ? redeem(s,url,secret,device,until) : 401});
}
try { start(process.env); }
catch { console.error('Invalid personal voice configuration'); process.exitCode=1; }
