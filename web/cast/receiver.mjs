import {fitScene,packTriangles,sameSceneGeometry} from './receiver-model.mjs';
import {attachCastScene,ReceiverDrawGate,ReceiverFrameScheduler} from './cast-scene-controller.mjs';
import {panelBounds,panelKey,paintTimingPanel} from './timing-receiver.mjs';
import {OvertakePresentation,overtakePlacement} from './overtake-receiver.mjs';
const video=document.querySelector('#video'),canvas=document.querySelector('#scene'),status=document.querySelector('#status');
const gl=canvas.getContext('webgl',{alpha:false,preserveDrawingBuffer:false});
const hudPanels=['tower','map'].map(kind=>({kind,canvas:document.querySelector('#timing-'+kind),ctx:null,key:'',count:null,last:-1}));
function hideHud(panel){
  const c=panel.canvas;if(!c)return;
  if(!c.hidden){c.hidden=true;c.width=1;c.height=1;}
  panel.key='';panel.count=null;panel.last=-1;
}
const overtakePanel=document.querySelector('#overtakes'),overtakeHeading=document.querySelector('#overtake-heading'),
  overtakeCells=document.querySelector('#overtake-cells'),overtakeModel=new OvertakePresentation();
const eventNodes=new Map();
let soundContext=null,lastTone=-Infinity;
function hideOvertakes(reset=false){
  if(reset)overtakeModel.reset();
  else if(overtakeModel.primed||overtakeModel.pending.length||overtakeModel.visible.length)overtakeModel.suspend();
  if(eventNodes.size){eventNodes.clear();overtakeCells?.replaceChildren();}
  if(overtakePanel&&!overtakePanel.hidden)overtakePanel.hidden=true;
}
function eventTone(now){
  if(now-lastTone<250)return;lastTone=now;
  try{
    const Audio=window.AudioContext||window.webkitAudioContext;
    if(!Audio)return;
    soundContext??=new Audio();
    if(soundContext.state!=='running')return;
    const oscillator=soundContext.createOscillator(),gain=soundContext.createGain();
    oscillator.frequency.value=760;gain.gain.value=.035;oscillator.connect(gain);gain.connect(soundContext.destination);
    oscillator.start();oscillator.stop(soundContext.currentTime+.07);
    oscillator.onended=()=>{oscillator.disconnect();gain.disconnect();};
  }catch{}
}
function renderOvertakes(snapshot,now,fit){
  if(!overtakePanel)return;
  const p=snapshot?.frame?.overtakes;
  const ready=!!snapshot&&!video.paused&&!video.seeking&&video.readyState>=3;
  if(!p||!ready){hideOvertakes();return;}
  const placement=overtakePlacement(fit);
  const scale=Math.max(.6,Math.min(p.size/100,placement.maxWidth/250));
  const capacity=Math.max(1,Math.min(3,Math.floor(placement.maxWidth/(190*scale))));
  const items=overtakeModel.update(p,snapshot.position,now,loadEpoch+':'+snapshot.frame.clockEpoch,ready,capacity);
  const active=new Set(items.map(e=>e.id));
  for(const [id,node] of eventNodes)if(!active.has(id)){node.remove();eventNodes.delete(id);}
  if(!items.length){overtakePanel.hidden=true;return;}
  overtakePanel.hidden=false;
  for(const [property,value] of Object.entries(placement)){
    const pixels=value+'px';
    if(overtakePanel.style[property]!==pixels)overtakePanel.style[property]=pixels;
  }
  const background='rgba(22, 25, 31, '+(p.opacity/100)+')',font=(12*scale)+'px';
  if(overtakePanel.style.background!==background)overtakePanel.style.background=background;
  if(overtakePanel.style.fontSize!==font)overtakePanel.style.fontSize=font;
  const heading=items.every(e=>e.kind===0)?'OVERTAKE PREDICTOR':
    items.every(e=>e.kind===1)?'OVERTAKE CONFIRMED':'OVERTAKES & BATTLES';
  if(overtakeHeading.textContent!==heading)overtakeHeading.textContent=heading;
  const names=snapshot.geometry?.drivers;
  const color=n=>n?'#'+(n[2]>>>0).toString(16).padStart(8,'0').slice(2):'#bbc3cf';
  for(const e of items){
    if(eventNodes.has(e.id))continue;
    const node=document.createElement('div'),pair=document.createElement('div'),detail=document.createElement('div');
    const a=names?.get(e.driver),b=names?.get(e.opponent);
    const first=document.createElement('span'),arrow=document.createElement('span'),second=document.createElement('span');
    first.textContent=a?.[1]||e.driver;second.textContent=b?.[1]||e.opponent;arrow.textContent=' → ';
    first.style.borderLeft='3px solid '+color(a);second.style.borderRight='3px solid '+color(b);
    first.style.paddingLeft='4px';second.style.paddingRight='4px';
    pair.style.fontSize='1.35em';pair.append(first,arrow,second);
    const accent=e.kind===1?'#80dda2':'#f5c16a';
    arrow.style.color=accent;detail.style.color=accent;
    detail.textContent=(e.kind===1?'PASS · P'+e.from+' → P'+e.to:'GAP · '+(e.gap/1000).toFixed(3)+'s')+
      (e.condition===1?' · SC':e.condition===2?' · VSC':'');
    node.style.setProperty('--overtake-exit-delay',(e.durationMs-180)+'ms');
    node.append(pair,detail);overtakeCells.append(node);eventNodes.set(e.id,node);
    if(p.sound)eventTone(now);
  }
}
function renderTiming(fit){
  const now=performance.now(),snapshot=channel?.timingSnapshot(now);
  renderOvertakes(snapshot,now,fit);
  if(!snapshot){hudPanels.forEach(hideHud);return;}
  const f=snapshot.frame;
  let rows=0,cars=0,towerDrawn=false,mapDrawn=false,complete=true;
  for(const panel of hudPanels){
    const bounds=panelBounds(snapshot,scene,panel.kind),required=panel.kind==='tower'?!!f.tower:f.mapMode!=='OFF';
    if(!bounds){hideHud(panel);if(required)complete=false;continue;}
    const [x,y,w,h]=bounds,c=panel.canvas;
    if(!c){complete=false;continue;}
    if(!panel.ctx)panel.ctx=c.getContext('2d');
    if(!panel.ctx){complete=false;continue;}
    const sx=fit.width/scene.width,sy=fit.height/scene.height,cssW=w*sx,cssH=h*sy;
    const scale=Math.min(1,Math.sqrt(1048576/Math.max(1,cssW*cssH)),1920/cssW,1080/cssH);
    const rw=Math.max(1,Math.round(cssW*scale)),rh=Math.max(1,Math.round(cssH*scale));
    for(const [k,v] of Object.entries({left:fit.left+x*sx,top:fit.top+y*sy,width:cssW,height:cssH}))if(c.style[k]!==v+'px')c.style[k]=v+'px';
    const key=loadEpoch+':'+panelKey(snapshot,panel.kind)+':'+rw+':'+rh;
    if(key!==panel.key&&(panel.kind==='tower'||panel.last<0||now-panel.last>=16)){
      if(c.width!==rw||c.height!==rh){c.width=rw;c.height=rh;}
      panel.count=paintTimingPanel(panel.ctx,snapshot,scene,panel.kind,bounds,rw,rh);
      panel.key=key;panel.last=now;
    }
    if(panel.count===null||panel.key!==key){complete=false;if(panel.count===null)c.hidden=true;continue;}
    c.hidden=false;
    if(panel.kind==='tower'){rows=panel.count;towerDrawn=true;}else{cars=panel.count;mapDrawn=true;}
  }
  if(complete)channel?.timingDrawn({version:1,epoch:f.clockEpoch,sequence:f.sequence,geometry:f.geometry,tableId:f.tableId,rows,cars,towerDrawn,mapDrawn});
}
let scene=null,mesh=null,reported=false,failed=false,channel=null,loadReady=false,pendingReplacement=null;
let nextReportAt=0;
let loadEpoch=0, frameSerial=0, uploadedFrame=null, videoCallback=null;
let layoutRevision=0, uploadedLayout=-1,triangleCount=0,textureWidth=0,textureHeight=0,subImageEnabled=true;
let fitKey=null,cachedFit=null;
const drawGate=new ReceiverDrawGate();
const hasVideoCallback=typeof video.requestVideoFrameCallback==='function';
const scheduler=new ReceiverFrameScheduler(cb=>requestAnimationFrame(cb),id=>cancelAnimationFrame(id),render);
function requestDraw(){if(!failed)scheduler.request();}
let frameMediaTime=null,frameSubmittedAt=null,frameMetadata=null;
function watchVideoFrame(epoch){
  if(!hasVideoCallback)return;
  videoCallback=video.requestVideoFrameCallback((_,metadata)=>{
    if(epoch!==loadEpoch||failed)return;
    frameMediaTime=metadata.mediaTime;frameSubmittedAt=metadata.presentationTime;frameMetadata=metadata;
    frameSerial++;
    scheduler.videoFrame();
    if(epoch===loadEpoch&&!failed)watchVideoFrame(epoch);
  });
}
function resetFrameOwner(waitForData=true){
  loadEpoch++;nextReportAt=0;frameSerial=0;frameMediaTime=null;frameSubmittedAt=null;frameMetadata=null;uploadedFrame=null;drawGate.invalidate();
  if(waitForData)loadReady=false;
  if(videoCallback!==null&&typeof video.cancelVideoFrameCallback==='function')
    video.cancelVideoFrameCallback(videoCallback);
  watchVideoFrame(loadEpoch);
}
video.addEventListener('loadeddata',()=>{loadReady=true;uploadedFrame=null;drawGate.invalidate();requestDraw();});
video.addEventListener('seeking',()=>{
  if(channel?.hasOutputHandoff()){reported=false;resetFrameOwner(false);}
});
for(const event of ['play','pause','playing','seeked','seeking','waiting','resize','ended','timeupdate'])
  video.addEventListener(event,requestDraw);
