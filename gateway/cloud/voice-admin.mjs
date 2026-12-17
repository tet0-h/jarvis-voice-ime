// Separate operator entry point. No emulator, public admin routes or budget reset.
import {voiceStore} from './firestore.mjs';
import {manage,readOperatorToken} from './admin.mjs';

async function main([target,...args],env) {
  if (target!=='--cloud' || env.K_SERVICE || env.FIRESTORE_EMULATOR_HOST || process.stdin.isTTY ||
      !['init','issue','revoke','stop'].includes(args[0])) throw Error('Invalid operator command');
  let token;
  const db=voiceStore({project:env.JARVIS_PROJECT,trial:env.JARVIS_TRIAL,
    accessToken:signal=>token ??= readOperatorToken(signal)});
  await manage(db,args,false,{suffix:'.jarvis-voice',header:'JARVIS-CLOUD-VOICE-1',path:'/v1/voice'});
}
main(process.argv.slice(2),process.env).catch(()=>{
  console.error('Voice trial operation failed. Check state and revoke any uncertain issue.');
  process.exitCode=1;
});
