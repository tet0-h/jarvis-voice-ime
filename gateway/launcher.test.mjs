import {test} from 'node:test';
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {mkdir, mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

const launcher = fileURLToPath(new URL('../scripts/start-gemini.sh', import.meta.url));

async function expectLaunch(args, expectedLimit) {
  const home = await mkdtemp(join(tmpdir(),'jarvis-launcher-'));
  const bin = join(home,'.vite-plus','bin');
  const log = join(home,'adb-events');
  let child;
  try {
    await mkdir(bin,{recursive:true});
    await writeFile(join(bin,'node'), `#!/bin/bash
if [[ $1 == "-e" ]]; then exit 0; fi
[[ $1 == gateway/server.mjs ]] || exit 2
printf 'gateway %s:%s\\n' "$JARVIS_MODE" "$JARVIS_MAX_REQUESTS"
exec sleep 30
`,{mode:0o700});
    const adb = join(bin,'adb-stub');
    await writeFile(adb,`#!/bin/bash
printf '%s\\n' "$*" >> "$JARVIS_TEST_EVENTS"
case "$*" in
  *"shell -T "*) cat >/dev/null ;;
esac
`,{mode:0o700});
    child = spawn('/bin/bash',[launcher,...args],{
      env:{HOME:home,TMPDIR:home,PATH:'/usr/bin:/bin',
        ADB:adb,GEMINI_API_KEY:'test-placeholder',JARVIS_TEST_EVENTS:log},
      stdio:['ignore','pipe','pipe'],
    });
    let output = '';
    child.stdout.setEncoding('utf8');
    child.stdout.on('data',chunk=>{
      output+=chunk;
      if (output.includes('gateway gemini:')) child.kill('SIGTERM');
    });
    const exitCode = await new Promise((resolve,reject)=>{
      const alarm=setTimeout(()=>{child.kill('SIGTERM');reject(Error('launcher did not exit'));},5000);
      child.once('error',err=>{clearTimeout(alarm);reject(err);});
      child.once('close',code=>{clearTimeout(alarm);resolve(code);});
    });
    assert.equal(exitCode,143);
    assert.match(output,new RegExp('gateway gemini:' + expectedLimit + '\\n'));
    const events=(await readFile(log,'utf8')).split('\n');
    assert.equal(events.filter(line=>line.includes('reverse --no-rebind')).length,1);
    assert.equal(events.filter(line=>line.includes('reverse --remove')).length,1);
    const filesRemoved=events.findIndex(line=>line.includes('rm -f files/jarvis-mode'));
    assert(filesRemoved>=0 && filesRemoved<events.findIndex(line=>line.includes('reverse --remove')));
  } finally {
    if (child?.exitCode === null) child.kill('SIGTERM');
    await rm(home,{force:true,recursive:true});
  }
}

test('launcher keeps the one-send default and opts into an eight-send session', async()=>{
  await expectLaunch([],1);
  await expectLaunch(['--session'],8);
});
