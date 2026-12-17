import {voiceStore,digest,authorize,check} from './firestore.mjs';
import {serveSpeech,serviceToken} from './speech.mjs';

function start(env) {
  const port=Number(env.PORT),cutoff=Number(env.JARVIS_CLOSE_MS);
  // This dedicated variable is supplied only by a pinned Secret Manager version.
  const key=env.JARVIS_VOICE_API_KEY;
  if (process.argv.length!==2 || !env.K_SERVICE || !env.K_REVISION || env.FIRESTORE_EMULATOR_HOST ||
      env.JARVIS_ENABLE_TRANSCRIBE!=='gemini-3.5-transcribe' || !key || !/^[!-~]{1,4096}$/.test(key) ||
      !Number.isInteger(port) || port<1 || port>65535 ||
      !Number.isSafeInteger(cutoff) || cutoff<1 || cutoff>Date.now()+900000) throw Error('Invalid configuration');
  const db=voiceStore({project:env.JARVIS_PROJECT,trial:env.JARVIS_TRIAL,accessToken:serviceToken});
  serveSpeech({db,key,port,cutoff,path:'/v1/voice',mode:'cloud-voice',ready:'Voice trial ready',
    admit(initial,token,host) {
      const hash=digest(token);
      const deadline=Math.min(initial.deadline,cutoff);
      return {deadline,status:check(initial,hash,host),
        reserve(state) {
          const status=check(state,hash,host);
          if (status!==200) return status;
          if (state.start!==initial.start || Date.now()>=deadline) return 410;
          state.remaining--;
          return 200;
        },
        current:state=>state.start===initial.start ? authorize(state,hash,host) : 410};
    }});
}
try { start(process.env); }
catch { console.error('Invalid voice trial configuration'); process.exitCode=1; }
