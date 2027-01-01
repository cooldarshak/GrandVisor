import assert from 'node:assert/strict';
import {attachCastScene,NAMESPACE,ReceiverDrawGate,ReceiverFrameScheduler} from '../web/cast/cast-scene-controller.mjs';
import {quads,packTriangles} from '../app/src/main/assets/cast/receiver-model.mjs';
import {packTriangles as packCafTriangles} from '../web/cast/receiver-model.mjs';
import {TimingChunks,ReceiverTimingState,paintTimingPanel} from '../web/cast/timing-receiver.mjs';
import './test_overtake_receiver.mjs';
const drawGate=new ReceiverDrawGate();
assert.equal(drawGate.needsDraw(1,1,1280,720),true);
drawGate.presented(1,1,1280,720);
for(let i=0;i<600;i++)assert.equal(drawGate.needsDraw(1,1,1280,720),false);
assert.equal(drawGate.needsDraw(2,1,1280,720),true);
assert.equal(drawGate.needsDraw(1,2,1280,720),true);
assert.equal(drawGate.needsDraw(1,1,1920,1080),true);
drawGate.invalidate();
assert.equal(drawGate.needsDraw(1,1,1280,720),true);
// Fake RAF: 600 repeated wakes coalesce, idle has no self-scheduling,
// explicit paused layout/seek wakes once, and an obsolete callback cannot draw.
let nextRaf=0,scheduled=new Map(),rendered=0,videoTicks=0;
const scheduler=new ReceiverFrameScheduler(cb=>{scheduled.set(++nextRaf,cb);return nextRaf;},id=>scheduled.delete(id),tick=>{rendered++;if(tick)videoTicks++;});
for(let i=0;i<600;i++)scheduler.request();
assert.equal(scheduled.size,1);
function dispatch(){const [id,cb]=scheduled.entries().next().value;scheduled.delete(id);cb();}
dispatch();assert.equal(rendered,1);assert.equal(scheduled.size,0);
scheduler.request();dispatch();assert.equal(rendered,2); // explicit paused wake
scheduler.request();const stale=scheduled.values().next().value;scheduler.cancel();scheduler.request();
stale();assert.equal(rendered,2);assert.equal(scheduled.size,1);
dispatch();assert.equal(rendered,3);assert.equal(scheduled.size,0);
// A video callback consumes a pending RAF inline. A late callback from
// that layout cannot draw twice or clear the next paused-layout request.
scheduler.request();const oldLayout=scheduled.values().next().value;
scheduler.videoFrame();assert.equal(rendered,4);assert.equal(scheduled.size,0);
scheduler.request();oldLayout();assert.equal(rendered,4);assert.equal(scheduled.size,1);
dispatch();assert.equal(rendered,5);
scheduler.videoFrame();assert.equal(rendered,6);assert.equal(scheduled.size,0);
assert.equal(videoTicks,2); // Layout and HUD wakes cannot claim a media frame.
let load,custom,options,accepted,preparedGeometry,heldPicture,mediaInfo,loads=0,errors=[],preservedPictures=[],messages=[],mediaQueries=0;
let bakedAbsoluteTime=null,bakedSeekableRange=null;
const videoEvents=new Map();
const video={videoWidth:2560,videoHeight:1472,addEventListener:(type,listener)=>videoEvents.set(type,listener)};
const framework={messages:{MessageType:{LOAD:'LOAD'}},events:{EventType:{ERROR:'ERROR'}},system:{MessageType:{JSON:'JSON'}}};
const context={getPlayerManager:()=>({setMessageInterceptor:(type,cb)=>{load=cb;},addEventListener:()=>{},
    getMediaInformation:()=>{mediaQueries++;return mediaInfo;},
    getAbsoluteTimeForMediaTime:()=>bakedAbsoluteTime,getLiveSeekableRange:()=>bakedSeekableRange}),
  addCustomMessageListener:(ns,cb)=>{assert.equal(ns,NAMESPACE);custom=cb;},
  sendCustomMessage:(ns,sender,message)=>messages.push(message),start:o=>{options=o;}};
const channel=attachCastScene(context,framework,video,(s,newLoad,geometry,hold)=>{accepted=s;preparedGeometry=geometry;if(newLoad){loads++;heldPicture=hold;}},(e,keepPicture)=>{
  errors.push(e);preservedPictures.push(keepPicture);
});
const drawnFrame=time=>channel.drawnFrame(time,performance.now());
assert.equal(options.mediaElement,video);assert.equal(options.customNamespaces[NAMESPACE],'JSON');
const scene={version:1,width:1920,height:1080,atlasWidth:2560,atlasHeight:1472,sources:4,
  atlasColumns:2,sourceCodedWidth:1280,sourceCodedHeight:736,sourceDisplayWidth:1280,sourceDisplayHeight:720,
  windows:[{id:10,source:2,x:0,y:0,width:1440,height:810,z:0},
    ...[0,1,3].map((source,i)=>({id:20+i,source,x:1440,y:i*270,width:480,height:270,z:1}))]};
const request={media:{customData:{pitwallScene:scene}}};assert.equal(load(request),request);
assert.equal(accepted,scene);
const q=quads(accepted);assert.equal(q.length,4);
assert.deepEqual(preparedGeometry,q);
assert.equal(q[0].positions[0],-1);assert.equal(q[0].positions[2],.5); // main on left
for(const side of q.slice(1))assert.equal(side.positions[0],.5); // all three in right strip
assert(q[0].texture[1]<.5); // main camera is source 2, lower atlas row, not source zero
const triangles=packTriangles(q),cafTriangles=packCafTriangles(q);
assert.deepEqual(triangles,cafTriangles);
assert.equal(triangles.count,24);
for(let i=0;i<q.length;i++)for(const [k,j]of [0,1,2,2,1,3].entries()){
  assert.equal(triangles.positions[i*12+k*2],Math.fround(q[i].positions[j*2]));
  assert.equal(triangles.uv[i*12+k*2+1],Math.fround(q[i].texture[j*2+1]));
}

