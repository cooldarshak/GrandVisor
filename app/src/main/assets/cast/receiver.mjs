import {validateScene,quads,fitScene,packTriangles,sameSceneGeometry} from './receiver-model.mjs';
const video=document.querySelector('#video'),canvas=document.querySelector('#videoScene'),ui=document.querySelector('#ui'),stage=document.querySelector('#stage'),status=document.querySelector('#status');
const gl=canvas.getContext('webgl',{alpha:false,preserveDrawingBuffer:false});
let scene=null,hls=null,revision=-1,loading=false,overlayUrl=null,started=false,misses=0;
function message(s){status.textContent=s;status.hidden=!s;}
function shader(type,code){const s=gl.createShader(type);gl.shaderSource(s,code);gl.compileShader(s);if(!gl.getShaderParameter(s,gl.COMPILE_STATUS))throw Error('Receiver shader unavailable');return s;}
if(!gl)message('This receiver has no WebGL support.');
const program=gl?.createProgram();
if(gl){const precision=gl.getShaderPrecisionFormat(gl.FRAGMENT_SHADER,gl.HIGH_FLOAT)?.precision>0?'highp':'mediump';
 gl.attachShader(program,shader(gl.VERTEX_SHADER,`attribute vec2 p;attribute vec2 uv;varying ${precision} vec2 t;void main(){gl_Position=vec4(p,0.,1.);t=uv;}`));
 gl.attachShader(program,shader(gl.FRAGMENT_SHADER,`precision ${precision} float;uniform sampler2D frame;varying ${precision} vec2 t;void main(){gl_FragColor=texture2D(frame,t);}`));
 gl.linkProgram(program);gl.useProgram(program);if(!gl.getProgramParameter(program,gl.LINK_STATUS))throw Error('Receiver program unavailable');}
const texture=gl?.createTexture(),positions=gl?.createBuffer(),coordinates=gl?.createBuffer();
const attributes=gl?[gl.getAttribLocation(program,'p'),gl.getAttribLocation(program,'uv')]:[];
if(gl){gl.bindTexture(gl.TEXTURE_2D,texture);for(const p of [gl.TEXTURE_MIN_FILTER,gl.TEXTURE_MAG_FILTER])gl.texParameteri(gl.TEXTURE_2D,p,gl.LINEAR);
 for(const p of [gl.TEXTURE_WRAP_S,gl.TEXTURE_WRAP_T])gl.texParameteri(gl.TEXTURE_2D,p,gl.CLAMP_TO_EDGE);gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL,true);
 gl.uniform1i(gl.getUniformLocation(program,'frame'),0);attributes.forEach(a=>gl.enableVertexAttribArray(a));}
let layout=null,layoutDirty=true,viewportDirty=true,lastFrame=null,
  loadEpoch=0,frameSerial=0,ready=false,frameRequest=null,renderRequest=null;
