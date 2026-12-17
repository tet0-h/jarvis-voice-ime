import {timingSafeEqual} from 'node:crypto';
import {digest,label,origin} from './firestore.mjs';

export const perDevice=60, total=60, registrationMs=300000;
const dayMs=86400000, offset=9*3600000;
export const dayAt=ms=>Math.floor((ms+offset)/dayMs);
const hash=/^[a-f0-9]{64}$/;
const code=/^[0-9]{13}\.[a-f0-9]{64}$/;
const counter=(n,max)=>Number.isSafeInteger(n) && n>=0 && n<=max;
const same=(a,b)=>timingSafeEqual(Buffer.from(a),Buffer.from(b));
const validLabel=id=>typeof id==='string' && label.test(id) && !Object.hasOwn(Object.prototype,id);
export const validOrigin=url=>typeof url==='string' && url.length<=261 && origin.test(url) &&
  url.slice(8).split('.').every(part=>/^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(part));
const expiry=ticket=>Number(ticket.slice(0,13));

export function validatePersonal(s) {
  const slots=Object.entries(s?.devices ?? {});
  if (s?.version!==1 || typeof s.active!=='boolean' || !validOrigin(s.url) ||
      !counter(s.epoch,Number.MAX_SAFE_INTEGER) || !counter(s.day,1000000) ||
      !counter(s.used,total) || !s.devices || typeof s.devices!=='object' ||
      Array.isArray(s.devices) || slots.length>4 ||
      !slots.every(([id,d])=>validLabel(id) && d && counter(d.used,perDevice) &&
        (d.hash===null || (typeof d.hash==='string' && hash.test(d.hash))) &&
        (d.ticket===null || (typeof d.ticket==='string' && code.test(d.ticket) && d.hash===null))) ||
      slots.reduce((sum,[,d])=>sum+d.used,0)!==s.used ||
      !Array.isArray(s.spent) || s.spent.length>64 ||
      !s.spent.every(x=>typeof x==='string' && code.test(x))) throw Error('Invalid personal state');
  const ids=slots.map(([,d])=>d.hash ?? d.ticket).filter(Boolean).concat(s.spent);
  if (ids.length!==new Set(ids).size) throw Error('Duplicate registration');
  return s;
}

export function initialState(url) {
  return validatePersonal({version:1,url,active:true,epoch:0,day:dayAt(Date.now()),used:0,devices:{},spent:[]});
}

// Keep spent commitments only until their embedded deadline. Re-approval cannot
// extend that deadline, and an active device cannot be silently replaced.
export function operate(s,[action,id,ticket,...extra],now=Date.now()) {
  if (extra.length) return 400;
  s.spent=s.spent.filter(t=>expiry(t)>now);
  if (action==='stop' || action==='resume') {
    if (id!==undefined || ticket!==undefined) return 400;
    s.active=action==='resume';
    s.epoch++;
    for (const d of Object.values(s.devices)) if (d.ticket) {
      if (expiry(d.ticket)>now) s.spent.push(d.ticket);
      d.ticket=null;
    }
    return 200;
  }
  if (!validLabel(id)) return 400;
  const d=s.devices[id];
  if (action==='revoke' && d && ticket===undefined) {
    if (d.ticket && expiry(d.ticket)>now) s.spent.push(d.ticket);
    d.hash=null;
    d.ticket=null;
    return 200;
  }
  if (action!=='approve' || !s.active || !code.test(ticket) ||
      expiry(ticket)<=now || expiry(ticket)>now+registrationMs || s.spent.includes(ticket) ||
      s.spent.length>=60 || (!d && Object.keys(s.devices).length>=4) ||
      d?.hash || (d?.ticket && expiry(d.ticket)>now) ||
      Object.values(s.devices).some(x=>x.ticket===ticket)) return 409;
  s.devices[id]={hash:null,ticket,used:d?.used ?? 0};
  return 200;
}

export function redeem(s,url,secret,device,until,now=Date.now()) {
  if (!s.active) return 410;
  if (s.url!==url || !hash.test(secret) || !hash.test(device) || !/^[0-9]{13}$/.test(until)) return 401;
  if (+until<=now || +until>now+registrationMs) return 410;
  const proof=digest(['jarvis-pair-v1',url,until,secret,device].join('\n'));
  const ticket=until+'.'+proof;
  const slots=Object.values(s.devices);
  const d=slots.find(x=>x.ticket && same(x.ticket,ticket));
  if (!d || slots.some(x=>x.hash===device)) return 401;
  s.spent=s.spent.filter(t=>expiry(t)>now);
  s.spent.push(ticket);
  d.ticket=null;
  d.hash=device;
  return 200;
}

// JST is derived solely from server time. Never reset counters after clock rollback.
export function personalAccess(initial,url,token) {
  const key=digest('jarvis-device-v1\n'+token);
  const day=dayAt(Date.now());
  const deadline=(day+1)*dayMs-offset;
  function check(s,reserve=false,limit=true) {
    if (!s.active || initial.epoch!==s.epoch || day!==dayAt(Date.now()) || s.day>day) return 410;
    if (s.url!==url) return 401;
    const d=Object.values(s.devices).find(x=>x.hash && same(x.hash,key));
    if (!d) return 401;
    if (limit && s.day===day && (s.used>=total || d.used>=perDevice)) return 429;
    if (reserve) {
      if (s.day<day) {
        s.day=day;
        s.used=0;
        for (const x of Object.values(s.devices)) x.used=0;
      }
      d.used++;
      s.used++;
    }
    return 200;
  }
  return {deadline,status:check(initial),reserve:s=>check(s,true),current:s=>check(s,false,false)};
}