const moved={...scene,windows:scene.windows.map((w,i)=>i?{...w,z:5-i,x:100*i}:w)};
custom({senderId:'legacy-controller',data:{type:'scene',scene:moved}});assert.equal(accepted,moved);assert.equal(errors.length,0);
channel.rendered(4);assert.equal(messages.at(-1).type,'rendering');
assert.equal(load({media:{customData:{pitwallScene:{...scene,sourceDisplayHeight:540}}}}),null);
assert.match(errors.at(-1),/720p/);
assert.equal(load({media:{customData:{pitwallScene:{...scene,windows:scene.windows.slice(1)}}}}),null);
assert.match(errors.at(-1),/every selected/);
custom({data:'{bad json'});assert.equal(messages.at(-1).type,'error');
// A new load must not acknowledge the previous media; obsolete scene updates
// must not replace the new atlas even if the source count is identical.
const nextRequest={senderId:'controller',media:{contentId:'replacement',customData:{pitwallScene:scene,playbackId:'load2'}}};
assert.equal(load(nextRequest),nextRequest);
assert.equal(loads,2);
mediaInfo={contentId:'previous'};
assert.equal(channel.rendered(4),false);
custom({senderId:'controller',data:{type:'scene',playbackId:'load1',scene:moved}});
assert.equal(accepted,scene);
custom({senderId:'other',data:{type:'scene',playbackId:'load2',scene:moved}});
assert.equal(accepted,scene);
const swapped={...scene,windows:scene.windows.map((w,i)=>({...w,source:scene.windows[(i+1)%scene.sources].source}))};
custom({senderId:'controller',data:{type:'scene',playbackId:'load2',scene:swapped}});
assert.equal(accepted,scene);
assert.match(errors.at(-1),/new Cast load/);
assert.equal(preservedPictures.at(-1),true);
custom({senderId:'controller',data:{type:'scene',playbackId:'load2',scene:moved}});
assert.equal(accepted,moved);
mediaInfo={contentId:'replacement',customData:{playbackId:'load1'}};
assert.equal(channel.rendered(4),false); // same URL, previous generation
mediaInfo={contentId:'replacement',customData:{playbackId:'load2'}};
assert.equal(channel.rendered(4),true);
assert.equal(messages.at(-1).playbackId,'load2');
let droppedFrames=3;
video.getVideoPlaybackQuality=()=>({droppedVideoFrames:droppedFrames});
const changedLayout={type:'scene',playbackId:'load2',scene:moved,layoutRevision:5};
custom({senderId:'controller',data:changedLayout});
custom({senderId:'controller',data:{...changedLayout,layoutRevision:4,scene}});
assert.deepEqual(packCafTriangles(preparedGeometry),packCafTriangles(quads(moved)));
assert.equal(accepted,moved);
const beforeLayout=messages.length;
video.readyState=3;video.paused=false;
droppedFrames+=2; // validation-to-first-draw losses still belong to this edit
video.volume=1;video.muted=false;
drawnFrame(1.0);drawnFrame(1.0);
droppedFrames++;
assert.equal(messages.length,beforeLayout);
drawnFrame(1.04);drawnFrame(1.08);
assert.equal(messages.length,beforeLayout+1);
const {receiverFirstNs,receiverMotionNs,...motion}=messages.at(-1);
assert.ok(Number.isSafeInteger(receiverFirstNs)&&receiverFirstNs>=0);
assert.ok(Number.isSafeInteger(receiverMotionNs)&&receiverMotionNs>=receiverFirstNs);
assert.deepEqual(motion,{type:'layoutMoving',playbackId:'load2',layoutRevision:5,
  atlasWidth:2560,atlasHeight:1472,sampledRects:[[0,0,1280,720],[1280,0,1280,720],[0,736,1280,720],[1280,736,1280,720]],
  lanes:[...moved.windows].sort((a,b)=>a.id-b.id).map(w=>w.id+":"+w.source).join(","),visibleWindows:4,firstPtsUs:1000000,nextPtsUs:1040000,drops:3,audioEnabled:true});
// A single picture from a previous revision, pause or replaced load can't
// complete the pair. Duplicate messages don't clear the first good frame.
const oldCount=messages.length;
const edit=layoutRevision=>custom({senderId:'controller',data:{...changedLayout,layoutRevision}});
edit(6);drawnFrame(2.0);
edit(7);drawnFrame(2.04);edit(7);
assert.equal(messages.length,oldCount);
drawnFrame(2.08);
assert.equal(messages.length,oldCount+1);
assert.equal(messages.at(-1).layoutRevision,7);
assert.equal(messages.at(-1).firstPtsUs,2040000);
edit(8);drawnFrame(3.0);
video.paused=true;drawnFrame(3.04);video.paused=false;drawnFrame(3.08);
assert.equal(messages.length,oldCount+1);
drawnFrame(3.12);
assert.equal(messages.at(-1).firstPtsUs,3080000);
edit(9);drawnFrame(4.0);
mediaInfo.customData.playbackId='stale';drawnFrame(4.04);
mediaInfo.customData.playbackId='load2';drawnFrame(4.08);drawnFrame(4.12);
assert.equal(messages.length,oldCount+2);
// A duplicate cannot reset the observation horizon, even at a deadline.
const nowDescriptor=Object.getOwnPropertyDescriptor(performance,'now');
let clock=0;
Object.defineProperty(performance,'now',{configurable:true,value:()=>clock});
try{
  edit(10);
  clock=699;drawnFrame(5.0);edit(10);
  clock=700;drawnFrame(5.04);
  assert.equal(messages.at(-1).receiverMotionNs,700000000);
  const count=messages.length;
  edit(11);clock=15699;drawnFrame(6.0);edit(11);
  clock=15701;drawnFrame(6.04);
  assert.equal(messages.length,count);
}finally{
  if(nowDescriptor)Object.defineProperty(performance,'now',nowDescriptor);
  else delete performance.now;
}
// A counter reset or unavailable observation isn't a zero-loss measurement.
edit(12);droppedFrames=0;drawnFrame(7);drawnFrame(7.04);
assert.equal(messages.at(-1).layoutRevision,12);
assert.equal('drops' in messages.at(-1),false);
video.getVideoPlaybackQuality=()=>{throw Error("optional counter inaccessible");};
edit(13);drawnFrame(8);drawnFrame(8.04);
assert.equal(messages.at(-1).layoutRevision,13);
assert.equal('drops' in messages.at(-1),false);
delete video.getVideoPlaybackQuality;delete video.volume;delete video.muted;
// A scene edit cannot replace the owned texture crop in place.
custom({senderId:'controller',data:{...changedLayout,layoutRevision:14,scene:{...scene,sourceDisplayHeight:730}}});
assert.equal(accepted,moved);
assert.match(errors.at(-1),/new Cast load/);
// Missing sender capabilities and absent nonce cannot form a valid pair.
assert.equal(load({senderId:'controller',media:{customData:{pitwallScene:scene,playbackId:'bad',
  pitwallTiming:{version:1,drawIdentity:true,clockProbe:true}}}}),null);
