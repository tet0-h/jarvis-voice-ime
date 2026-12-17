// No device or pairing secrets on the operator side, only a public commitment.
import {personalStore} from './firestore.mjs';
import {readOperatorToken} from './admin.mjs';
import {initialState,operate,validOrigin,validatePersonal} from './personal-policy.mjs';

async function main([target,...args],env) {
  const url=env.JARVIS_PERSONAL_URL;
  if (target!=='--cloud' || !validOrigin(url) || env.K_SERVICE || env.FIRESTORE_EMULATOR_HOST ||
      process.stdin.isTTY || !['init','approve','revoke','stop','resume'].includes(args[0]))
    throw Error('Invalid operator command');
  let token;
  const db=personalStore({project:env.JARVIS_PROJECT,
    accessToken:signal=>token ??= readOperatorToken(signal)},validatePersonal);
  const signal=AbortSignal.timeout(8000);
  if (args[0]==='init' && args.length===1) return db.create(initialState(url),signal);
  const code=await db.transaction(s=>s.url===url ? operate(s,args) : 401,signal);
  if (code!==200) throw Error('Denied');
}
main(process.argv.slice(2),process.env).catch(()=>{
  console.error('Personal operation failed. Verify state before proceeding.');
  process.exitCode=1;
});
