import {validateScene,quads,sameSourceAtlas} from './receiver-model.mjs';
import {ReceiverTimingState} from './timing-receiver.mjs';
export const NAMESPACE='urn:x-cast:app.pitwall.scene';

/** Drawing a cached paused picture at display rate wastes GPU work. Keep the
 * existing drawing intact for actual frame, layout and viewport changes. */
export class ReceiverDrawGate {
  constructor(){this.invalidate();}
  invalidate(){this.last=null;}
  needsDraw(frame,layout,width,height){
    const p=this.last;
    return !p||p.frame!==frame||p.layout!==layout||p.width!==width||p.height!==height;
  }
  presented(frame,layout,width,height){this.last={frame,layout,width,height};}
}

/** At most one queued RAF; explicit events can wake a paused scene without
 * keeping a 60 Hz loop alive. Cancel prevents a late callback after failure. */
export class ReceiverFrameScheduler {
  constructor(request,cancel,draw){this.requestFrame=request;this.cancelFrame=cancel;this.draw=draw;this.pending=null;this.generation=0;}
  request(){
    if(this.pending!==null)return;
    const generation=this.generation;
    this.pending=this.requestFrame(()=>{if(generation!==this.generation)return;this.pending=null;this.draw();});
  }
  // requestVideoFrameCallback already runs on the presentation clock.
  // Consume any queued layout/HUD wake with this picture, so the texture
  // and its receipt use the same media time even on a slow receiver.
  videoFrame(){
    if(this.pending!==null)this.cancel();
    this.draw(true);
  }
  cancel(){this.generation++;if(this.pending!==null)this.cancelFrame(this.pending);this.pending=null;}
}