assert.equal(channel.hasTiming(),false);
assert.equal(accepted,moved);
const publish=context.sendCustomMessage;
let attempts=[],uncovered=0;
context.sendCustomMessage=(_,sender,packet)=>{attempts.push(packet);throw Error('sender left');};
assert.equal(channel.rendered(4,9,()=>uncovered++),false);
assert.equal(uncovered,1);
mediaInfo.customData.playbackId='old';
assert.equal(channel.rendered(4,9,()=>uncovered++),false);
assert.equal(uncovered,1);
mediaInfo.customData.playbackId='load2';
// An optional capability reply failure is not a playback error.
const errorCount=errors.length;
custom({senderId:'controller',data:{type:'timingHello',version:1,nonce:'temporary'}});
assert.equal(errors.length,errorCount);
attempts=[];
edit(15);drawnFrame(9);drawnFrame(9.04);drawnFrame(9.04);
assert.equal(attempts.length,1);
context.sendCustomMessage=publish;
const retryCount=messages.length;
drawnFrame(9.08);drawnFrame(9.12);
assert.equal(messages.length,retryCount+1);
assert.deepEqual(messages.at(-1),attempts[0]);
// A failed retry cannot spin, cross an edit, or acquire a later clock.
context.sendCustomMessage=(_,sender,packet)=>{attempts.push(packet);throw Error('still disconnected');};
edit(16);drawnFrame(10);drawnFrame(10.04);drawnFrame(10.08);drawnFrame(10.12);
assert.equal(attempts.length,3);
assert.deepEqual(attempts[1],attempts[2]);
edit(17);drawnFrame(11);drawnFrame(11.04);
context.sendCustomMessage=publish;
edit(18);drawnFrame(12);drawnFrame(12.04);
assert.equal(messages.length,retryCount+2);
assert.equal(messages.at(-1).layoutRevision,18);
assert.equal(load(nextRequest),nextRequest);
edit(18);drawnFrame(13);drawnFrame(13.04);
assert.equal(messages.length,retryCount+2);
edit(19);drawnFrame(14);drawnFrame(14.04);
assert.equal(messages.at(-1).layoutRevision,19);
const nativeLoad={senderId:'controller',media:{contentId:'protected',customData:{
  playbackId:'protected-next',pitwallScene:scene,pitwallLicense:{contentId:1,channels:[1]}}}};
assert.equal(load(nativeLoad),null);
assert.match(errors.at(-1),/signed-in GrandVisor TV receiver/);
assert.equal(messages.at(-1).playbackId,'protected-next');
assert.equal(preservedPictures.at(-1),true);
assert.equal(channel.rendered(4),true);
assert.equal(messages.at(-1).playbackId,'load2');
const baked={version:1,width:960,height:540,atlasWidth:960,atlasHeight:540,sources:1,
  atlasColumns:1,sourceCodedWidth:960,sourceCodedHeight:540,sourceDisplayWidth:960,sourceDisplayHeight:540,
  windows:[{id:0,source:0,x:0,y:0,width:960,height:540,z:0}]};
const bakedRequest={media:{contentId:'baked',customData:{pitwallBaked:true,pitwallScene:baked,playbackId:'baked3'}}};
assert.equal(load(bakedRequest),bakedRequest);
assert.equal(accepted,baked);
assert.equal(load({media:{customData:{pitwallBaked:true,pitwallScene:scene}}}),null);
assert.match(errors.at(-1),/one full picture/);
assert.equal(messages.at(-1).playbackId,''); // rejected legacy LOAD cannot claim active load
custom({data:{type:'scene',playbackId:'baked3',scene:moved}});
assert.equal(accepted,baked);
mediaInfo={contentId:'baked',customData:{playbackId:'baked3'}};
assert.equal(channel.rendered(1),true);
assert.equal(messages.at(-1).playbackId,'baked3');
// Stats belong only to adopted load identity, and are at most one per 5s.
Object.assign(video,{currentTime:10,readyState:2,paused:false,seeking:false,
  buffered:{length:2,start:i=>[0,9][i],end:i=>[5,15][i]},
  getVideoPlaybackQuality:()=>({totalVideoFrames:250,droppedVideoFrames:3})});
assert.equal(channel.sampleStats(1000),true);
assert.deepEqual(messages.at(-1),{type:'receiverStats',playbackId:'baked3',seq:1,
  receiverElapsedMs:1000,positionMs:10000,bufferedAheadMs:5000,readyState:2,
  paused:0,seeking:0,totalFrames:250,droppedFrames:3});
assert.equal(channel.sampleStats(5999),false);
mediaInfo={contentId:'baked',customData:{playbackId:'old'}};
assert.equal(channel.sampleStats(6000),false);
const queriesAfterMiss=mediaQueries;
mediaInfo={contentId:'baked',customData:{playbackId:'baked3'}};
video.currentTime=7;delete video.getVideoPlaybackQuality;
for(let now=6001;now<6250;now++)assert.equal(channel.sampleStats(now),false);
assert.equal(mediaQueries,queriesAfterMiss);
assert.equal(channel.sampleStats(6250),true);
assert.equal(messages.at(-1).bufferedAheadMs,0);
assert.equal(messages.at(-1).totalFrames,-1);
assert.equal(messages.at(-1).seq,2);
const statsNext={media:{contentId:'baked',customData:{pitwallBaked:true,pitwallScene:baked,playbackId:'baked4'}}};
assert.equal(load(statsNext),statsNext);
assert.equal(channel.sampleStats(11000),false);
mediaInfo={contentId:'baked',customData:{playbackId:'baked4'}};
assert.equal(channel.sampleStats(11249),false);
assert.equal(channel.sampleStats(11250),true);
assert.equal(messages.at(-1).seq,1);
assert.equal(load(statsNext),statsNext);
assert.equal(channel.sampleStats(11251),false);
assert.equal(channel.sampleStats(16250),true);
assert.equal(messages.at(-1).seq,2);
// Malformed or sub-floor explicit crops are rejected before a new CAF load
// replaces the currently adopted scene.
const badCrop={...scene,sourceRects:Array.from({length:4},()=>({x:0,y:0,width:1280,height:540}))};
assert.equal(load({media:{customData:{pitwallScene:badCrop}}}),null);
assert.match(errors.at(-1),/720p/);
assert.equal(accepted,baked);
// Real controller transport fixture: capability, adopted load and clock
// reply are tied to the negotiating sender and current media.
custom({senderId:'phone',data:{type:'timingHello',version:1,nonce:'probe'}});
assert.equal(messages.at(-1).clockProbe,true);
assert.equal(messages.at(-1).drawIdentity,true);
assert.equal(messages.at(-1).overtakeEvents,true);
const timingRequest={senderId:'phone',media:{contentId:'timed',customData:{
  playbackId:'timed1',pitwallScene:scene,pitwallTiming:{version:1,nonce:'probe',clockProbe:true,drawIdentity:true}}}};
