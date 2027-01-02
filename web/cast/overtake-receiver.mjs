// Optional event-only extension. A malformed payload cannot invalidate map/tower frames.
const integer=(v,min,max)=>Number.isSafeInteger(v)&&v>=min&&v<=max;
const duration=v=>Number.isInteger(v)&&v>=1000&&v<=3000&&v%100===0?v:1000;
const driver=v=>typeof v==='string'&&/^[0-9]{1,3}$/.test(v);
export function overtakePlacement(fit) {
  return {
    left: fit.left + fit.width * 0.05,
    top: fit.top + Math.max(12, fit.height * 0.03),
    maxWidth: fit.width * 0.9,
  };
}

export function decodeOvertakes(p){
  if(!p||p.version!==1||!integer(p.size,60,150)||!integer(p.opacity,30,100)||
     typeof p.sound!=='boolean'||!Array.isArray(p.events)||p.events.length>16)return null;
  const events=[];
  for(const e of p.events){
    if(!Array.isArray(e)||e.length!==8||!integer(e[0],0,1)||!driver(e[1])||
       !driver(e[2])||e[1]===e[2]||!integer(e[3],0,604800000)||
       !(e[4]===null||integer(e[4],0,5000))||!(e[5]===null||integer(e[5],1,24))||
       !(e[6]===null||integer(e[6],1,24))||!integer(e[7],0,3)||
       (e[0]===0?e[4]===null:!(e[5]!==null&&e[6]!==null&&e[6]<e[5])))return null;
    events.push({kind:e[0],driver:e[1],opponent:e[2],position:e[3],gap:e[4],
      from:e[5],to:e[6],condition:e[7],id:e.slice(0,4).join(':')});
  }
  return {size:p.size,opacity:p.opacity,sound:p.sound,events,durationMs:duration(p.durationMs)};
}

export class OvertakePresentation {
  constructor(){this.reset();}
  reset(){this.epoch=null;this.seen=new Set();this.confirmed=new Map();this.pending=[];this.visible=[];this.primed=false;this.lastPosition=null;}
  suspend(){this.pending=[];this.visible=[];this.primed=false;this.lastPosition=null;}
  update(payload,position,now,epoch,ready,capacity){
    if(epoch!==this.epoch){this.reset();this.epoch=epoch;}
    if(!payload||!ready||!Number.isFinite(position)||!Number.isFinite(now)){this.suspend();return [];}
    if(this.lastPosition!==null&&(position<this.lastPosition-100||position-this.lastPosition>2500)){
      this.suspend();this.seen.clear();this.confirmed.clear();
    }
    this.lastPosition=position;
    // Process confirmations before predictions even when the same packet
    // arrives in reverse order. A later challenge between the pair is new.
    const pair=e=>e.driver+':'+e.opponent;
    for(const [key,at] of this.confirmed)if(position-at>2000)this.confirmed.delete(key);
    for(const e of payload.events){
      if(e.kind!==1||e.position>position||position-e.position>2000)continue;
      const key=pair(e);
      this.confirmed.set(key,Math.max(e.position,this.confirmed.get(key)??-1));
    }
    while(this.confirmed.size>128)this.confirmed.delete(this.confirmed.keys().next().value);
    const obsolete=e=>e.kind===0&&e.position<=(this.confirmed.get(pair(e))??-1);
    if(!this.primed){
      // Initial/seek/reconnect and resume snapshots are not new events.
      for(const e of payload.events)if(e.position<=position)this.seen.add(e.id);
      this.primed=true;
    }
    this.visible=this.visible.filter(e=>now-e.since<e.durationMs);
    const eligible=new Set(payload.events.map(e=>e.id));
    this.pending=this.pending.filter(e=>e.kind===1||eligible.has(e.id)&&!obsolete(e));
    for(const e of payload.events){
      if(obsolete(e)||this.seen.has(e.id)||position-e.position>2000||e.position-position>2000)continue;
      if(this.pending.some(x=>x.id===e.id))continue;
      this.pending.push(e);
    }
    this.pending=this.pending.filter(e=>position-e.position<=2000);
    this.pending.sort((a,b)=>b.kind-a.kind||a.position-b.position);
    while(this.pending.length>16){const e=this.pending.pop();this.seen.add(e.id);}
    const limit=Math.max(1,Math.min(3,capacity|0));
    for(;;){
      const i=this.pending.findIndex(e=>e.kind===1&&e.position<=position);
      if(i<0)break;
      const e=this.pending[i];
      const match=this.visible.findIndex(x=>x.kind===0&&x.driver===e.driver&&x.opponent===e.opponent&&x.position<=e.position);
      const replace=match>=0?match:this.visible.length>=limit?this.visible.findIndex(x=>x.kind===0):-1;
      if(replace<0&&this.visible.length>=limit)break;
      this.pending.splice(i,1);this.seen.add(e.id);
      const next={...e,since:now,durationMs:duration(payload.durationMs)};
      if(replace>=0)this.visible[replace]=next;else this.visible.push(next);
    }
    while(this.visible.length<limit){
      const i=this.pending.findIndex(e=>e.position<=position);
      if(i<0)break;
      const e=this.pending.splice(i,1)[0];
      this.seen.add(e.id);
      this.visible.push({...e,since:now,durationMs:duration(payload.durationMs)});
    }
    while(this.seen.size>128)this.seen.delete(this.seen.values().next().value);
    return this.visible.slice();
  }
}