/** CAF owns media playback and remote commands; this channel carries layout only. */
export function attachCastScene(context, framework, video, onScene, onError, onTiming=()=>{}) {
  const manager=context.getPlayerManager();
  let playbackId='', contentId='', baked=false, outputHandoff=false, statsSequence=0, lastStatsMs=-1, lastAdoptionProbeMs=-1;
  let sceneSender, sourceByWindow=new Map(), bakedClockId='';
  let archiveOnboards=new Set();
  let retainedRequired=null;
  let preparedLayout=null, archiveEntry=null;
  let renderedLoadId=null, replacementReceivedAt=null, previousPicture=null;
  let revision=0, pendingMotion=null, loadMotion=null;
  // The receiver budget starts at message ingress. Sender intent time
  // stays on the sender's clock and includes transit in both directions.
  const droppedFrames=()=>{
    try{
      const value=video.getVideoPlaybackQuality?.()?.droppedVideoFrames;
      if(Number.isSafeInteger(value)&&value>=0)return value;
    }catch{/* Receiver does not expose this optional counter. */}
    return null;
  };
  // This is the same pixel map used by quads(). A lane number and
  // dimensions alone cannot distinguish two equal-size camera crops.
  const sampledAtlas=()=>{
    const columns=atlas.atlasColumns??atlas.sources;
    const cw=atlas.sourceCodedWidth??atlas.atlasWidth/columns,ch=atlas.sourceCodedHeight??atlas.atlasHeight;
    return {atlasWidth:atlas.atlasWidth,atlasHeight:atlas.atlasHeight,
      sampledRects:Array.from({length:atlas.sources},(_,i)=>{
        const crop=atlas.sourceRects?.[i];
        return [crop?.x??(i%columns)*cw,crop?.y??Math.floor(i/columns)*ch,
          crop?.width??atlas.sourceDisplayWidth??cw,crop?.height??atlas.sourceDisplayHeight??ch];
      })};
  };
  const beginMotion=(accepted,id,count,targetUtcMs=null,lanes=null,dropped=droppedFrames(),endUtcMs=null)=>{
    revision=id;
    pendingMotion={id,count,targetUtcMs,endUtcMs,lanes,first:null,accepted,dropped};
  };
  const invalidateMedia=()=>{pendingMotion=null;preparedLayout=null;};
  const laneNames=scene=>[...scene.windows].sort((a,b)=>a.id-b.id).map(w=>w.id+':'+w.source).join(',');
  let timing=new ReceiverTimingState(), atlas=null;
  const capabilities=new Map();
  const sendObservation=(sender,payload)=>{
    try{context.sendCustomMessage(NAMESPACE,sender,payload);return true;}catch{return false;}
  };
  let timingAck='', lastResync=-1,lastGoodTiming=-1;
  let clockProbeEpoch=-1,clockProbeSequence=0;
  const adopted=(expectedContent=contentId,expectedPlayback=playbackId)=>{
    let current;
    try{current=manager.getMediaInformation();}catch{return false;}
    return (!expectedContent||current?.contentId===expectedContent)&&
      (!expectedPlayback||current?.customData?.playbackId===expectedPlayback);
  };
  const report=(message,senderId,id=playbackId,keepPicture=false)=>{
    const safe=String(message).replace(/https?:\/\/\S+/gi,'[URL]').slice(0,180);
    onError(safe,keepPicture);
    sendObservation(senderId??undefined,{type:'error',message:safe,playbackId:id});
  };
  const onboardOrder=(descriptor,sender,id,isBaked)=>{
    if(descriptor===undefined)return new Set();
    const sources=descriptor?.sources;
    if(isBaked||!id||!sender||typeof descriptor?.nonce!=='string'||
      capabilities.get(sender)!==descriptor.nonce||!Array.isArray(sources)||sources.length<1||sources.length>23||
      sources.some(i=>!Number.isInteger(i)||i<0||i>=24)||new Set(sources).size!==sources.length)
      throw Error('540p onboards require a compatible Cast session.');
    return new Set(sources);
  };
  const retainedSources=(descriptor,sender,id,isBaked,count)=>{
    if(descriptor===undefined)return null;
    const required=descriptor?.required;
    if(isBaked||!id||!sender||typeof descriptor?.nonce!=='string'||capabilities.get(sender)!==descriptor.nonce||
      !Array.isArray(required)||required.length<1||required.length>2||
      required.some(i=>!Number.isInteger(i)||i<0||i>=count)||new Set(required).size!==required.length)
      throw Error('Retained layout requires the installed Cast programme.');
    return required;
  };
  const validate=(value,isBaked,onboards,required=null)=>{
    const scene=validateScene(value);
    if(!isBaked){
      if(onboards.size>=scene.sources||[...onboards].some(i=>i>=scene.sources))
        throw Error('Invalid Cast onboard indices.');
      for(let i=0;i<scene.sources;i++){
        const height=scene.sourceRects?.[i]?.height??scene.sourceDisplayHeight??scene.sourceCodedHeight??scene.atlasHeight;
        const floor=onboards.has(i)?540:720;
        if(height<floor)throw Error('Cast source '+i+' must be at least '+floor+'p.');
      }
    }
    const visible=new Set(scene.windows.map(w=>w.source));
    if(visible.size!==scene.windows.length||(!required&&visible.size!==scene.sources))
      throw Error('The scene must include every selected source exactly once.');
    if(required?.some(i=>!visible.has(i)))throw Error('A retained scene must keep the programme visible.');
    // Baked AVC is already the finished picture, not a set of 720p HEVC
    // source tiles. Never let the baked marker bypass the normal atlas gate.
    if(isBaked&&(scene.sources!==1||scene.windows[0].source!==0||
       scene.windows[0].x!==0||scene.windows[0].y!==0||
       scene.windows[0].width!==scene.width||scene.windows[0].height!==scene.height||
       scene.atlasWidth!==scene.width||scene.atlasHeight!==scene.height))
      throw Error('Baked Cast requires one full picture.');
    // Prepare and verify every sample bound before CAF adopts the load.
    // Reuse this geometry rather than building it again at the frame edge.
    return {scene, geometry:quads(scene)};
  };
  manager.setMessageInterceptor(framework.messages.MessageType.LOAD,request=>{
    const received=performance.now();
    const data=request.media?.customData;
    const requestedId=typeof data?.playbackId==='string'&&data.playbackId.length<=80?data.playbackId:'';
    try {
      if(data?.pitwallLicense!=null||data?.pitwallDirect===true)
        throw Error('This feed needs the signed-in GrandVisor TV receiver.');
      const isBaked=data?.pitwallBaked===true;
      const id=data?.playbackId??'';
      if(typeof id!=='string'||id.length>80)throw Error('Invalid Cast playback identity.');
      const retry=!!id&&id===playbackId&&(request.senderId||null)===sceneSender&&
        (request.media?.contentId??'')===contentId;
      const entry=data?.pitwallArchiveEntry;
      if(entry!==undefined||retry&&archiveEntry!==null){
        const position=request.currentTime;
        if(isBaked||!id||typeof entry?.previousId!=='string'||!entry.previousId||entry.previousId===id||
          !Number.isSafeInteger(entry.positionMs)||entry.positionMs<0||!Number.isFinite(position)||
          Math.round(position*1000)!==entry.positionMs||
          (retry?archiveEntry?.previousId!==entry.previousId||archiveEntry?.positionMs!==entry.positionMs:
            entry.previousId!==playbackId||!sceneSender||request.senderId!==sceneSender||!adopted()||
            video.seeking||video.ended||baked))
          throw Error('The archive entry no longer matches the current programme.');
      }
      const onboards=onboardOrder(data?.pitwallArchiveOnboards,request.senderId,id,isBaked);
      const candidate=preparedLayout;
      if(candidate?.id===id||candidate?.deadline<=performance.now())preparedLayout=null;
      const staged=!isBaked&&candidate?.id===id&&candidate.previous===playbackId&&
        candidate.sender===request.senderId&&candidate.deadline>performance.now()&&
        candidate.signature===JSON.stringify(data?.pitwallScene)&&
        candidate.onboards===JSON.stringify(data?.pitwallArchiveOnboards);
      const {scene:next,geometry}=staged?candidate.layout:validate(data?.pitwallScene,isBaked,onboards);
      const required=retainedSources(data?.pitwallRetainedArchive,request.senderId,id,isBaked,next.sources);
      const handoff=data?.pitwallOutputHandoff===true;
      const clockId=data?.pitwallBakedClockId;
      if(clockId!==undefined&&(!isBaked||!id||typeof clockId!=='string'||!clockId||clockId.length>80||
        typeof manager.getAbsoluteTimeForMediaTime!=='function'||typeof manager.getLiveSeekableRange!=='function'))
        throw Error('Baked clock requires a compatible receiver and a current playback identity.');
      if(handoff&&(!id||request.autoplay!==false||isBaked&&!clockId))
        throw Error('Output transfer must load a paused stream with a compatible clock.');
      const descriptor=data?.pitwallTiming;
      const nextTiming=new ReceiverTimingState();
      if(descriptor!==undefined){
        if(isBaked||!id||descriptor?.version!==1||descriptor.drawIdentity!==true||descriptor.clockProbe!==true||
          typeof request.senderId!=='string'||!request.senderId||typeof descriptor.nonce!=='string'||!descriptor.nonce||
          capabilities.get(request.senderId)!==descriptor.nonce)throw Error('Timing capability was not negotiated for this load.');
        nextTiming.begin(id,request.senderId);
      }
      // No owner mutation until timing negotiation and mesh preparation pass.
      // A transport retry of this load may reset the element, but cannot
      // reopen an old edit, answer the same probe or roll back stats IDs.
      const firstRevision=data?.pitwallMotionRevision;
      const nextMotion=!retry&&!isBaked&&!handoff&&id&&id!==playbackId&&request.media?.contentId&&
        sceneSender&&request.senderId===sceneSender&&adopted()&&
        Number.isSafeInteger(firstRevision)&&firstRevision>0?
        {id:firstRevision,accepted:received,count:next.windows.length,lanes:laneNames(next)}:null;
      // Keep the old canvas only when an authorized preparation changed
      // encoded dimensions. That lets the first new frame be distinguished
      // from a delayed callback for the previous load on the same element.
      const preparedResize=staged&&renderedLoadId===playbackId&&
        (atlas.atlasWidth!==next.atlasWidth||atlas.atlasHeight!==next.atlasHeight);
      const sameHeldLoad=retry&&replacementReceivedAt!==null&&sameSourceAtlas(atlas,next);
      const holdPicture=(preparedResize||sameHeldLoad)&&!handoff&&!video.ended&&!video.seeking&&
        typeof video.requestVideoFrameCallback==='function';
      onScene(next,true,geometry,holdPicture);
      if(!holdPicture)previousPicture=null;
      else if(preparedResize)previousPicture={contentId,playbackId,width:atlas.atlasWidth,height:atlas.atlasHeight};
      replacementReceivedAt=holdPicture?received:null;
      renderedLoadId=null;
      atlas=next;
      archiveOnboards=onboards;
      retainedRequired=required;
      playbackId=id; contentId=request.media?.contentId??''; baked=isBaked; outputHandoff=handoff;
      preparedLayout=null;
      archiveEntry=entry?{previousId:entry.previousId,positionMs:entry.positionMs}:null;
      bakedClockId=clockId??'';
      if(!retry)revision=0;
      pendingMotion=null;
      if(!sameHeldLoad||!holdPicture)loadMotion=nextMotion;
      sceneSender=typeof request.senderId==='string'&&request.senderId.length>0?request.senderId:null;
      sourceByWindow=new Map(next.windows.map(w=>[w.id,w.source]));
      timing=nextTiming;timingAck='';lastResync=-1;lastGoodTiming=-1;
      if(!retry){clockProbeEpoch=-1;clockProbeSequence=0;statsSequence=0;lastStatsMs=-1;}
      lastAdoptionProbeMs=-1;
      if(staged)try{context.sendCustomMessage(NAMESPACE,sceneSender,{type:'layoutPreparationUsed',playbackId:id});}catch{}
      return request;
    } catch(error){report(error.message,request.senderId,requestedId,sourceByWindow.size>0);return null;}
  });
  context.addCustomMessageListener(NAMESPACE,event=>{
    try {
      const received=performance.now();
      const data=typeof event.data==='string'?JSON.parse(event.data):event.data;
      if(data?.type==='timingHello'&&data.version===1&&typeof event.senderId==='string'&&event.senderId&&event.senderId.length<=200&&
        typeof data.nonce==='string'&&data.nonce.length>0&&data.nonce.length<=64){
        if(!capabilities.has(event.senderId)&&capabilities.size>=4)capabilities.delete(capabilities.keys().next().value);
        capabilities.set(event.senderId,data.nonce);
        sendObservation(event.senderId,{type:'timingCapabilities',version:1,
          nonce:data.nonce,modes:['OFF','TRACK','EDGE','PIT'],tower:true,drawIdentity:true,clockProbe:true,overtakeEvents:true,
          archiveOnboards540:true,retainedArchiveLayout:true});
      }else if(data?.type==='prepareArchiveLayout'){
        if(!baked&&playbackId&&adopted()&&event.senderId===sceneSender&&data.previousId===playbackId&&
          typeof data.playbackId==='string'&&data.playbackId.length>0&&data.playbackId.length<=80&&data.playbackId!==playbackId){
          // Optional geometry work yields to an explicit edit. A replayed
          // preparation must not refresh its ticket or repeat validation.
          if(pendingMotion&&received-pendingMotion.accepted<700)return;
          if(preparedLayout?.id===data.playbackId&&received<preparedLayout.deadline)return;
          // Only geometry is prepared. CAF keeps the current media element
          // and independently chooses when to adopt a subsequent LOAD.
          try{
            const onboards=onboardOrder(data.pitwallArchiveOnboards,event.senderId,data.playbackId,false);
            const layout=validate(data.scene,false,onboards);
            preparedLayout={id:data.playbackId,previous:playbackId,sender:event.senderId,
              signature:JSON.stringify(data.scene),onboards:JSON.stringify(data.pitwallArchiveOnboards),
              layout,deadline:received+3000};
          }catch{/* Optional preparation cannot fail the incumbent. */}
        }
      }else if(data?.type==='bakedMotionProbe'){
        const end=data.endUtcMs;
        if(bakedClockId&&sceneSender&&adopted()&&!video.seeking&&!video.ended&&event.senderId===sceneSender&&data.playbackId===playbackId&&
          data.clockId===bakedClockId&&Number.isSafeInteger(data.layoutRevision)&&data.layoutRevision>revision&&
          Number.isSafeInteger(data.targetUtcMs)&&data.targetUtcMs>=946684800000&&data.targetUtcMs<=4102444800000&&
          (end===undefined||Number.isSafeInteger(end)&&end>data.targetUtcMs&&end-data.targetUtcMs<=4000))
          beginMotion(received,data.layoutRevision,1,data.targetUtcMs,null,droppedFrames(),end??null);
      }else if(data?.type==='bakedClockProbe'){
        if(bakedClockId&&sceneSender&&adopted()&&event.senderId===sceneSender&&data.playbackId===playbackId&&
          data.clockId===bakedClockId&&typeof data.ticket==='string'&&data.ticket.length>0&&data.ticket.length<=80&&
          video.readyState>=2&&!video.seeking&&Number.isFinite(video.currentTime)){
          let absolute;
          try{absolute=manager.getAbsoluteTimeForMediaTime(video.currentTime);}catch{return;}
          const speed=video.playbackRate;
          if(Number.isFinite(absolute)&&absolute>=946684800&&absolute<=4102444800&&
            Number.isFinite(speed)&&speed>=.25&&speed<=4)
            sendObservation(sceneSender,{type:'bakedClockReply',playbackId,
              clockId:bakedClockId,ticket:data.ticket,positionUtcMs:Math.round(absolute*1000),
              running:!video.paused&&video.readyState>=3,speed});
        }
      }else if(data?.type==='clockProbe'){
        // The CAF media element is the authoritative clock; sender RTT uses
        // only its own elapsed timestamps. No cross-device time arithmetic.
        const position=Math.round(video.currentTime*1000),speed=video.playbackRate;
        if(adopted()&&timing.id&&event.senderId===timing.sender&&data.playbackId===timing.id&&
          Number.isSafeInteger(data.clockEpoch)&&data.clockEpoch>=timing.minimumEpoch&&
          data.clockEpoch>=timing.epoch&&Number.isSafeInteger(data.probeSequence)&&data.probeSequence>0&&
          (data.clockEpoch>clockProbeEpoch||(data.clockEpoch===clockProbeEpoch&&data.probeSequence>clockProbeSequence))&&
          Number.isSafeInteger(position)&&position>=0&&position<=604800000&&
          Number.isFinite(speed)&&speed>=.25&&speed<=4&&video.readyState>=2&&!video.seeking){
          // Consume only an eligible adopted sample; invalid or seeking samples
          // must not advance the high-water mark. Bound replay tracking to two scalars.
          clockProbeEpoch=data.clockEpoch;clockProbeSequence=data.probeSequence;
          sendObservation(timing.sender,{type:'clockReply',kind:'clockReply',
            playbackId:timing.id,clockEpoch:data.clockEpoch,probeSequence:data.probeSequence,
            positionMs:position,running:!video.paused&&video.readyState>=3,speed});
        }
      }else if(data?.type==='timing'){
        if(adopted()&&timing.accept(data,event.senderId,performance.now())){lastGoodTiming=performance.now();onTiming();}
      }else if(data?.type==='scene'&&(!playbackId||data.playbackId===playbackId)&&!baked&&(!sceneSender||event.senderId===sceneSender)){
        const retaining=data.retainedArchive===true;
        if(retaining&&(!retainedRequired||data.layoutRevision===undefined))return;
        if(data.layoutRevision!==undefined&&(!playbackId||!sceneSender||!adopted()||video.seeking||video.ended||!Number.isSafeInteger(data.layoutRevision)||
            data.layoutRevision<=revision))return;
        if(revision&&data.layoutRevision===undefined)return;
        // Include losses during validation and layout publication. The first
        // moving picture must never reset the continuity measurement.
        const dropped=data.layoutRevision===undefined?null:droppedFrames();
        const {scene:next,geometry}=validate(data.scene,false,archiveOnboards,retaining?retainedRequired:null);
        if(!sameSourceAtlas(atlas,next)||next.sources!==sourceByWindow.size||next.windows.some(w=>sourceByWindow.get(w.id)!==w.source))
          throw Error('Changing the selected feeds requires a new Cast load.');
        onScene(next,false,geometry);
        if(data.layoutRevision!==undefined){
          const lanes=laneNames(next);
          if(loadMotion?.id===data.layoutRevision&&loadMotion.lanes===lanes)return;
          loadMotion=null;
          beginMotion(received,data.layoutRevision,next.windows.length,null,lanes,dropped);
        }else loadMotion=null;
      }
    } catch(error){report(error.message,event.senderId,playbackId,sourceByWindow.size>0);}
  });
  manager.addEventListener(framework.events.EventType.ERROR,()=>{loadMotion=null;invalidateMedia();timing.reset();onTiming();report('Receiver media playback failed. Check HEVC support and the phone connection.');});
  video.addEventListener?.('emptied',invalidateMedia);
  video.addEventListener?.('ended',()=>{loadMotion=null;invalidateMedia();});
  video.addEventListener?.('pause',()=>{
    if(pendingMotion?.receipt)pendingMotion=null;
    else if(pendingMotion)pendingMotion.first=null;
  });
  video.addEventListener?.('seeking',()=>{
    invalidateMedia();
    if(!timing.id||!adopted())return;
    timing.seek();timingAck='';onTiming();
    const now=performance.now();
    if(lastResync<0||now-lastResync>=250){
      lastResync=now;
      sendObservation(timing.sender,{type:'timingResync',playbackId:timing.id,minimumEpoch:timing.minimumEpoch});
    }
  });
  context.start({mediaElement:video,customNamespaces:{[NAMESPACE]:framework.system.MessageType.JSON}});
  const acceptsPicture=()=>!!atlas&&(baked||video.videoWidth===atlas.atlasWidth&&video.videoHeight===atlas.atlasHeight);
  const acceptsReplacementFrame=frame=>replacementReceivedAt===null||
    Number.isFinite(frame?.presentationTime)&&frame.presentationTime>=replacementReceivedAt&&
    frame.presentationTime<=performance.now()&&frame.width===atlas.atlasWidth&&frame.height===atlas.atlasHeight&&
    !video.seeking;
  return {
    isAdopted:()=>adopted(),
    acceptsPicture,
    acceptsReplacementFrame,
    acceptsIncumbentFrame:frame=>previousPicture!==null&&!video.seeking&&!video.ended&&
      frame?.width===previousPicture.width&&frame.height===previousPicture.height&&
      video.videoWidth===previousPicture.width&&video.videoHeight===previousPicture.height&&
      adopted(previousPicture.contentId,previousPicture.playbackId),
    hasOutputHandoff:()=>outputHandoff,
    hasTiming:()=>!!timing.id,
    timingSnapshot:now=>{
      if(!timing.id||!adopted()||video.readyState<2||video.seeking)return null;
      const current=timing.snapshot(now,video.currentTime*1000,!video.paused);
      if((!current||current.saturated)&&!video.paused&&
          (lastResync<0||now-lastResync>=2000)&&(lastGoodTiming<0||now-lastGoodTiming>=1000||current?.saturated)){
        lastResync=now;
        sendObservation(timing.sender,{type:'timingResync',playbackId:timing.id,minimumEpoch:timing.minimumEpoch});
      }
      return current;
    },
    timingDrawn:result=>{
      if(!result||!timing.id||!timing.frame||video.seeking||!adopted()||result.epoch!==timing.epoch||result.sequence!==timing.sequence||
        result.geometry!==timing.frame?.geometry||result.tableId!==timing.frame?.tableId)return;
      const key=result.epoch+':'+result.sequence;
      if(key===timingAck)return;
      if(sendObservation(timing.sender,{type:'timingDrawn',playbackId:timing.id,...result}))timingAck=key;
    },
    // Only called after a successful draw of a video-frame callback.
    // CAF status, sender ACK, polling and layout-only redraws cannot advance this.
    drawnFrame:(time,submittedAt)=>{
      if(!loadMotion&&!pendingMotion)return;
      const observed=performance.now();
      if(loadMotion){
        if(loadMotion.id<=revision||observed-loadMotion.accepted>15000||video.ended){
          loadMotion=null;
        }else if(adopted()&&!video.seeking&&!video.paused&&video.readyState>=2&&
          Number.isFinite(time)&&time>=0&&time<=604800&&Number.isFinite(submittedAt)&&
          submittedAt>=loadMotion.accepted&&submittedAt<=observed&&
          video.videoWidth===atlas.atlasWidth&&video.videoHeight===atlas.atlasHeight){
          // LOAD replaces the media element's counters. Draw losses can be
          // measured only from the first compatible picture of this load.
          beginMotion(loadMotion.accepted,loadMotion.id,loadMotion.count,null,loadMotion.lanes);
          loadMotion=null;
        }
      }
      const proof=pendingMotion;
      if(!proof)return;
      if(observed<proof.accepted||observed-proof.accepted>15000||!adopted()||video.seeking||video.ended){
        pendingMotion=null;return;
      }
      // rVFC may run after an edit for an image submitted before it.
      // presentationTime is the browser compositor submission time on the
      // same monotonic clock, never proof of physical display.
      if(!Number.isFinite(submittedAt)||submittedAt<proof.accepted||submittedAt>observed||
        (!baked&&(video.videoWidth!==atlas.atlasWidth||video.videoHeight!==atlas.atlasHeight))||
        !Number.isFinite(time)||time<0||time>604800||video.paused||video.readyState<2){
        if(proof.receipt)pendingMotion=null;
        proof.first=null;return;
      }
      let utcUs=null;
      if(proof.targetUtcMs!==null){
        let absolute;
        try{absolute=manager.getAbsoluteTimeForMediaTime(time);}catch{absolute=null;}
        if(!Number.isFinite(absolute)||absolute*1000<proof.targetUtcMs||absolute*1000-proof.targetUtcMs>15000){
          if(proof.receipt)pendingMotion=null;
          proof.first=null;return;
        }
        utcUs=Math.round(absolute*1e6);
        if(proof.endUtcMs!==null&&utcUs>=proof.endUtcMs*1000){
          pendingMotion=null;return;
        }
      }
      const pts=Math.round(time*1e6);
      if(proof.receipt){
        // At most one retry, only on another advancing draw for the same
        // revision. Keep the original timing, PTS, drop and audio samples.
        if(pts===proof.receipt.nextPtsUs)return;
        pendingMotion=null;
        if(pts>proof.receipt.nextPtsUs&&pts-proof.receipt.nextPtsUs<=1e6)
          sendObservation(sceneSender,proof.receipt);
        return;
      }
      if(proof.first===null||pts<proof.first||pts-proof.first>1e6||
        (proof.endUtcMs!==null&&utcUs<=proof.firstUtcUs)){
        proof.first=pts;proof.firstAt=observed;proof.firstUtcUs=utcUs;return;
      }
      if(pts===proof.first)return;
      const dropped=droppedFrames();
      let audioEnabled;
      try{
        const {muted,volume}=video;
        if(typeof muted==='boolean'&&Number.isFinite(volume))audioEnabled=!muted&&volume>0;
      }catch{/* Optional status is unknown. */}
      const receipt={type:'layoutMoving',playbackId,layoutRevision:proof.id,
        receiverFirstNs:Math.round((proof.firstAt-proof.accepted)*1e6),
        receiverMotionNs:Math.round((observed-proof.accepted)*1e6),
        ...(Number.isSafeInteger(dropped)&&Number.isSafeInteger(proof.dropped)&&dropped>=proof.dropped?
          {drops:dropped-proof.dropped}:{}),
        ...(audioEnabled===undefined?{}:{audioEnabled}),
        ...(proof.endUtcMs===null?{}:{bakedClockId,firstUtcUs:proof.firstUtcUs,nextUtcUs:utcUs}),
        visibleWindows:proof.count,...(proof.lanes?{lanes:proof.lanes,...sampledAtlas()}:{}),firstPtsUs:proof.first,nextPtsUs:pts};
      if(sendObservation(sceneSender,receipt)){
        if(pendingMotion===proof)pendingMotion=null;
      }else proof.receipt=receipt;
    },
    rendered:(sources,frameMediaTime,onValidated,frame)=>{
      // The CAF player must have adopted this exact media, not the previous
      // load whose final frame can remain visible during preparation.
      if(!acceptsPicture()||!acceptsReplacementFrame(frame)||sources!==atlas.sources||!adopted())return false;
      const positionMs=Math.round(frameMediaTime*1000);
      if((outputHandoff||bakedClockId)&&(video.seeking||!Number.isFinite(frameMediaTime)||
        !Number.isSafeInteger(positionMs)||positionMs<0||positionMs>604800000))return false;
      let bakedClock;
      if(bakedClockId){
        let absolute,range;
        try {
          absolute=manager.getAbsoluteTimeForMediaTime(frameMediaTime);
          range=manager.getLiveSeekableRange();
        } catch { return false; }
        if(!Number.isFinite(absolute)||absolute<946684800||absolute>4102444800||
          !Number.isFinite(range?.start)||!Number.isFinite(range?.end)||range.start<0||
          range.end<=range.start||range.end>604800)return false;
        const startMs=Math.round(range.start*1000),endMs=Math.round(range.end*1000);
        const zeroUtcMs=Math.round(absolute*1000)-positionMs;
        if(positionMs<startMs||positionMs>=endMs||zeroUtcMs<946684800000||zeroUtcMs>4102444800000)return false;
        bakedClock={id:bakedClockId,zeroUtcMs,startMs,endMs};
      }
      // Texture crop sizes are indexed by source, never by moved window.
      // A baked picture carries no per-camera crop information.
      const sourceCrops=baked?null:Array.from({length:atlas.sources},(_,i)=>{
        const crop=atlas.sourceRects?.[i];
        return [crop?.width??atlas.sourceDisplayWidth??atlas.sourceCodedWidth??atlas.atlasWidth/(atlas.atlasColumns??atlas.sources),
          crop?.height??atlas.sourceDisplayHeight??atlas.sourceCodedHeight??atlas.atlasHeight];
      });
      // Delivery of an observation can fail independently of the draw.
      // Only a fully validated, adopted picture can uncover the canvas.
      renderedLoadId=playbackId;
      replacementReceivedAt=null;
      previousPicture=null;
      onValidated?.();
      return sendObservation(bakedClock?sceneSender:undefined,{type:'rendering',sources,playbackId,
        ...(sourceCrops?{sourceCrops}:{}),
        ...(outputHandoff?{positionMs}:{}),...(bakedClock?{bakedClock}:{})});
    },
    // Observations only: do not infer physical display, decoder memory or
    // causal rebuffer from a sampled readyState. No polling timer or media URL.
    sampleStats:now=>{
      if(!playbackId||!Number.isFinite(now)||now<0||
         (lastStatsMs>=0&&now-lastStatsMs<5000))return false;
      // While CAF still owns the old load, avoid querying it on every RAF.
      // A new LOAD resets this independent retry throttle.
      if(lastAdoptionProbeMs>=0&&now-lastAdoptionProbeMs<250)return false;
      lastAdoptionProbeMs=now;
      if(!adopted())return false;
      lastStatsMs=now;
      const ms=v=>Number.isFinite(v)&&v>=0&&v<=604800?Math.round(v*1000):-1;
      const count=v=>Number.isSafeInteger(v)&&v>=0?v:-1;
      const position=video.currentTime;
      let ahead=-1,quality;
      try{
        const ranges=video.buffered;
        if(ranges&&Number.isFinite(position)){
          ahead=0;
          for(let i=0;i<ranges.length;i++){
            if(ranges.start(i)<=position&&position<=ranges.end(i)){
              ahead=ms(ranges.end(i)-position);break;
            }
          }
        }
      }catch{ahead=-1;}
      try{quality=video.getVideoPlaybackQuality?.();}catch{}
      const state=Number.isInteger(video.readyState)&&video.readyState>=0&&video.readyState<=4?video.readyState:-1;
      try{
        context.sendCustomMessage(NAMESPACE,undefined,{type:'receiverStats',playbackId,
          seq:++statsSequence,receiverElapsedMs:Math.round(now),positionMs:ms(position),
          bufferedAheadMs:ahead,readyState:state,paused:typeof video.paused==='boolean'?Number(video.paused):-1,
          seeking:typeof video.seeking==='boolean'?Number(video.seeking):-1,
          totalFrames:count(quality?.totalVideoFrames),droppedFrames:count(quality?.droppedVideoFrames)});
        return true;
      }catch{return false;}
    },
    failed:message=>{loadMotion=null;invalidateMedia();report(message);},
  };
}