assert.equal(load(timingRequest),timingRequest);
mediaInfo={contentId:'timed',customData:{playbackId:'timed1'}};
Object.assign(video,{currentTime:12.345,playbackRate:1.5,readyState:4,paused:false,seeking:false});
const probe={type:'clockProbe',kind:'clockProbe',playbackId:'timed1',clockEpoch:0,probeSequence:1};
let before=messages.length;
custom({senderId:'other',data:probe});assert.equal(messages.length,before);
custom({senderId:'phone',data:{...probe,probeSequence:1.5}});assert.equal(messages.length,before);
custom({senderId:'phone',data:probe});
assert.deepEqual(messages.at(-1),{type:'clockReply',kind:'clockReply',playbackId:'timed1',clockEpoch:0,
  probeSequence:1,positionMs:12345,running:true,speed:1.5});
video.seeking=true;before=messages.length;
custom({senderId:'phone',data:probe});assert.equal(messages.length,before);
// Saturate the actual transport with replayed, malformed and stale probes.
video.seeking=false;
before=messages.length;
for(let i=0;i<600;i++)custom({senderId:'phone',data:probe});
assert.equal(messages.length,before);
const second={...probe,probeSequence:2};
video.currentTime=NaN;
custom({senderId:'phone',data:second});
assert.equal(messages.length,before);
video.currentTime=13;
custom({senderId:'phone',data:second});
assert.equal(messages.length,before+1);
assert.equal(messages.at(-1).positionMs,13000);
const nextEpoch={...probe,clockEpoch:1,probeSequence:1};
custom({senderId:'phone',data:nextEpoch});
assert.equal(messages.length,before+2);
custom({senderId:'phone',data:{...second,probeSequence:999}});
assert.equal(messages.length,before+2);
mediaInfo={contentId:'timed',customData:{playbackId:'previous'}};
custom({senderId:'phone',data:{...nextEpoch,probeSequence:2}});
assert.equal(messages.length,before+2);
mediaInfo={contentId:'timed',customData:{playbackId:'timed1'}};
custom({senderId:'phone',data:{...nextEpoch,probeSequence:2}});
assert.equal(messages.length,before+3);
// Chunk bytes from different clock epochs cannot be assembled as one message.
const assembly=new TimingChunks();
const payload=Buffer.from(JSON.stringify({kind:'geometry',id:'fixture'}));
const cut=8;
const piece=(i,data)=>({kind:'chunk',id:'same',index:i,count:2,data:data.toString('base64')});
assert.equal(assembly.accept(piece(0,payload.subarray(0,cut)),0,1),null);
assert.throws(()=>assembly.accept(piece(1,payload.subarray(cut)),1,2));
assembly.clear();
assert.equal(assembly.accept(piece(0,payload.subarray(0,cut)),2,2),null);
assert.deepEqual(assembly.accept(piece(1,payload.subarray(cut)),3,2),{kind:'geometry',id:'fixture'});
mediaInfo={contentId:'timed',customData:{playbackId:'previous'}};
assert.equal(channel.isAdopted(),false);
mediaInfo={contentId:'timed',customData:{playbackId:'timed1'}};
assert.equal(channel.isAdopted(),true);
const handoffRequest={senderId:'controller',autoplay:false,media:{contentId:'handoff',
  customData:{pitwallScene:scene,playbackId:'handoff1',pitwallOutputHandoff:true}}};
assert.equal(load({...handoffRequest,autoplay:true}),null);
assert.equal(load(handoffRequest),handoffRequest);
assert.equal(channel.hasOutputHandoff(),true);
mediaInfo={contentId:'handoff',customData:{playbackId:'handoff1'}};
Object.assign(video,{currentTime:32.7,seeking:true});
assert.equal(channel.rendered(4,32.5),false);
video.seeking=false;
assert.equal(channel.rendered(4),false);
assert.equal(channel.rendered(4,32.5),true);
assert.deepEqual(messages.at(-1),{type:'rendering',sources:4,playbackId:'handoff1',positionMs:32500,
  sourceCrops:Array.from({length:4},()=>[1280,720])});
const bakedHandoff={senderId:'controller',autoplay:false,media:{contentId:'baked-handoff',
  customData:{pitwallBaked:true,pitwallScene:baked,playbackId:'baked5',pitwallOutputHandoff:true,pitwallBakedClockId:'producer'}}};
assert.equal(load(bakedHandoff),bakedHandoff);
mediaInfo={contentId:'baked-handoff',customData:{playbackId:'baked5'}};
assert.equal(channel.rendered(1,10.5),false);
bakedAbsoluteTime=1700000010.5;
bakedSeekableRange={start:11,end:20};
assert.equal(channel.rendered(1,10.5),false);
bakedSeekableRange={start:8,end:20};
assert.equal(channel.rendered(1,10.5),true);
assert.deepEqual(messages.at(-1),{type:'rendering',sources:1,playbackId:'baked5',positionMs:10500,
  bakedClock:{id:'producer',zeroUtcMs:1700000000000,startMs:8000,endMs:20000}});
const beforeBakedMotion=messages.length;
custom({senderId:'controller',data:{type:'bakedMotionProbe',playbackId:'baked5',clockId:'producer',
  layoutRevision:7,targetUtcMs:1700000011200}});
drawnFrame(10.9);drawnFrame(11.1);
bakedAbsoluteTime=1700000011.2;drawnFrame(11.2);
assert.equal(messages.length,beforeBakedMotion);
bakedAbsoluteTime=1700000011.24;drawnFrame(11.24);bakedAbsoluteTime=1700000010.5;
assert.equal(messages.at(-1).type,'layoutMoving');
assert.equal(messages.at(-1).layoutRevision,7);
assert.equal('sampledRects' in messages.at(-1),false);
// A lost wall-clock mapping invalidates the first baked sample.
custom({senderId:'controller',data:{type:'bakedMotionProbe',playbackId:'baked5',clockId:'producer',
  layoutRevision:8,targetUtcMs:1700000011200}});
bakedAbsoluteTime=1700000011.3;drawnFrame(11.3);
bakedAbsoluteTime=NaN;drawnFrame(11.34);
bakedAbsoluteTime=1700000011.38;drawnFrame(11.38);
assert.equal(messages.at(-1).layoutRevision,7);
bakedAbsoluteTime=1700000011.42;drawnFrame(11.42);
assert.equal(messages.at(-1).firstPtsUs,11380000);
const boundedBaked={type:'bakedMotionProbe',playbackId:'baked5',clockId:'producer',
  layoutRevision:9,targetUtcMs:1700000011500,endUtcMs:1700000011600};
