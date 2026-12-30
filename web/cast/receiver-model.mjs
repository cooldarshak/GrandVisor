/** Shared scene contract, independent of HTML/Cast SDKs. No playback URLs or F1 credentials. */
export function validateScene(s) {
  if (s?.version !== 1 || ![s.width,s.height,s.atlasWidth,s.atlasHeight,s.sources].every(v=>Number.isFinite(v)&&v>0) ||
      !Number.isInteger(s.sources) || s.sources>24 || !Array.isArray(s.windows) || s.windows.length>24) throw Error('Invalid scene');
  const columns=s.atlasColumns??s.sources,cw=s.sourceCodedWidth??s.atlasWidth/columns,ch=s.sourceCodedHeight??s.atlasHeight,
    dw=s.sourceDisplayWidth??cw,dh=s.sourceDisplayHeight??ch;
  if(!Number.isInteger(columns)||columns<1||columns>s.sources||![cw,ch,dw,dh].every(v=>Number.isFinite(v)&&v>0)||dw>cw||dh>ch)
    throw Error('Invalid atlas');
  if(!Number.isSafeInteger(s.atlasWidth)||!Number.isSafeInteger(s.atlasHeight)||
     s.atlasWidth>32768||s.atlasHeight>32768||s.atlasWidth*s.atlasHeight>35651584||
     s.width>100000||s.height>100000||s.windows.length===0)throw Error('Invalid atlas bounds');
  // Native VideoScene uses sourceRects for mixed-quality atlases. Do not
  // silently substitute uniform cells when a sender provided explicit crops.
  if(s.sourceRects!==undefined&&(!Array.isArray(s.sourceRects)||
     (s.sourceRects.length!==0&&s.sourceRects.length!==s.sources)))throw Error('Invalid source rectangles');
  for(const r of s.sourceRects??[]){
    if(!r||![r.x,r.y,r.width,r.height].every(Number.isSafeInteger)||
       r.x<0||r.y<0||r.width<2||r.height<2||
       r.x+r.width>s.atlasWidth||r.y+r.height>s.atlasHeight)throw Error('Invalid source crop');
  }
  const ids=new Set();
  for(const w of s.windows){
    if(!w||!Number.isSafeInteger(w.id)||ids.has(w.id)||!Number.isInteger(w.source)||w.source<0||w.source>=s.sources||
       ![w.x,w.y,w.width,w.height,w.z].every(Number.isFinite)||w.width<=0||w.height<=0)throw Error('Invalid video window');
    ids.add(w.id);
  }
  return s;
}
/** Both inputs must be validated, immutable scene snapshots. Compare exact
 * draw dependencies without allocating a quad, sort, float arrays or JSON.
 * Keep input order because equal-z windows preserve publication order. */
const atlasFields=['atlasWidth','atlasHeight','sources','atlasColumns',
  'sourceCodedWidth','sourceCodedHeight','sourceDisplayWidth','sourceDisplayHeight'];
const windowFields=['id','source','x','y','width','height','z'];
const rectFields=['x','y','width','height'];
export function sameSceneGeometry(a,b){
  if(!sameSourceAtlas(a,b)||a.width!==b.width||a.height!==b.height)return false;
  if(a.windows.length!==b.windows.length)return false;
  for(let i=0;i<a.windows.length;i++)for(const key of windowFields)
    if(a.windows[i][key]!==b.windows[i][key])return false;
  return true;
}
// A layout-only message can move windows but cannot change the active
// media's source crops, even if every window retains the same source ID.
export function sameSourceAtlas(a,b){
  if(!a||!b)return false;
  for(const key of atlasFields)if(a[key]!==b[key])return false;
  const ar=a.sourceRects,br=b.sourceRects;
  if((ar?.length??0)!==(br?.length??0))return false;
  for(let i=0;i<(ar?.length??0);i++)for(const key of rectFields)
    if(ar[i][key]!==br[i][key])return false;
  return true;
}
export function quads(scene){
  const s=validateScene(scene),dx=.5/s.atlasWidth,dy=.5/s.atlasHeight,columns=s.atlasColumns??s.sources,
    cw=s.sourceCodedWidth??s.atlasWidth/columns,ch=s.sourceCodedHeight??s.atlasHeight,
    dw=s.sourceDisplayWidth??cw,dh=s.sourceDisplayHeight??ch;
  return [...s.windows].sort((a,b)=>a.z-b.z).map(w=>{
    const col=w.source%columns,row=Math.floor(w.source/columns);
    const r=s.sourceRects?.[w.source]??{x:col*cw,y:row*ch,width:dw,height:dh};
    const u0=r.x/s.atlasWidth+dx,u1=(r.x+r.width)/s.atlasWidth-dx,
      v0=1-(r.y+r.height)/s.atlasHeight+dy,v1=1-r.y/s.atlasHeight-dy;
    if(u0<0||u1>1||v0<0||v1>1||u0>=u1||v0>=v1)throw Error('Atlas cell outside picture');
    return {id:w.id,
    positions:[2*w.x/s.width-1,1-2*(w.y+w.height)/s.height,2*(w.x+w.width)/s.width-1,1-2*(w.y+w.height)/s.height,
      2*w.x/s.width-1,1-2*w.y/s.height,2*(w.x+w.width)/s.width-1,1-2*w.y/s.height],
    texture:[u0,v0,u1,v0,u0,v1,u1,v1]};});
}
export function fitScene(w,h,viewW,viewH){const k=Math.min(viewW/w,viewH/h);return {width:w*k,height:h*k,left:(viewW-w*k)/2,top:(viewH-h*k)/2};}

/** Independent strips -> ordered triangles. Preserve source crops and z order,
 * with one buffer upload per validated layout rather than one per frame. */
export function packTriangles(geometry) {
  const positions=new Float32Array(geometry.length*12),uv=new Float32Array(geometry.length*12);
  const indices=[0,1,2,2,1,3];
  geometry.forEach((q,i)=>indices.forEach((j,k)=>{
    positions.set(q.positions.slice(j*2,j*2+2),i*12+k*2);
    uv.set(q.texture.slice(j*2,j*2+2),i*12+k*2);
  }));
  return {positions,uv,count:geometry.length*6};
}
