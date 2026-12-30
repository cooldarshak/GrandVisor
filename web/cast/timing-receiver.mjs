/** Bounded CAF display-state protocol. No media URL, token, license or video pixels. */
import {decodeOvertakes} from './overtake-receiver.mjs';
const MAX_BYTES=128000, CHUNK=16000, MAX_ROWS=24;
const integer=(v,min=0,max=Number.MAX_SAFE_INTEGER)=>Number.isSafeInteger(v)&&v>=min&&v<=max;
const finite=(v,min=-1e7,max=1e7)=>Number.isFinite(v)&&v>=min&&v<=max;
const str=(v,max=80)=>typeof v==='string'&&v.length<=max;
const optional=(v,fn)=>v===null||v===undefined||fn(v);
const arr=(v,max)=>Array.isArray(v)&&v.length<=max;
const exact=(v,n)=>Array.isArray(v)&&v.length===n;
const driver=v=>typeof v==='string'&&/^[0-9]{1,3}$/.test(v);
const need=(ok)=>{if(!ok)throw Error('Invalid timing display packet');};
const panel=p=>p===null||exact(p,4)&&finite(p[0],-100000,100000)&&finite(p[1],-100000,100000)&&finite(p[2],1,100000)&&finite(p[3],1,100000);
const sector=s=>s===null||exact(s,4)&&str(s[0],32)&&integer(s[1],0,15)&&arr(s[2],64)&&s[2].every(v=>integer(v,0,4096))&&str(s[3],32);
const safeText=v=>v===null||str(v);
const base64=s=>{
  need(typeof s==='string'&&s.length%4===0&&/^[A-Za-z0-9+/]*={0,2}$/.test(s));
  return Uint8Array.from(atob(s),c=>c.charCodeAt(0));
};
export class TimingChunks {
  clear(){this.pending=null;}
  accept(packet,now,epoch=null){
    if(packet?.kind!=='chunk'){
      this.clear();
      need(new TextEncoder().encode(JSON.stringify(packet)).length<=30000);
      return packet;
    }
    need(str(packet.id,64)&&integer(packet.index,0,7)&&integer(packet.count,1,8)&&
         packet.index<packet.count&&str(packet.data,21336));
    if(packet.index===0)this.pending={id:packet.id,count:packet.count,next:0,started:now,parts:[],bytes:0,epoch};
    const p=this.pending;
    need(p&&p.id===packet.id&&p.epoch===epoch&&p.count===packet.count&&p.next===packet.index&&finite(now-p.started,0,5000));
    const bytes=base64(packet.data);
    need(bytes.length>0&&bytes.length<=CHUNK&&p.bytes+bytes.length<=MAX_BYTES);
    p.parts.push(bytes);p.bytes+=bytes.length;p.next++;
    if(p.next!==p.count)return null;
    const result=new Uint8Array(p.bytes);let offset=0;
    for(const part of p.parts){result.set(part,offset);offset+=part.length;}
    this.clear();
    return JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(result));
  }
}
function geometry(p){
  need(str(p.id,64)&&str(p.type)&&str(p.name)&&str(p.outline,16388)&&arr(p.drivers,MAX_ROWS)&&
       arr(p.corners,64)&&arr(p.sectors,64)&&typeof p.finish==='boolean'&&optional(p.startLine,v=>finite(v,0,1)));
  const bytes=base64(p.outline);
  need(bytes.length<=3072*4&&bytes.length%8===0);
  const view=new DataView(bytes.buffer,bytes.byteOffset,bytes.byteLength),outline=[];
  for(let i=0;i<bytes.length;i+=8){
    const x=view.getFloat32(i,true),y=view.getFloat32(i+4,true);need(finite(x)&&finite(y));outline.push([x,y]);
  }
  const drivers=new Map();
  for(const d of p.drivers){
    need(exact(d,6)&&driver(d[0])&&!drivers.has(d[0])&&str(d[1],8)&&integer(d[2],-2147483648,2147483647)&&d.slice(3).every(v=>str(v,32)));
    drivers.set(d[0],d);
  }
  for(const corner of [...p.corners,...p.sectors])need(exact(corner,3)&&integer(corner[0],0,1000)&&finite(corner[1])&&finite(corner[2]));
  const along=new Float64Array(outline.length);let length=0,area=0;
  for(let i=0;i<outline.length;i++){
    along[i]=length;const a=outline[i],b=outline[(i+1)%outline.length];
    length+=Math.hypot(b[0]-a[0],b[1]-a[1]);area+=a[0]*b[1]-b[0]*a[1];
  }
  return {...p,outline,drivers,along,length,ccw:area>0};
}
function table(p){
  need(integer(p.id)&&integer(p.clockEpoch)&&arr(p.rows,MAX_ROWS)&&arr(p.stoppedDrivers??[],MAX_ROWS));
  const numbers=new Set();
  for(const r of p.rows){
    need(exact(r,15)&&driver(r[0])&&!numbers.has(r[0])&&optional(r[1],v=>integer(v,1,99))&&
      typeof r[2]==='boolean'&&typeof r[3]==='boolean'&&optional(r[4],v=>integer(v,-99,99))&&
      sector(r[5])&&sector(r[6])&&exact(r[7],3)&&r[7].every(sector)&&r.slice(8,12).every(safeText)&&
      integer(r[12],0,1000)&&optional(r[13],v=>integer(v,0,500))&&optional(r[14],v=>integer(v,0,8)));
    numbers.add(r[0]);
  }
  need((p.stoppedDrivers??[]).every(n=>driver(n)&&numbers.has(n)));
  // Sort once on publication, not on every paint. Canvas always begins at P1.
  return {...p,rows:[...p.rows].sort((a,b)=>(a[1]??Infinity)-(b[1]??Infinity))};
}
function validateCircle(c){
  if(c==null)return true;
  return integer(c.reference,1,600000)&&arr(c.ring,MAX_ROWS)&&c.ring.every(r=>exact(r,4)&&driver(r[0])&&integer(r[1],0,5)&&finite(r[2],0,1)&&finite(r[3],-10,10))&&
    arr(c.lane,MAX_ROWS)&&c.lane.every(r=>exact(r,2)&&driver(r[0])&&finite(r[1],0,1))&&
    c.gaps&&typeof c.gaps==='object'&&!Array.isArray(c.gaps)&&Object.keys(c.gaps).length<=MAX_ROWS&&Object.entries(c.gaps).every(([n,g])=>driver(n)&&str(g,24))&&
    optional(c.chosen,driver)&&optional(c.ghost,v=>finite(v,0,1))&&optional(c.near,v=>exact(v,2)&&driver(v[0])&&integer(v[1],-600000,600000))&&
    [-1,1].includes(c.turn)&&optional(c.laneStart,v=>finite(v,0,1))&&optional(c.laneSweep,v=>finite(v,0,1))&&
    arr(c.corners,64)&&c.corners.every(v=>exact(v,2)&&integer(v[0],0,1000)&&finite(v[1],0,1))&&
    optional(c.lap,v=>integer(v,0,1000))&&integer(c.green,0,100)&&integer(c.loss,0,600000)&&optional(c.stops,v=>integer(v,0,1000))&&
    typeof c.saved==='boolean'&&typeof c.toLeader==='boolean'&&integer(c.condition,0,5);
}
function frame(p){
  need(integer(p.sequence,1)&&integer(p.clockEpoch)&&integer(p.tableId)&&str(p.geometry,64)&&
    integer(p.position,0,604800000)&&integer(p.utc,0,4102444800000)&&
    ['TRACK','EDGE','PIT','OFF'].includes(p.mapMode)&&panel(p.map)&&panel(p.tower)&&
    finite(p.density,.25,10)&&finite(p.fontScale,.25,10)&&finite(p.rotation,-10000,10000)&&
    finite(p.mapOpacity,0,1)&&finite(p.towerOpacity,0,1)&&finite(p.dot,1,40)&&finite(p.label,1,80)&&
    finite(p.towerFont,.25,5)&&finite(p.towerHeader,0,10000)&&str(p.speedUnit,16)&&
    typeof p.tv==='boolean'&&optional(p.onTop,driver)&&optional(p.leader,driver)&&
    integer(p.condition,0,5)&&validateCircle(p.circle)&&
    optional(p.stop,v=>exact(v,5)&&driver(v[0])&&finite(v[1],0,1)&&finite(v[2],0,1)&&optional(v[3],driver)&&integer(v[4],-600000,600000))&&
    optional(p.resumption,v=>exact(v,3)&&integer(v[0],0,4102444800000)&&integer(v[1],0,4102444800000)&&str(v[2]))&&arr(p.yellow,64)&&p.yellow.every(y=>exact(y,2)&&integer(y[0],0,1000)&&integer(y[1],1,2))&&
    exact(p.header,5)&&str(p.header[0])&&str(p.header[1])&&integer(p.header[2],-2147483648,2147483647)&&str(p.header[3])&&
    arr(p.header[4],6)&&p.header[4].every(w=>str(w,32))&&optional(p.message,v=>str(v,220))&&arr(p.cars,MAX_ROWS));
  const seen=new Set();
  for(const c of p.cars){
    need(Array.isArray(c)&&c.length>=6&&c.length<=16&&c.length%2===0&&driver(c[0])&&!seen.has(c[0])&&
      integer(c[5],0,5)&&c.slice(1,5).every(v=>finite(v))&&c.slice(6).every(v=>finite(v)));
    seen.add(c[0]);
  }
  if(Object.prototype.hasOwnProperty.call(p,'overtakes'))p.overtakes=decodeOvertakes(p.overtakes);
  return p;
}
// Frame-owned immutable Hermite endpoints and tangents. Reuse them for
// display-cadence motion rather than rebuilding point arrays every RAF.
const motionCache=new WeakMap();
function motionFor(frame){
  if(motionCache.has(frame))return motionCache.get(frame);
  const motion=frame.cars.map(c=>{
    const points=[[c[1],c[2]],[c[3],c[4]]];
    for(let i=6;i<c.length;i+=2)points.push([c[i],c[i+1]]);
    const last=points.length-1,segments=[];
    const tangent=(x,y)=>x*y<=0?0:2*x*y/(x+y);
    for(let i=0;i<last;i++){
      segments.push([0,1].map(axis=>{
        const a=points[i][axis],b=points[i+1][axis],p=points[Math.max(0,i-1)][axis],z=points[Math.min(last,i+2)][axis],s=b-a;
        return [a,b,i===0?s:tangent(a-p,s),i+1===last?s:tangent(s,z-b)];
      }));
    }
    return {number:c[0],state:c[5],last,segments};
  });
  motionCache.set(frame,motion);return motion;
}
function sampleCars(frame,steps){
  return motionFor(frame).map(c=>{
    const t=Math.min(steps,c.last),i=Math.min(Math.floor(t),c.last-1),q=t-i,q2=q*q,q3=q2*q;
    const sample=([a,b,m0,m1])=>Math.max(Math.min(a,b),Math.min(Math.max(a,b),
      (2*q3-3*q2+1)*a+(q3-2*q2+q)*m0+(-2*q3+3*q2)*b+(q3-q2)*m1));
    return {number:c.number,x:sample(c.segments[i][0]),y:sample(c.segments[i][1]),state:c.state};
  });
}
export class ReceiverTimingState {
  constructor(){this.chunks=new TimingChunks();this.reset();}
  reset(){this.id='';this.sender='';this.geometry=null;this.pendingGeometry=null;this.table=null;this.activeTable=null;this.activeTableAt=-1;this.frame=null;this.epoch=-1;this.sequence=0;this.minimumEpoch=0;this.received=-1;this.tableReceived=-1;this.chunks.clear();this.revision=(this.revision??0)+1;}
  begin(id,sender){this.reset();need(str(id,80)&&id.length>0&&str(sender,200));this.id=id;this.sender=sender;}
  seek(){this.minimumEpoch=Math.max(this.minimumEpoch,this.epoch+1);this.frame=null;this.table=null;this.pendingGeometry=null;this.activeTable=null;this.activeTableAt=-1;this.received=-1;this.tableReceived=-1;this.chunks.clear();this.revision++;}
  accept(envelope,sender,now){
    if(!this.id||sender!==this.sender||envelope?.playbackId!==this.id||!integer(envelope.epoch)||envelope.epoch<this.minimumEpoch||envelope.epoch<this.epoch)return false;
    try{
      const p=this.chunks.accept(envelope.packet,now,envelope.epoch);
      if(!p)return false;
      need(p.version===1&&p.playbackId===this.id);
      if(p.kind!=='geometry')need(p.clockEpoch===envelope.epoch);
      if(p.kind==='geometry'){
        const g=geometry(p);
        // Keep the last complete set while its successor arrives. Never
        // expose a new circuit with the old frame or cross a seek boundary.
        this.pendingGeometry=g;
      }else if(p.kind==='table'){
        const t=table(p);
        if(t.clockEpoch<this.minimumEpoch||t.clockEpoch<this.epoch||
          this.table&&(t.clockEpoch<this.table.clockEpoch||t.clockEpoch===this.table.clockEpoch&&t.id<this.table.id))return false;
        if(t.clockEpoch===this.table?.clockEpoch&&t.id===this.table.id){
          // A periodic refresh may extend freshness only for the same rows.
          if(JSON.stringify(t.rows)!==JSON.stringify(this.table.rows)||
              JSON.stringify(t.stoppedDrivers??[])!==JSON.stringify(this.table.stoppedDrivers??[]))return false;
          if(this.activeTable===this.table)this.activeTableAt=now;
        }else this.table=t;
        this.tableReceived=now;
      }else if(p.kind==='frame'){
        const f=frame(p);
        const nextGeometry=this.pendingGeometry??this.geometry;
        if(f.sequence<=this.sequence||f.clockEpoch<this.minimumEpoch||f.clockEpoch<this.epoch||
          f.geometry&&f.geometry!==nextGeometry?.id||
          this.table?.clockEpoch!==f.clockEpoch||this.table?.id!==f.tableId)return false;
        this.geometry=nextGeometry;this.pendingGeometry=null;
        this.activeTable=this.table;this.activeTableAt=this.tableReceived;
        this.epoch=f.clockEpoch;this.sequence=f.sequence;this.frame=f;this.received=now;this.revision++;
      }else return false;
      this.minimumEpoch=Math.max(this.minimumEpoch,envelope.epoch);
      if(this.frame&&this.frame.clockEpoch<this.minimumEpoch)this.frame=null;
      return true;
    }catch{this.chunks.clear();return false;}
  }
  snapshot(now,position,advancing){
    const f=this.frame;
    if(!f||!finite(position,0,604800000)||!finite(now-this.received,0,advancing?1500:10000))return null;
    const table=this.activeTable?.clockEpoch===f.clockEpoch&&this.activeTable?.id===f.tableId&&
      finite(now-this.activeTableAt,0,10000)?this.activeTable:null;
    // Never extrapolate beyond the last transmitted measured sample.
    const steps=Math.max(0,(position-f.position)/200);
    // Only the moving map painter consumes these cars. PIT is independently
    // keyed by its source packet, and a tower-only receiver does no motion math.
    let cars;
    const saturated=f.mapMode!=='OFF'&&f.cars.length>0&&(position-f.position < -300||f.cars.some(c=>steps>(c.length-4)/2));
    return {frame:f,geometry:this.geometry,table,get cars(){return cars??(cars=sampleCars(f,steps));},revision:this.revision,saturated,position};
  }
}
const argb=v=>'#'+(v>>>0).toString(16).padStart(8,'0').slice(2);
const pace=['#999','#ffd747','#5cdd79','#c38bff'];
function drawText(ctx,text,x,y,max){ctx.fillText(String(text??''),x,y,max);}
const mod=(v,n)=>((v%n)+n)%n;
const mapCache=new WeakMap();
const flagLabels=['','Safety car','Safety car in this lap','Virtual safety car','VSC ending','Red flag'];
const flagColor=c=>c===5?'#ff4444':c?'#ffd747':'#d5d5d5';
function projection(g,x,y){
  const n=g.outline.length;if(n<2||g.length<=0)return 0;
  let best=Infinity,index=0;
  for(let i=0;i<n;i++){const a=g.outline[i],d=(a[0]-x)**2+(a[1]-y)**2;if(d<best){best=d;index=i;}}
  let distance=g.along[index];best=Infinity;
  for(const i of [(index+n-1)%n,index]){
    const j=(i+1)%n,a=g.outline[i],b=g.outline[j],dx=b[0]-a[0],dy=b[1]-a[1],len2=dx*dx+dy*dy;
    const t=len2?Math.max(0,Math.min(1,((x-a[0])*dx+(y-a[1])*dy)/len2)):0;
    const d=(a[0]+dx*t-x)**2+(a[1]+dy*t-y)**2;
    if(d<best){best=d;distance=g.along[i]+Math.sqrt(len2)*t;}
  }
  return mod(distance/g.length,1);
}
function pointAt(g,f){
  if(g.outline.length<2||g.length<=0)return [0,0];
  const d=mod(f,1)*g.length;let lo=1,hi=g.outline.length;
  while(lo<hi){const mid=(lo+hi)>>1;if((g.along[mid]??g.length)<d)lo=mid+1;else hi=mid;}
  const i=lo-1,j=lo%g.outline.length,a=g.outline[i],b=g.outline[j];
  const span=(g.along[lo]??g.length)-g.along[i],t=span?(d-g.along[i])/span:0;
  return [a[0]+(b[0]-a[0])*t,a[1]+(b[1]-a[1])*t];
}
function ribbon(w,h,density,ccw){
  const inset=Math.min(15*density,w/4,h/4),l=inset,t=inset,r=w-inset,b=h-inset;
  const radius=Math.min(24*density,(r-l)/2,(b-t)/2),top=r-l-2*radius,side=b-t-2*radius,arc=Math.PI*radius/2;
  const perimeter=2*top+2*side+4*arc;
  function corner(cx,cy,angle,d){const a=(angle+90*d/arc)*Math.PI/180;return [cx+radius*Math.cos(a),cy+radius*Math.sin(a)];}
  return f=>{
    let d=mod((ccw?-f:f)*perimeter+top/2,perimeter);
    if(d<top)return [l+radius+d,t];d-=top;
    if(d<arc)return corner(r-radius,t+radius,-90,d);d-=arc;
    if(d<side)return [r,t+radius+d];d-=side;
    if(d<arc)return corner(r-radius,b-radius,0,d);d-=arc;
    if(d<top)return [r-radius-d,b];d-=top;
    if(d<arc)return corner(l+radius,b-radius,90,d);d-=arc;
    if(d<side)return [l,b-radius-d];d-=side;
    return corner(l+radius,t+radius,180,d);
  };
}
function mapGeometry(g,f,scene){
  const p=f.mapMode==='EDGE'?[0,0,scene.width,scene.height]:f.map;
  if(!p||!g||g.outline.length<4||g.length<=0)return null;
  const [x,y,w,h]=p,key=JSON.stringify([f.mapMode,p,f.rotation,f.density,f.fontScale,f.label]);
  const old=mapCache.get(g);if(old?.key===key)return old.value;
  const edge=f.mapMode==='EDGE';
  const margin=Math.min(Math.min(w,h)*.45,Math.max(22*f.density,2*f.label*f.density*f.fontScale));
  function fit(degrees){
    const rad=degrees*Math.PI/180,c=Math.cos(rad),s=Math.sin(rad);
    let minX=Infinity,minY=Infinity,maxX=-Infinity,maxY=-Infinity;
    for(const a of g.outline){const u=a[0]*c-a[1]*s,v=-(a[0]*s+a[1]*c);minX=Math.min(minX,u);maxX=Math.max(maxX,u);minY=Math.min(minY,v);maxY=Math.max(maxY,v);}
    const scale=Math.min((w-2*margin)/Math.max(.001,maxX-minX),(h-2*margin)/Math.max(.001,maxY-minY));
    return {scale,project:(a,b)=>[x+w/2+(a*c-b*s-(minX+maxX)/2)*scale,y+h/2+(-(a*s+b*c)-(minY+maxY)/2)*scale]};
  }
  let best=0,bestScale=-1;
  if(!edge)for(let angle=0;angle<180;angle+=5){const v=fit(angle).scale;if(v>bestScale){bestScale=v;best=angle;}}
  const edgePoint=edge?ribbon(w,h,f.density,g.ccw):null;
  const project=edge?(a,b)=>edgePoint(projection(g,a,b)):fit(best+f.rotation).project;
  const point=edge?edgePoint:fraction=>project(...pointAt(g,fraction));
  const path=edge?Array.from({length:257},(_,i)=>point(i/256)):g.outline.map(a=>project(...a));
  const cell=Math.max(6,6*f.density),occupied=new Set();
  function mark(a,b){
    const n=Math.min(1024,Math.max(1,Math.ceil(Math.hypot(a[0]-b[0],a[1]-b[1])/cell)));
    for(let i=0;i<=n;i++){const u=Math.floor((a[0]+(b[0]-a[0])*i/n)/cell),v=Math.floor((a[1]+(b[1]-a[1])*i/n)/cell);occupied.add(u+':'+v);}
  }
  // Bound the occupancy grid independently of remote panel dimensions.
  for(let i=1;i<path.length&&occupied.size<16384;i++)mark(path[i-1],path[i]);
  if(g.finish||edge)mark(path[path.length-1],path[0]);
  const sectors=g.sectors.map(c=>({id:c[0],at:projection(g,c[1],c[2])})).sort((a,b)=>a.at-b.at);
  const corners=g.corners.map(c=>({id:c[0],at:projection(g,c[1],c[2])}));
  const value={p,project,point,path,cell,occupied,sectors,corners,edge};
  mapCache.set(g,{key,value});return value;
}
function line(ctx,points,close=false){
  if(!points.length)return;ctx.beginPath();ctx.moveTo(...points[0]);for(let i=1;i<points.length;i++)ctx.lineTo(...points[i]);if(close)ctx.closePath();ctx.stroke();
}
function circleMark(ctx,x,y,r,color,outline=false){
  ctx.beginPath();ctx.arc(x,y,r,0,Math.PI*2);ctx.fillStyle=color;ctx.fill();if(outline){ctx.strokeStyle='#fff';ctx.lineWidth=1.5;ctx.stroke();}
}
function checkered(ctx,p,scale){
  const side=Math.max(2,scale*2);for(let i=0;i<4;i++)for(let j=0;j<2;j++){ctx.fillStyle=(i+j)%2?'#111':'#fff';ctx.fillRect(p[0]+(i-2)*side,p[1]+(j-1)*side,side,side);}
}
function drawMapCaption(ctx,s,p){
  const f=s.frame,[x,y,w,h]=p;let label=flagLabels[f.condition]||'';
  if(f.resumption){const remain=Math.max(0,Math.ceil((f.resumption[1]-(f.utc+s.position-f.position))/1000));label+=(label?' · ':'')+f.resumption[2]+' '+Math.floor(remain/60)+':'+String(remain%60).padStart(2,'0');}
  if(!s.cars.length&&f.message)label+=(label?' · ':'')+f.message;
  if(!label)return;ctx.fillStyle=flagColor(f.condition);ctx.textAlign='center';ctx.font=Math.max(9,12*f.density*f.fontScale)+'px system-ui';drawText(ctx,label,x+w/2,y+h-10*f.density,w-8);
}
function track(ctx,s,scene){
  const f=s.frame,g=s.geometry,m=mapGeometry(g,f,scene);
  if(!m)return 0;
  const [x,y,w,h]=m.p;ctx.save();ctx.beginPath();ctx.rect(x,y,w,h);ctx.clip();ctx.globalAlpha=f.mapOpacity;
  ctx.strokeStyle=flagColor(f.condition);ctx.lineWidth=Math.max(1,2*f.density);line(ctx,m.path,m.edge||g.finish);
  if(!f.condition)for(const [id,level] of f.yellow){
    const i=m.sectors.findIndex(v=>v.id===id);if(i<0)continue;
    const from=m.sectors[i].at,to=m.sectors[(i+1)%m.sectors.length].at,span=mod(to-from,1)||1;
    ctx.strokeStyle=level===2?'#ffb800':'#ffdf46';ctx.lineWidth=Math.max(2,3*f.density);
    const count=Math.max(3,Math.ceil(span*128));line(ctx,Array.from({length:count},(_,j)=>m.point(from+span*j/(count-1))));
  }
  ctx.fillStyle='#b5b5b5';ctx.textAlign='center';ctx.font=Math.max(7,8*f.density*f.fontScale)+'px system-ui';
  for(const c of m.corners){const p=m.point(c.at);drawText(ctx,'T'+c.id,p[0],p[1]-5*f.density,30*f.density);}
  if(g.finish)checkered(ctx,m.point(0),f.density);
  if(g.startLine!=null){const p=m.point(g.startLine);ctx.fillStyle='#fff';drawText(ctx,'START',p[0],p[1]+10*f.density,40*f.density);}
  const dot=Math.max(1,f.dot*f.density/2),font=Math.max(7,f.label*f.density*f.fontScale);
  ctx.font='600 '+font+'px system-ui';ctx.textBaseline='middle';
  const taken=[];
  function labelBox(car,u,v,name,color){
    const tw=Math.min(font*3.5,ctx.measureText(name).width),th=font*1.15,dist=dot+font*.6;
    let best=null;
    for(const sx of [-1,1])for(const sy of [-1,1]){
      const tx=u+sx*dist,ty=v+sy*dist,left=sx<0?tx-tw:tx,right=left+tw,top=ty-th/2,bottom=ty+th/2;
      let score=0;
      if(left<x||right>x+w||top<y||bottom>y+h)score+=100;
      const gx0=Math.floor(left/m.cell),gx1=Math.floor(right/m.cell),gy0=Math.floor(top/m.cell),gy1=Math.floor(bottom/m.cell);
      for(let a=gx0;a<=gx1&&a-gx0<24;a++)for(let b=gy0;b<=gy1&&b-gy0<24;b++)if(m.occupied.has(a+':'+b))score+=4;
      for(const q of taken)if(left<q.right&&right>q.left&&top<q.bottom&&bottom>q.top)score+=20;
      if(m.edge&&((u<x+w/2)!==(sx>0)))score+=2;
      if(!best||score<best.score)best={score,tx,ty,left,right,top,bottom,sx};
    }
    if(!best)return;taken.push(best);
    ctx.strokeStyle=color;ctx.lineWidth=Math.max(1,f.density*.6);line(ctx,[[u,v],[best.tx,best.ty]]);
    ctx.fillStyle='#fff';ctx.textAlign=best.sx<0?'right':'left';drawText(ctx,name,best.tx,best.ty,tw);
  }
  for(const car of s.cars){
    const [u,v]=m.project(car.x,car.y),d=g.drivers.get(car.number),color=d?argb(d[2]):'#fff';
    if(car.state===5)ctx.globalAlpha=f.mapOpacity*.45;
    circleMark(ctx,u,v,dot,color,car.number===f.leader||car.number===f.onTop);
    labelBox(car,u,v,d?.[1]??car.number,color);ctx.globalAlpha=f.mapOpacity;
  }
  if([1,2].includes(f.condition)&&f.leader){
    const car=s.cars.find(c=>c.number===f.leader);
    if(car){const p=m.point(projection(g,car.x,car.y)+.015);circleMark(ctx,...p,dot*1.4,'#ffdf46');ctx.fillStyle='#111';ctx.textAlign='center';drawText(ctx,'SC',p[0],p[1],font*2);}
  }
  if(f.stop){
    const p=m.point(f.stop[2]);ctx.strokeStyle='#fff';ctx.lineWidth=2;ctx.beginPath();ctx.arc(...p,dot*1.5,0,Math.PI*2);ctx.stroke();
    ctx.fillStyle='#fff';ctx.textAlign='center';drawText(ctx,'PIT',p[0],p[1]-font,font*3);
  }
  drawMapCaption(ctx,s,m.p);ctx.restore();return s.cars.length;
}
function pit(ctx,s){
  const f=s.frame,g=s.geometry,p=f.map,c=f.circle;if(!p)return 0;
  const [x,y,w,h]=p,cx=x+w/2,cy=y+h/2,r=Math.max(1,Math.min(w,h)/2-56*f.density);
  ctx.save();ctx.beginPath();ctx.rect(x,y,w,h);ctx.clip();ctx.globalAlpha=f.mapOpacity;
  if(!c){ctx.fillStyle='#fff';ctx.textAlign='center';ctx.font=12*f.density+'px system-ui';drawText(ctx,'The circle starts once the leader has finished a lap.',cx,cy,w-8);ctx.restore();return 0;}
  const point=(v,rad=r)=>{const a=(-90+c.turn*v*360)*Math.PI/180;return [cx+Math.cos(a)*rad,cy+Math.sin(a)*rad];};
  ctx.strokeStyle=flagColor(c.condition);ctx.lineWidth=Math.max(1,1.5*f.density);ctx.beginPath();ctx.arc(cx,cy,r,0,Math.PI*2);ctx.stroke();checkered(ctx,point(0),f.density);
  const fs=Math.max(8,11*f.density*f.fontScale);ctx.font=fs+'px system-ui';ctx.fillStyle='#bbb';ctx.textAlign='center';
  for(const [n,fraction] of c.corners){const p=point(fraction,r-12*f.density);drawText(ctx,n,p[0],p[1],fs*2);}
  if(c.laneStart!=null&&c.laneSweep!=null){
    const a=(-90+c.turn*c.laneStart*360)*Math.PI/180,b=a+c.turn*c.laneSweep*2*Math.PI;
    ctx.strokeStyle='#888';ctx.beginPath();ctx.arc(cx,cy,r*.62,a,b,c.turn<0);ctx.stroke();
    line(ctx,[point(c.laneStart),point(c.laneStart,r*.62)]);line(ctx,[point(c.laneStart+c.laneSweep),point(c.laneStart+c.laneSweep,r*.62)]);
    for(const [n,along] of c.lane){const p=point(c.laneStart+c.laneSweep*along,r*.62),d=g?.drivers.get(n);circleMark(ctx,...p,4*f.density,d?argb(d[2]):'#fff');ctx.fillStyle='#fff';drawText(ctx,d?.[1]??n,p[0],p[1]+fs,fs*3);}
  }
  const taken=[];
  for(const [n,state,at,distance] of [...c.ring].sort((a,b)=>a[2]-b[2])){
    const pos=point(at),d=g?.drivers.get(n),color=d?argb(d[2]):'#fff';
    circleMark(ctx,...pos,4*f.density,color,n===c.chosen);
    const name=d?.[1]??n,gap=c.gaps[n]??'',tw=Math.max(fs*3,ctx.measureText(name+' '+gap).width+6),th=fs*1.4;
    let target=point(at,r+fs*1.8),box;
    for(let i=0;i<5;i++){box={l:target[0]-tw/2,t:target[1]-th/2,r:target[0]+tw/2,b:target[1]+th/2};if(!taken.some(q=>box.l<q.r&&box.r>q.l&&box.t<q.b&&box.b>q.t))break;target=point(at,r+fs*(2.6+i*.7));}
    taken.push(box);ctx.strokeStyle=color;line(ctx,[pos,target]);ctx.fillStyle='#15151d';ctx.fillRect(box.l,box.t,tw,th);
    ctx.fillStyle=color;ctx.fillRect(box.l,box.t,3,th);ctx.fillStyle='#fff';drawText(ctx,name+(gap?' '+gap:''),target[0],target[1]+fs*.32,tw-5);
  }
  if(c.ghost!=null){const p=point(c.ghost);ctx.strokeStyle='#fff';ctx.beginPath();ctx.arc(...p,6*f.density,0,Math.PI*2);ctx.stroke();}
  ctx.fillStyle='#fff';ctx.font='600 '+fs+'px system-ui';drawText(ctx,'PIT LOSS '+(c.loss/1000).toFixed(1)+' s',cx,cy-fs,w-12);
  drawText(ctx,(c.lap==null?'':'LAP '+c.lap+' · ')+c.green+' green laps'+(c.saved?' · saved':''),cx,cy+fs,w-12);
  if(c.near)drawText(ctx,(g?.drivers.get(c.near[0])?.[1]??c.near[0])+' '+(c.near[1]/1000).toFixed(1)+' s',cx,cy+fs*2.5,w-12);
  ctx.restore();return c.ring.length;
}
function mapPanel(ctx,s,scene){
  return s.frame.mapMode==='PIT'?pit(ctx,s):s.frame.mapMode==='OFF'?0:track(ctx,s,scene);
}
function tower(ctx,s){
  const f=s.frame,p=f.tower;
  if(!p)return 0;
  const [x,y,w,h]=p;ctx.save();ctx.beginPath();ctx.rect(x,y,w,h);ctx.clip();ctx.globalAlpha=f.towerOpacity;
  ctx.fillStyle='#15151d';ctx.fillRect(x,y,w,h);
  const fs=Math.max(7,11*f.density*f.fontScale*f.towerFont),headerH=Math.min(h,fs*2.4);
  ctx.font='600 '+fs+'px system-ui';ctx.textBaseline='middle';ctx.textAlign='left';ctx.fillStyle='#fff';
  drawText(ctx,f.header[0]+' '+f.header[1]+' '+f.header[3],x+4,y+headerH*.3,w-8);
  drawText(ctx,f.header[4].join('  '),x+4,y+headerH*.75,w-8);
  const rows=s.table?.rows??[],rowH=Math.max(fs*2.4,(h-headerH)/Math.max(1,rows.length));
  let painted=0;
  for(const r of rows){
    const top=y+headerH+painted*rowH;if(top>=y+h)break;
    const d=s.geometry?.drivers.get(r[0]),label=d?.[1]??r[0],stopped=s.table.stoppedDrivers?.includes(r[0]);
    ctx.fillStyle=r[0]===f.onTop?'#45454f':painted%2?'#24242d':'#1b1b24';ctx.fillRect(x,top,w,rowH);
    ctx.fillStyle=d?argb(d[2]):'#ddd';ctx.fillRect(x,top,Math.max(2,fs*.18),rowH);
    ctx.fillStyle='#fff';
    drawText(ctx,(r[1]??'–')+' '+label+' '+(r[4]??''),x+5,top+fs*.65,w*.31);
    drawText(ctx,r[3]?'OUT':stopped?'STOP':r[2]?'PIT':r[9]??r[8]??'',x+w*.34,top+fs*.65,w*.28);
    const speed=r[13]==null?'':Math.round(r[13]*(f.speedUnit==='mph'?.621371:1))+' '+(f.speedUnit==='mph'?'mph':'km/h');
    drawText(ctx,(r[11]??'')+' '+(r[12]??'')+' '+speed+(r[14]==null?'':' G'+r[14]),x+w*.63,top+fs*.65,w*.35);
    drawText(ctx,[r[5]?.[0],r[6]?.[0],r[8],r[9],r[10]].filter(Boolean).join(' '),x+5,top+fs*1.55,w*.46);
    for(let j=0;j<3;j++){
      const cell=r[7][j];if(!cell)continue;
      const left=x+w*(.48+j*.17),width=w*.16;
      ctx.fillStyle=pace[cell[1]]??'#ccc';drawText(ctx,cell[0]||cell[3],left,top+fs*1.55,width);
      const n=cell[2].length;
      if(n)for(let k=0;k<n;k++){ctx.fillStyle=pace[cell[2][k]&3]??'#888';ctx.fillRect(left+k*width/n,top+rowH-3,Math.max(1,width/n-1),2);}
    }
    painted++;
  }
  if(!painted){ctx.fillStyle='#fff';drawText(ctx,f.message??'Waiting for timing rows…',x+5,y+headerH+fs,w-10);}
  ctx.restore();return painted;
}
export function paintTiming(ctx,snapshot,scene,width,height){
  ctx.setTransform(1,0,0,1,0,0);ctx.clearRect(0,0,width,height);
  if(!snapshot)return null;
  const f=snapshot.frame;
  if(f.tower&&!snapshot.table)return null;
  if((f.mapMode==='TRACK'||f.mapMode==='EDGE')&&(!snapshot.geometry||snapshot.geometry.outline.length<4))return null;
  if((f.mapMode==='TRACK'||f.mapMode==='PIT')&&!f.map)return null;
  ctx.setTransform(width/scene.width,0,0,height/scene.height,0,0);
  const rows=tower(ctx,snapshot),cars=mapPanel(ctx,snapshot,scene);
  return {version:1,epoch:f.clockEpoch,sequence:f.sequence,rows,cars,towerDrawn:!!f.tower,mapDrawn:f.mapMode!=='OFF'};
}