custom({senderId:'controller',data:boundedBaked});
bakedAbsoluteTime=1700000011.56;drawnFrame(11.56);
bakedAbsoluteTime=1700000011.6;drawnFrame(11.6);
assert.equal(messages.at(-1).layoutRevision,8);
custom({senderId:'controller',data:{...boundedBaked,layoutRevision:10}});
bakedAbsoluteTime=1700000011.52;drawnFrame(11.52);
bakedAbsoluteTime=1700000011.56;drawnFrame(11.56);
assert.equal(messages.at(-1).layoutRevision,10);
assert.equal(messages.at(-1).firstUtcUs,1700000011520000);
assert.equal(messages.at(-1).nextUtcUs,1700000011560000);
assert.equal(messages.at(-1).bakedClockId,'producer');
// The same adopted playback can refresh its evidence without a LOAD.
const refreshBaked={...boundedBaked,layoutRevision:11,targetUtcMs:1700000011700,endUtcMs:1700000012500};
custom({senderId:'controller',data:refreshBaked});
video.paused=true;
bakedAbsoluteTime=1700000011.7;drawnFrame(11.7);
assert.equal(messages.at(-1).layoutRevision,10);
video.paused=false;
custom({senderId:'controller',data:boundedBaked});
bakedAbsoluteTime=1700000011.74;drawnFrame(11.74);
assert.equal(messages.at(-1).layoutRevision,10);
bakedAbsoluteTime=1700000011.78;drawnFrame(11.78);
assert.equal(messages.at(-1).playbackId,'baked5');
assert.equal(messages.at(-1).layoutRevision,11);
assert.equal(messages.at(-1).firstUtcUs,1700000011740000);
assert.equal(messages.at(-1).nextUtcUs,1700000011780000);
bakedAbsoluteTime=1700000010.5;
const bakedProbe={type:'bakedClockProbe',playbackId:'baked5',clockId:'producer',ticket:'probe1'};
const beforeBakedProbe=messages.length;
custom({senderId:'unexpected',data:bakedProbe});
custom({senderId:'controller',data:{...bakedProbe,playbackId:'baked4'}});
assert.equal(messages.length,beforeBakedProbe);
Object.assign(video,{paused:true,seeking:false,readyState:2,playbackRate:1});
custom({senderId:'controller',data:bakedProbe});
assert.deepEqual(messages.at(-1),{type:'bakedClockReply',playbackId:'baked5',clockId:'producer',ticket:'probe1',
  positionUtcMs:1700000010500,running:false,speed:1});
const initialBaked={senderId:'controller',autoplay:true,media:{contentId:'baked-initial',customData:{
  pitwallBaked:true,pitwallScene:baked,playbackId:'baked6',pitwallBakedClockId:'second-producer'}}};
assert.equal(load(initialBaked),initialBaked);
mediaInfo={contentId:'baked-initial',customData:{playbackId:'baked6'}};
Object.assign(video,{paused:false,seeking:false,readyState:3});
assert.equal(channel.rendered(1,10.5),true);
custom({senderId:'controller',data:{...bakedProbe,playbackId:'baked6',clockId:'second-producer',ticket:'initial'}});
assert.deepEqual(messages.at(-1),{type:'bakedClockReply',playbackId:'baked6',clockId:'second-producer',ticket:'initial',
  positionUtcMs:1700000010500,running:true,speed:1});
const clearIncumbent={senderId:'controller',media:{contentId:'clear-incumbent',customData:{
  pitwallScene:scene,playbackId:'incumbent-clear'}}};
assert.equal(load(clearIncumbent),clearIncumbent);
mediaInfo=clearIncumbent.media;
const clearPreparation={type:'prepareArchiveLayout',previousId:'incumbent-clear',playbackId:'prepared-clear',scene:moved};
const clearReplacement={senderId:'controller',media:{contentId:'clear-replacement',customData:{
  pitwallScene:moved,playbackId:'prepared-clear'}}};
const preparedCount=()=>messages.filter(message=>message.type==='layoutPreparationUsed').length;
const beforePrepare=preparedCount();
custom({senderId:'unpaired',data:clearPreparation});
custom({senderId:'controller',data:{...clearPreparation,previousId:'stale'}});
assert.equal(load(clearReplacement),clearReplacement);
assert.equal(preparedCount(),beforePrepare);
assert.equal(load(clearIncumbent),clearIncumbent);
mediaInfo=clearIncumbent.media;
custom({senderId:'controller',data:clearPreparation});
assert.equal(accepted,scene);
assert.equal(load(clearReplacement),clearReplacement);
assert.equal(preparedCount(),beforePrepare+1);
assert.equal(messages.at(-1).playbackId,'prepared-clear');
assert.deepEqual(preparedGeometry,quads(moved));
assert.equal(load(clearIncumbent),clearIncumbent);
mediaInfo=clearIncumbent.media;
custom({senderId:'controller',data:clearPreparation});
const geometryChanged={...clearReplacement,media:{...clearReplacement.media,customData:{
  ...clearReplacement.media.customData,pitwallScene:scene}}};
assert.equal(load(geometryChanged),geometryChanged);
assert.equal(accepted,scene);
assert.equal(preparedCount(),beforePrepare+1);
// An entry-bearing LOAD must still belong to the adopted programme and
// carry the exact requested start. A stale candidate leaves the canvas alone.
assert.equal(load(clearIncumbent),clearIncumbent);
mediaInfo=clearIncumbent.media;
const archiveEntry={...clearReplacement,currentTime:7.125,media:{...clearReplacement.media,customData:{
  ...clearReplacement.media.customData,pitwallArchiveEntry:{previousId:'incumbent-clear',positionMs:7125}}}};