window.addEventListener('resize',requestDraw);
const message=text=>{status.textContent=text;status.hidden=!text;};
function shader(type,code){
  const s=gl.createShader(type);gl.shaderSource(s,code);gl.compileShader(s);
  if(!gl.getShaderParameter(s,gl.COMPILE_STATUS))throw Error('Receiver shader compilation failed.');return s;
}
function initialize(){
  if(!gl)throw Error('The TV receiver does not support WebGL.');
  const precision=gl.getShaderPrecisionFormat(gl.FRAGMENT_SHADER,gl.HIGH_FLOAT)?.precision>0?'highp':'mediump';
  const p=gl.createProgram();
  gl.attachShader(p,shader(gl.VERTEX_SHADER,`attribute vec2 p;attribute vec2 uv;varying ${precision} vec2 t;void main(){gl_Position=vec4(p,0.,1.);t=uv;}`));
  gl.attachShader(p,shader(gl.FRAGMENT_SHADER,`precision ${precision} float;uniform sampler2D frame;varying ${precision} vec2 t;void main(){gl_FragColor=texture2D(frame,t);}`));
  gl.linkProgram(p);if(!gl.getProgramParameter(p,gl.LINK_STATUS))throw Error('Receiver shader linking failed.');
  gl.useProgram(p);gl.uniform1i(gl.getUniformLocation(p,'frame'),0);
  const texture=gl.createTexture();gl.bindTexture(gl.TEXTURE_2D,texture);
  for(const param of [gl.TEXTURE_MIN_FILTER,gl.TEXTURE_MAG_FILTER])gl.texParameteri(gl.TEXTURE_2D,param,gl.LINEAR);
  for(const param of [gl.TEXTURE_WRAP_S,gl.TEXTURE_WRAP_T])gl.texParameteri(gl.TEXTURE_2D,param,gl.CLAMP_TO_EDGE);
  gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL,true);
  const attrs=[gl.getAttribLocation(p,'p'),gl.getAttribLocation(p,'uv')],buffers=[gl.createBuffer(),gl.createBuffer()];
  attrs.forEach(a=>gl.enableVertexAttribArray(a));
  return {texture,attrs,buffers};
}
let resources;
try{resources=initialize();}catch(error){failed=true;message(error.message);}
function render(videoTick=false){
  if(!failed&&pendingReplacement&&video.readyState>=2&&channel?.acceptsPicture()&&
      channel.acceptsReplacementFrame(frameMetadata)&&channel.isAdopted()){
    // Draw the actual first new frame with its mesh on this callback.
    // Keep the original rVFC running across the CAF cut.
    ({scene,mesh}=pendingReplacement);
    pendingReplacement=null;
    reported=false;loadReady=true;nextReportAt=0;layoutRevision++;uploadedFrame=null;drawGate.invalidate();
  }
  const drawingIncumbent=pendingReplacement!==null;
  const matchingPicture=drawingIncumbent?channel?.acceptsIncumbentFrame(frameMetadata):
    channel?.acceptsReplacementFrame(frameMetadata)&&channel.acceptsPicture()&&(reported||channel.isAdopted());
  if(!failed&&scene&&loadReady&&video.readyState>=2&&matchingPicture&&(!channel.hasOutputHandoff()||!video.seeking)){
    try{
      // Logical phone coordinates stay unchanged; the TV's graphics plane sets raster size.
      if(!fitKey||fitKey[0]!==scene.width||fitKey[1]!==scene.height||
          fitKey[2]!==innerWidth||fitKey[3]!==innerHeight){
        fitKey=[scene.width,scene.height,innerWidth,innerHeight];
        cachedFit=fitScene(...fitKey);
        for(const k in cachedFit){const value=cachedFit[k]+'px';if(canvas.style[k]!==value)canvas.style[k]=value;}
      }
      const fit=cachedFit;
      const w=Math.max(1,Math.round(fit.width)),h=Math.max(1,Math.round(fit.height));
      let frame=frameSerial;
      if(!hasVideoCallback){
        frame=video.currentTime;
        try{frame=video.getVideoPlaybackQuality?.()?.totalVideoFrames??frame;}catch{}
      }
      if(drawGate.needsDraw(frame,layoutRevision,w,h)){
        if(canvas.width!==w||canvas.height!==h){canvas.width=w;canvas.height=h;}
        gl.viewport(0,0,w,h);gl.clearColor(0,0,0,1);gl.clear(gl.COLOR_BUFFER_BIT);
        gl.bindTexture(gl.TEXTURE_2D,resources.texture);
        // Upload at video cadence, not display cadence.
        if(uploadedFrame!==frame){
          if(subImageEnabled&&textureWidth>0&&textureWidth===video.videoWidth&&textureHeight===video.videoHeight){
            gl.texSubImage2D(gl.TEXTURE_2D,0,0,0,gl.RGBA,gl.UNSIGNED_BYTE,video);
            if(gl.getError()!==gl.NO_ERROR)subImageEnabled=false;
          }else textureWidth=0;
          if(!subImageEnabled||textureWidth===0){gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,video);textureWidth=video.videoWidth;textureHeight=video.videoHeight;}
          uploadedFrame=frame;
        }
        // Geometry changes only with a validated scene message. Pack into two
        // bounded buffers once rather than uploading each quad each RAF.
        if(uploadedLayout!==layoutRevision){
          const {positions,uv,count}=mesh;triangleCount=count;
          [positions,uv].forEach((values,i)=>{
            gl.bindBuffer(gl.ARRAY_BUFFER,resources.buffers[i]);
            gl.bufferData(gl.ARRAY_BUFFER,values,gl.STATIC_DRAW);
            gl.vertexAttribPointer(resources.attrs[i],2,gl.FLOAT,false,0,0);
          });
          uploadedLayout=layoutRevision;
        }
        gl.drawArrays(gl.TRIANGLES,0,triangleCount);
        if(gl.getError()!==gl.NO_ERROR)throw Error('The TV could not render this HEVC video texture.');
        drawGate.presented(frame,layoutRevision,w,h);
        if(!drawingIncumbent&&videoTick&&hasVideoCallback&&frameSerial>0)
          channel.drawnFrame(frameMediaTime,frameSubmittedAt);
      }
      // CAF may adopt the load after our first valid draw. Acknowledgement
      // polling must not depend on another picture being produced.
      if(!drawingIncumbent&&!reported&&performance.now()>=nextReportAt){
        const epoch=loadEpoch;
        const delivered=channel?.rendered(scene.sources,frameMediaTime,()=>{
          if(epoch!==loadEpoch)return;
          canvas.hidden=false;message('');
          // A disconnected sender must not cause a message on every frame.
          nextReportAt=performance.now()+250;
        },frameMetadata);
        if(epoch===loadEpoch&&delivered)reported=true;
      }
      // A missing optional timing surface cannot retire a working video owner.
      if(!drawingIncumbent)
        try{renderTiming(fit);}catch{hudPanels.forEach(hideHud);hideOvertakes();}
    }catch(error){failed=true;scheduler.cancel();canvas.hidden=true;hudPanels.forEach(hideHud);hideOvertakes();message(error.message);channel?.failed(error.message);}
  }else{hudPanels.forEach(hideHud);hideOvertakes();}
  // Older receivers without a video frame callback poll only while moving.
  if(!hasVideoCallback&&scene&&loadReady&&video.readyState>=2&&!video.paused&&!video.ended)requestDraw();
}
const context=cast.framework.CastReceiverContext.getInstance();
channel=attachCastScene(context,cast.framework,video,(next,newLoad,geometry,holdPicture)=>{
  if((newLoad&&holdPicture&&!canvas.hidden)||(!newLoad&&pendingReplacement)){
    pendingReplacement={scene:next,mesh:packTriangles(geometry)};
    if(newLoad){hudPanels.forEach(hideHud);hideOvertakes(true);}
    requestDraw();
    return;
  }
  if(newLoad||!sameSceneGeometry(scene,next)){
    // Pack while the previous picture is still presented. The first
    // available video callback only uploads the final mesh for this load.
    mesh=packTriangles(geometry);layoutRevision++;
  }
  if(newLoad){
    pendingReplacement=null;reported=false;canvas.hidden=true;
    resetFrameOwner();hudPanels.forEach(hideHud);hideOvertakes(true);
  }
  scene=next;
  if(!reported&&canvas.hidden)message('Loading video with the phone layout…');
  requestDraw();
},(text,keepPicture)=>{if(!keepPicture||canvas.hidden)message(text);},requestDraw);
// Independent bounded wake for CAF adoption, timing expiry while paused and
// stats. No raster loop while an idle or paused receiver has no timing work.
setInterval(()=>{
  if(failed)return;
  channel?.sampleStats(performance.now());
  if(scene&&(pendingReplacement||loadReady&&(!reported||channel?.hasTiming()&&(video.paused||video.readyState<3))))
    requestDraw();
},250);
canvas.addEventListener('webglcontextlost',event=>{event.preventDefault();failed=true;scheduler.cancel();canvas.hidden=true;hudPanels.forEach(hideHud);hideOvertakes();message('TV graphics context was lost. Reconnect Cast.');channel.failed('TV graphics context was lost.');});
requestDraw();