let textureWidth=0,textureHeight=0,subImageEnabled=true;
const videoCallbacks=typeof video.requestVideoFrameCallback==='function';
function requestDraw(){if(renderRequest===null)renderRequest=requestAnimationFrame(render);}
function watchFrame(epoch){
 if(!videoCallbacks)return;
 frameRequest=video.requestVideoFrameCallback(()=>{
  if(epoch!==loadEpoch)return;
  frameSerial++;requestDraw();watchFrame(epoch);
 });
}
function resetFrame(){
 loadEpoch++;frameSerial=0;ready=false;lastFrame=null;
 if(frameRequest!==null)video.cancelVideoFrameCallback?.(frameRequest);
 watchFrame(loadEpoch);
}
video.addEventListener('loadeddata',()=>{ready=true;lastFrame=null;requestDraw();});
for(const event of ['play','pause','seeked','resize'])video.addEventListener(event,()=>{lastFrame=null;requestDraw();});
window.addEventListener('resize',()=>{viewportDirty=true;requestDraw();});
function render(){
 renderRequest=null;
 if(gl&&scene&&layout&&ready&&video.readyState>=2){
  const frame=videoCallbacks?frameSerial:(video.getVideoPlaybackQuality?.().totalVideoFrames??video.currentTime);
  if(viewportDirty){
   if(canvas.width!==scene.width||canvas.height!==scene.height){canvas.width=scene.width;canvas.height=scene.height;}
   const fit=fitScene(scene.width,scene.height,innerWidth,innerHeight);for(const k in fit)stage.style[k]=fit[k]+'px';
  }
  if(layoutDirty||viewportDirty||frame!==lastFrame){
   gl.viewport(0,0,canvas.width,canvas.height);gl.clearColor(0,0,0,1);gl.clear(gl.COLOR_BUFFER_BIT);
   gl.bindTexture(gl.TEXTURE_2D,texture);
   if(frame!==lastFrame){
    if(subImageEnabled&&textureWidth>0&&textureWidth===video.videoWidth&&textureHeight===video.videoHeight){
     gl.texSubImage2D(gl.TEXTURE_2D,0,0,0,gl.RGBA,gl.UNSIGNED_BYTE,video);
     if(gl.getError()!==gl.NO_ERROR)subImageEnabled=false;
    }else textureWidth=0;
    if(!subImageEnabled||textureWidth===0){gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,video);textureWidth=video.videoWidth;textureHeight=video.videoHeight;}
   }
   if(layoutDirty){
    [layout.positions,layout.uv].forEach((data,i)=>{
     gl.bindBuffer(gl.ARRAY_BUFFER,[positions,coordinates][i]);gl.bufferData(gl.ARRAY_BUFFER,data,gl.STATIC_DRAW);
     gl.vertexAttribPointer(attributes[i],2,gl.FLOAT,false,0,0);
    });
   }
   gl.drawArrays(gl.TRIANGLES,0,layout.count);
   lastFrame=frame;layoutDirty=false;viewportDirty=false;
  }
 }
 // Legacy browsers poll only while playback moves; explicit paused geometry
 // or seek/data arrival still schedules one draw.
 if(!videoCallbacks&&started&&!video.paused&&!video.ended)requestDraw();
}
async function play(){try{await video.play();message('');}catch{status.hidden=false;const b=Object.assign(document.createElement('button'),{textContent:'Play on TV',onclick:play});status.replaceChildren(b);b.focus();}}
function load(){
 if(!gl||!globalThis.Hls?.isSupported()||!globalThis.MediaSource?.isTypeSupported('video/mp4; codecs="'+scene.codec+'"')){message('This receiver does not support the composed HEVC stream. Use a compatible HEVC receiver.');return;}
 resetFrame();hls?.destroy();hls=new Hls({startPosition:scene.positionMs/1000,maxBufferLength:12,maxMaxBufferLength:24,enableWorker:true});
 hls.on(Hls.Events.ERROR,(_,e)=>{if(e.fatal)message('Receiver playback failed: '+e.details);});
 hls.on(Hls.Events.MANIFEST_PARSED,()=>{video.playbackRate=scene.speed;video.muted=scene.muted;if(scene.playing)play();});
 hls.loadSource('master.m3u8');hls.attachMedia(video);started=true;
}
async function poll(){
 if(loading)return;loading=true;
 try{
  const next=validateScene(await(await fetch('scene.json',{cache:'no-store'})).json());misses=0;
  if(!layout||!sameSceneGeometry(scene,next)){layout=packTriangles(quads(next));layoutDirty=true;viewportDirty=true;}
  const previous=scene;scene=next;
  if(!started)load();
  if(layoutDirty||viewportDirty)requestDraw();
  if(revision!==scene.revision){
   if(previous&&previous.audioRevision!==scene.audioRevision){load();}
   else if(video.readyState>=1&&Math.abs(video.currentTime-scene.positionMs/1000)>.75)video.currentTime=scene.positionMs/1000;
   video.playbackRate=scene.speed;video.muted=scene.muted;
   if(scene.playing)play();else video.pause();revision=scene.revision;
  }
  const r=await fetch('overlay.png?t='+Math.round(video.currentTime*1000),{cache:'no-store'});
  if(r.ok){const u=URL.createObjectURL(await r.blob());const old=overlayUrl;overlayUrl=u;ui.src=u;if(old)URL.revokeObjectURL(old);}
 }catch{misses++;if(started&&misses>=3){video.pause();hls?.destroy();hls=null;started=false;ready=false;loadEpoch++;message('Casting stopped or the phone disconnected.');}else if(!started)message('Waiting for the phone layout. Keep GrandVisor open on the phone.');}
 finally{loading=false;}
}
setInterval(poll,500);poll();