assert.equal(load({...archiveEntry,senderId:'other-controller'}),null);
assert.equal(load({...archiveEntry,currentTime:7.124}),null);
video.seeking=true;
assert.equal(load(archiveEntry),null);
video.seeking=false;
assert.equal(accepted,scene);
assert.equal(load(archiveEntry),archiveEntry);
mediaInfo=archiveEntry.media;
assert.equal(load(archiveEntry),archiveEntry);
assert.equal(load({...archiveEntry,currentTime:7.126}),null);
assert.equal(load(clearReplacement),null);
assert.equal(load(clearIncumbent),clearIncumbent);
mediaInfo=clearIncumbent.media;
// A prepared change in encoded dimensions can keep the last atlas visible.
// Neither stale CAF ownership nor a callback for the previous picture can
// release it. The receiver makes no playback calls to acquire the new frame.
{
  video.requestVideoFrameCallback=()=>1;
  video.videoWidth=scene.atlasWidth;
  video.videoHeight=scene.atlasHeight;
  const incumbent={...clearIncumbent,media:{...clearIncumbent.media,customData:{
    ...clearIncumbent.media.customData,playbackId:'held-incumbent'}}};
  const enlarged={...scene,atlasWidth:3840,atlasHeight:2176,sourceCodedWidth:1920,sourceCodedHeight:1088,
    sourceDisplayWidth:1920,sourceDisplayHeight:1080};
  const replacement={...clearReplacement,media:{...clearReplacement.media,customData:{
    ...clearReplacement.media.customData,playbackId:'held-successor',pitwallScene:enlarged}}};
  const prepare={...clearPreparation,previousId:'held-incumbent',playbackId:'held-successor',scene:enlarged};
  assert.equal(load(incumbent),incumbent);
  assert.equal(heldPicture,false);
  mediaInfo=incumbent.media;
  assert.equal(channel.rendered(4,10),true);
  custom({senderId:'controller',data:prepare});
  assert.equal(load(replacement),replacement);
  assert.equal(heldPicture,true);
  let draws=0;
  const validated=()=>draws++;
  const frame=(geometry=enlarged,time=performance.now())=>({
    presentationTime:time,width:geometry.atlasWidth,height:geometry.atlasHeight});
  assert.equal(channel.acceptsIncumbentFrame(frame(scene)),true);
  assert.equal(channel.acceptsIncumbentFrame(frame(enlarged)),false);
  assert.equal(channel.rendered(4,10,validated,frame()),false);
  mediaInfo=replacement.media;
  assert.equal(channel.acceptsIncumbentFrame(frame(scene)),false);
  assert.equal(channel.rendered(4,10,validated,frame()),false);
  assert.equal(load(replacement),replacement);
  assert.equal(heldPicture,true);
  video.videoWidth=enlarged.atlasWidth;
  video.videoHeight=enlarged.atlasHeight;
  assert.equal(channel.acceptsReplacementFrame(frame(enlarged,-1)),false);
  assert.equal(channel.rendered(4,10,validated,frame(enlarged,-1)),false);
  assert.equal(channel.rendered(4,10,validated,frame(scene)),false);
  assert.equal(draws,0);
  assert.equal(channel.rendered(4,10,validated,frame()),true);
  assert.equal(draws,1);
  assert.equal(messages.at(-1).playbackId,'held-successor');
  assert.equal(channel.acceptsIncumbentFrame(frame(scene)),false);
  assert.equal(channel.acceptsReplacementFrame(undefined),true);
  delete video.requestVideoFrameCallback;
  video.videoWidth=scene.atlasWidth;
  video.videoHeight=scene.atlasHeight;
}
const varied={...scene,sourceRects:[0,1,2,3].map(i=>({x:(i%2)*1280,y:Math.floor(i/2)*736,width:1280-i*8,height:720+i*2}))};
const mixedRequest={senderId:'controller',media:{contentId:'mixed',customData:{playbackId:'mixed-load',pitwallScene:varied}}};
assert.equal(load(mixedRequest),mixedRequest);
mediaInfo=mixedRequest.media;
assert.equal(channel.rendered(3),false);
assert.equal(channel.rendered(4),true);
assert.deepEqual(messages.at(-1).sourceCrops,[[1280,720],[1272,722],[1264,724],[1256,726]]);
const beforeMixed=messages.length;
custom({senderId:'controller',data:{type:'scene',playbackId:'mixed-load',layoutRevision:1,scene:varied}});
video.paused=false;video.readyState=3;video.seeking=false;
channel.drawnFrame(11.1);
channel.drawnFrame(11.14,-10);
drawnFrame(11.18);
assert.equal(messages.length,beforeMixed);
video.videoWidth=1280;
drawnFrame(11.22);
video.videoWidth=2560;
drawnFrame(11.26);
assert.equal(messages.length,beforeMixed);
drawnFrame(11.30);
assert.equal(messages.length,beforeMixed+1);
assert.equal(messages.at(-1).firstPtsUs,11260000);
assert.deepEqual(messages.at(-1).sampledRects,[[0,0,1280,720],[1280,0,1272,722],[0,736,1264,724],[1280,736,1256,726]]);

// The first proof of a replacement travels with its LOAD. No custom scene
// request, status or timing acknowledgement is needed to start measuring.
const keyedLoad=(id,revision,senderId='controller')=>({senderId,media:{contentId:id,customData:{
  playbackId:id,pitwallScene:moved,pitwallMotionRevision:revision}}});
