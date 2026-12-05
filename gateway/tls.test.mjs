import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {execFileSync} from 'node:child_process';
import {request} from 'node:https';
import {gateway,mockText} from './server.mjs';

test('pinned HTTPS mock round-trip over loopback; unknown certificate rejected', async()=>{
  const temp=mkdtempSync(join(tmpdir(),'jarvis-tls-'));
  const config=join(temp,'openssl.cnf');
  writeFileSync(config,'[req]\ndistinguished_name=dn\nx509_extensions=ext\nprompt=no\n[dn]\nCN=USB test\n[ext]\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:127.0.0.1\n');
  let server;
  try {
    execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-days','1','-config',config,'-keyout',join(temp,'key.pem'),'-out',join(temp,'cert.pem')],{stdio:'ignore'});
    const cert=readFileSync(join(temp,'cert.pem')), key=readFileSync(join(temp,'key.pem')), token='c'.repeat(64);
    server=gateway({token,tls:{cert,key},fetchImpl:()=>{throw Error('no external API in mock');}});
    await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(0,'127.0.0.1',resolve);});
    const w=Buffer.alloc(46);
    w.write('RIFF',0);w.writeUInt32LE(38,4);w.write('WAVEfmt ',8);w.writeUInt32LE(16,16);
    w.writeUInt16LE(1,20);w.writeUInt16LE(1,22);w.writeUInt32LE(16000,24);w.writeUInt32LE(32000,28);
    w.writeUInt16LE(2,32);w.writeUInt16LE(16,34);w.write('data',36);w.writeUInt32LE(2,40);w.writeInt16LE(123,44);
    const send=ca=>new Promise((resolve,reject)=>{
      const req=request({hostname:'127.0.0.1',port:server.address().port,path:'/v1/transcribe',method:'POST',ca,
        headers:{Authorization:'Bearer '+token,'Content-Type':'audio/wav','Content-Length':w.length,'X-Jarvis-Mode':'mock'}},res=>{
        res.setEncoding('utf8');let out='';res.on('data',c=>out+=c);res.on('end',()=>resolve([res.statusCode,out]));
      });req.on('error',reject);req.end(w);
    });
    await assert.rejects(send(undefined));
    assert.deepEqual(await send(cert),[200,mockText]);
  } finally {
    if (server?.listening) await new Promise(resolve=>server.close(resolve));
    rmSync(temp,{recursive:true,force:true});
  }
});