export function panelBounds(snapshot,scene,kind){
  if(!snapshot)return null;
  const f=snapshot.frame;
  const p=kind==='tower'?f.tower:f.mapMode==='OFF'?null:f.mapMode==='EDGE'?[0,0,scene.width,scene.height]:f.map;
  if(!p)return null;
  const left=Math.max(0,p[0]),top=Math.max(0,p[1]),right=Math.min(scene.width,p[0]+p[2]),bottom=Math.min(scene.height,p[1]+p[3]);
  return right>left&&bottom>top?[left,top,right-left,bottom-top]:null;
}
export function panelKey(snapshot,kind){
  const f=snapshot.frame;
  if(kind==='map'){
    // PIT has no between-packet motion; track dots stop at the last measured
    // endpoint. Countdown changes still independently invalidate its caption.
    const horizon=f.cars.reduce((n,c)=>Math.max(n,(c.length-4)/2),0)*200;
    const motion=f.mapMode==='PIT'?0:Math.max(0,Math.min(horizon,snapshot.position-f.position));
    const countdown=f.mapMode==='PIT'||!f.resumption?0:Math.max(0,Math.ceil((f.resumption[1]-(f.utc+snapshot.position-f.position))/1000));
    return JSON.stringify([f.sequence,f.clockEpoch,motion,countdown,f.mapMode,snapshot.geometry?.id,f.map,f.rotation,f.dot,f.label,f.mapOpacity]);
  }
  return JSON.stringify([f.clockEpoch,f.tableId,snapshot.table?.id,f.geometry,f.tower,f.density,f.fontScale,f.towerOpacity,f.towerFont,f.towerHeader,f.tv,f.speedUnit,f.onTop,f.header,f.message]);
}
export function paintTimingPanel(ctx,snapshot,scene,kind,bounds,width,height){
  ctx.setTransform(1,0,0,1,0,0);ctx.clearRect(0,0,width,height);
  if(!snapshot||!bounds)return null;
  const f=snapshot.frame,[x,y,w,h]=bounds;
  if(kind==='tower'&&!snapshot.table)return null;
  if(kind==='map'&&f.mapMode!=='PIT'&&(!snapshot.geometry||snapshot.geometry.outline.length<4||snapshot.geometry.length<=0))return null;
  ctx.setTransform(width/w,0,0,height/h,-x*width/w,-y*height/h);
  return kind==='tower'?tower(ctx,snapshot):mapPanel(ctx,snapshot,scene);
}