const loadMotion=keyedLoad('first-motion',21);
const layoutReceipts=()=>messages.filter(message=>message.type==='layoutMoving');
const beforeLoadMotion=layoutReceipts().length;
assert.equal(load(loadMotion),loadMotion);
drawnFrame(12);drawnFrame(12.04); // Same-size incumbent is still adopted.
assert.equal(layoutReceipts().length,beforeLoadMotion);
videoEvents.get('emptied')?.();
mediaInfo=loadMotion.media;
video.seeking=true;videoEvents.get('seeking')?.();
drawnFrame(12.08);drawnFrame(12.12);
video.seeking=false;
drawnFrame(12.16);
drawnFrame(12.20);
assert.equal(layoutReceipts().length,beforeLoadMotion+1);
assert.equal(layoutReceipts().at(-1).layoutRevision,21);
assert.equal(layoutReceipts().at(-1).firstPtsUs,12160000);
assert.equal(layoutReceipts().at(-1).nextPtsUs,12200000);
custom({senderId:'controller',data:{type:'scene',playbackId:'first-motion',layoutRevision:21,scene:moved}});
assert.equal(load(loadMotion),loadMotion); // CAF retry cannot reopen the same edit.
drawnFrame(12.24);drawnFrame(12.28);
const otherLoad=keyedLoad('foreign-motion',22,'different-controller');
assert.equal(load(otherLoad),otherLoad);
mediaInfo=otherLoad.media;
drawnFrame(12.32);drawnFrame(12.36);
assert.equal(layoutReceipts().length,beforeLoadMotion+1);
const supersededLoad=keyedLoad('superseded-motion',23,'different-controller');
assert.equal(load(supersededLoad),supersededLoad);
mediaInfo=supersededLoad.media;
custom({senderId:'different-controller',data:{type:'scene',playbackId:'superseded-motion',layoutRevision:24,scene:scene}});
drawnFrame(12.40);drawnFrame(12.44);
assert.equal(layoutReceipts().length,beforeLoadMotion+2);
assert.equal(layoutReceipts().at(-1).layoutRevision,24);
const failedLoad=keyedLoad('renderer-failed',25,'different-controller');
assert.equal(load(failedLoad),failedLoad);
mediaInfo=failedLoad.media;
channel.failed('Renderer failed before its first frame');
drawnFrame(12.48);drawnFrame(12.52);
assert.equal(layoutReceipts().length,beforeLoadMotion+2);
// Qualify a silent 540p onboard by actual encoded source index. The main
// picture stays at 720p even when it is not source zero.
{
  const previous=accepted;
  const mixed={...scene,sourceRects:[
    {x:0,y:0,width:1280,height:720},{x:1280,y:0,width:960,height:540},
    {x:0,y:736,width:1280,height:720},{x:1280,y:736,width:1280,height:720}]};
  const requestFor=(layout=mixed,quality,senderId='mixed-phone')=>({senderId,media:{
    contentId:'mixed',customData:{playbackId:'mixed1',pitwallScene:layout,pitwallArchiveOnboards:quality}}});
  const quality={nonce:'owned-mixed',sources:[1]};
  assert.equal(load(requestFor()),null);
  assert.equal(load(requestFor(mixed,quality)),null);
  assert.equal(accepted,previous);
  custom({senderId:'mixed-phone',data:{type:'timingHello',version:1,nonce:'owned-mixed'}});
  assert.equal(messages.at(-1).archiveOnboards540,true);
  assert.equal(load(requestFor(mixed,quality,'other-phone')),null);
  assert.equal(load(requestFor(mixed,{...quality,sources:[1,1]})),null);
  assert.equal(load(requestFor(mixed,{...quality,sources:[0,1,2,3]})),null);
  const lowMain={...mixed,sourceRects:mixed.sourceRects.map((r,i)=>i===2?{...r,height:540}:r)};
  assert.equal(load(requestFor(lowMain,quality)),null);
  const valid=requestFor(mixed,quality);
  assert.equal(load(valid),valid);
  mediaInfo={contentId:'mixed',customData:{playbackId:'mixed1'}};
  video.videoWidth=1280;
  assert.equal(channel.acceptsPicture(),false);
  assert.equal(channel.rendered(4,1),false);
  video.videoWidth=2560;
  assert.equal(channel.acceptsPicture(),true);
  assert.equal(channel.rendered(4,1),true);
  assert.deepEqual(messages.at(-1).sourceCrops[1],[960,540]);
  const rearranged={...mixed,windows:moved.windows};
  custom({senderId:'mixed-phone',data:{type:'scene',playbackId:'mixed1',scene:rearranged}});
  assert.equal(accepted,rearranged);
  custom({senderId:'mixed-phone',data:{type:'scene',playbackId:'mixed1',scene:lowMain}});
  assert.equal(accepted,rearranged);
  custom({senderId:'mixed-phone',data:{type:'prepareArchiveLayout',previousId:'mixed1',playbackId:'mixed2',
    scene:mixed,pitwallArchiveOnboards:quality}});
  const droppedDescriptor={...valid,media:{...valid.media,customData:{playbackId:'mixed2',pitwallScene:mixed}}};
  assert.equal(load(droppedDescriptor),null);
  assert.equal(accepted,rearranged);
  const prepared={...valid,media:{...valid.media,customData:{...valid.media.customData,playbackId:'mixed3'}}};
  custom({senderId:'mixed-phone',data:{type:'prepareArchiveLayout',previousId:'mixed1',playbackId:'mixed3',
    scene:mixed,pitwallArchiveOnboards:quality}});
  assert.equal(load(prepared),prepared);
  assert.equal(messages.at(-1).type,'layoutPreparationUsed');
  const installed={...valid,media:{...valid.media,customData:{...valid.media.customData,playbackId:'retained1',
    pitwallRetainedArchive:{nonce:'owned-mixed',required:[2,0]}}}};
  assert.equal(load(installed),installed);
  mediaInfo=installed.media;
  const loadCount=loads;
  const subset={...mixed,windows:mixed.windows.filter(w=>w.source===0||w.source===2)};
  const show=(layout,rev,senderId='mixed-phone',retainedArchive=true)=>custom({senderId,data:{
    type:'scene',playbackId:'retained1',retainedArchive,layoutRevision:rev,scene:layout}});
  show(subset,1,'wrong-phone');
  assert.equal(accepted,mixed);
  show(subset,1,'mixed-phone',false);
  assert.equal(accepted,mixed);
  show({...subset,windows:subset.windows.slice(0,1)},1);
  assert.equal(accepted,mixed);
  show({...subset,windows:subset.windows.map(w=>({...w,id:w.id+1}))},1);
  assert.equal(accepted,mixed);
  show(subset,1);
  assert.equal(accepted,subset);
  video.paused=false;
  video.seeking=false;
  video.readyState=4;
  drawnFrame(2);
  drawnFrame(2.04);
  assert.equal(messages.at(-1).visibleWindows,2);
  assert.equal(messages.at(-1).lanes,'10:2,20:0');
  assert.equal(messages.at(-1).sampledRects.length,4);
  show(mixed,2);
  assert.equal(accepted,mixed);
  assert.equal(loads,loadCount);
}
console.log('CAST_LAYOUT_RECEIVER_PASS: CAF load, negotiated onboard quality, decoded geometry, baked picture and load identity');

// Exercise the actual receiver view with a mock CAF player and GL surface.
// A geometry-changing LOAD must not blank or retile the incumbent picture.
{
  let loadScene,receive,adoptedMedia,draws=0,nextFrame=0,nextRaf=0;
  const decoded=new Map(),raf=new Map(),listeners=new Map(),receipts=[];
  const receiverVideo={videoWidth:scene.atlasWidth,videoHeight:scene.atlasHeight,readyState:3,
    paused:false,seeking:false,ended:false,currentTime:20,
    addEventListener:(type,callback)=>listeners.set(type,callback),
    requestVideoFrameCallback:callback=>{decoded.set(++nextFrame,callback);return nextFrame;},
    cancelVideoFrameCallback:id=>decoded.delete(id)};
  const gl=new Proxy({
    NO_ERROR:0,getError:()=>0,getShaderParameter:()=>true,getProgramParameter:()=>true,
    getShaderPrecisionFormat:()=>({precision:1}),drawArrays:()=>{draws++;},
  },{get:(value,key)=>key in value?value[key]:()=>({})});
  const view={hidden:true,width:0,height:0,style:{},getContext:()=>gl,addEventListener(){}};
  const status={hidden:true,textContent:''};
  const manager={getMediaInformation:()=>adoptedMedia,setMessageInterceptor:(_,callback)=>{loadScene=callback;},
    addEventListener(){}};
  const receiverContext={getPlayerManager:()=>manager,addCustomMessageListener:(_,callback)=>{receive=callback;},
    sendCustomMessage:(_,sender,message)=>receipts.push(message),start(){}};
  const globals={
    document:{querySelector:id=>({'#video':receiverVideo,'#scene':view,'#status':status})[id]??null},
    window:{addEventListener(){}},innerWidth:1920,innerHeight:1080,
    cast:{framework:{...framework,CastReceiverContext:{getInstance:()=>receiverContext}}},
    requestAnimationFrame:callback=>{raf.set(++nextRaf,callback);return nextRaf;},
    cancelAnimationFrame:id=>raf.delete(id),setInterval:()=>0,
  };
  const saved=Object.fromEntries(Object.keys(globals).map(key=>[key,Object.getOwnPropertyDescriptor(globalThis,key)]));
  for(const [key,value] of Object.entries(globals))
    Object.defineProperty(globalThis,key,{value,configurable:true,writable:true});
  try{
    await import('../web/cast/receiver.mjs');
    const nextScene={...scene,atlasWidth:3840,atlasHeight:2176,sourceCodedWidth:1920,sourceCodedHeight:1088,
      sourceDisplayWidth:1920,sourceDisplayHeight:1080};
    const request=(id,model)=>({senderId:'view-sender',media:{contentId:'path-'+id,
      customData:{playbackId:id,pitwallScene:model}}});
    const incumbent=request('view-old',scene),successor=request('view-new',nextScene);
    const frame=(model,time=performance.now())=>{
      assert.equal(decoded.size,1);
      const [id,callback]=decoded.entries().next().value;
      decoded.delete(id);
      callback(time,{width:model.atlasWidth,height:model.atlasHeight,presentationTime:time,mediaTime:20+id/50});
    };
    assert.equal(loadScene(incumbent),incumbent);
    adoptedMedia=incumbent.media;
    listeners.get('loadeddata')();
    frame(scene);
    assert.equal(draws,1);
    assert.equal(view.hidden,false);
    receive({senderId:'view-sender',data:{type:'prepareArchiveLayout',previousId:'view-old',
      playbackId:'view-new',scene:nextScene}});
    assert.equal(loadScene(successor),successor);
    assert.equal(view.hidden,false);
    frame(scene);
    assert.equal(draws,2);
    adoptedMedia=successor.media;
    frame(scene);
    assert.equal(draws,2);
    assert.equal(view.hidden,false);
    receiverVideo.videoWidth=nextScene.atlasWidth;
    receiverVideo.videoHeight=nextScene.atlasHeight;
    frame(scene);
    frame(nextScene,-1);
    assert.equal(draws,2);
    frame(nextScene);
    assert.equal(draws,3);
    assert.equal(view.hidden,false);
    assert.deepEqual(receipts.filter(packet=>packet.type==='rendering').map(packet=>packet.playbackId),
      ['view-old','view-new']);
  }finally{
    for(const [key,descriptor] of Object.entries(saved)){
      if(descriptor)Object.defineProperty(globalThis,key,descriptor);
      else delete globalThis[key];
    }
  }
}

// Classification packets may arrive in prior driver order. The validated
// receiver table is rank ordered and the actual Canvas painter starts at P1.
{
  const state=new ReceiverTimingState();
  state.begin('rank','phone');
  const bytes=Buffer.alloc(32);
  for(const [i,v] of [0,0,100,0,100,100,0,100].entries())bytes.writeFloatLE(v,i*4);
  const accept=p=>state.accept({playbackId:'rank',epoch:p.clockEpoch??0,packet:{...p,version:1,playbackId:'rank'}},'phone',0);
  assert(accept({kind:'geometry',id:'g',type:'Qualifying',name:'Qualifying',outline:bytes.toString('base64'),drivers:[['81','PIA',-1,'','',''],['1','VER',-1,'','',''],['6','HAD',-1,'','','']],corners:[],sectors:[],finish:true}));
  const row=(n,pos)=>[n,pos,false,false,null,null,null,[null,null,null],null,null,null,null,0,null,null];
  for(const [i,order] of [['81','1','6'],['1','81','6'],['6','1','81']].entries()){
    assert(accept({kind:'table',id:i+1,clockEpoch:0,rows:['81','1','6'].map(n=>row(n,order.indexOf(n)+1)),stoppedDrivers:[]}));
    assert(accept({kind:'frame',sequence:i+1,clockEpoch:0,tableId:i+1,geometry:'g',position:1000,utc:1000,mapMode:'OFF',map:null,tower:[0,0,379,100],density:1,fontScale:1,rotation:0,mapOpacity:1,towerOpacity:1,dot:3,label:8,towerFont:1,towerHeader:0,speedUnit:'km/h',tv:true,onTop:null,leader:order[0],condition:0,circle:null,stop:null,resumption:null,yellow:[],header:['QUALIFYING','TRACK CLEAR',-1,'Q1',[]],message:null,cars:[]}));
    const snap=state.snapshot(0,1000,true);
    assert.deepEqual(snap.table.rows.map(r=>r[0]),order);
    const labels=[];
    const ctx={setTransform(){},clearRect(){},save(){},restore(){},beginPath(){},rect(){},clip(){},fillRect(){},fillText(v){labels.push(v)}};
    paintTimingPanel(ctx,snap,{width:379,height:100},'tower',[0,0,379,100],379,100);
    assert.equal(labels.find(v=>/^1 /.test(v)).trim(),'1 '+({81:'PIA',1:'VER',6:'HAD'})[order[0]]);
  }
  const beforeNext=state.snapshot(0,1000,true);
  assert(accept({kind:'table',id:4,clockEpoch:0,rows:[row('1',1)]}));
  assert.equal(state.snapshot(0,1000,true).table,beforeNext.table);
  assert(!accept({kind:'table',id:4,clockEpoch:0,rows:[row('81',1)]}));
  assert.equal(state.snapshot(1501,1000,true),null);
  const future={kind:'table',id:4,clockEpoch:1,rows:[row('1',1)],stoppedDrivers:[]};
  assert(accept(future));
  assert(!accept({...future,id:5,clockEpoch:0}));
  assert.equal(state.table.clockEpoch,1);
  assert.equal(state.snapshot(0,1000,true),null);
  state.seek();
  assert.equal(state.activeTable,null);
}
