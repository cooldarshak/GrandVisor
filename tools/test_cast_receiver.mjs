import assert from 'node:assert/strict';
import {validateScene,quads,fitScene,sameSceneGeometry} from '../app/src/main/assets/cast/receiver-model.mjs';
const base={version:1,width:1920,height:1080,atlasWidth:2880,atlasHeight:540,sources:3,windows:[
 {id:1,source:2,x:0,y:0,width:1280,height:720,z:3},
 {id:2,source:0,x:100,y:100,width:640,height:360,z:9},
 {id:3,source:1,x:-100,y:720,width:640,height:360,z:0}]};
assert.equal(validateScene(base),base);
const q=quads(base);assert.deepEqual(q.map(x=>x.id),[3,1,2]);
assert(q[0].positions[0]<-1);assert(q[1].texture[0]>2/3);assert(q[2].texture[2]<1/3);
assert.deepEqual(fitScene(1080,1920,1920,1080),{width:607.5,height:1080,left:656.25,top:0});
assert.deepEqual(fitScene(1920,1080,1920,1080),{width:1920,height:1080,left:0,top:0});
for(const key of ['width','height','atlasWidth','atlasHeight','sources'])for(const value of [0,-1,NaN,Infinity])assert.throws(()=>validateScene({...base,[key]:value}));
assert.throws(()=>validateScene({...base,windows:[base.windows[0],base.windows[0]]}));
assert.throws(()=>validateScene({...base,windows:[{...base.windows[0],source:3}]}));
const six={...base,sources:6,atlasWidth:3840,windows:Array.from({length:6},(_,i)=>({id:i,source:i,x:(i%3)*640,y:Math.floor(i/3)*360,width:640,height:360,z:i}))};
assert.equal(quads(six).length,6); // Protocol capacity, not a claim of six-feed device decoding.
const rows={...base,atlasWidth:960,atlasHeight:542,sources:4,atlasColumns:2,sourceCodedWidth:480,
 sourceCodedHeight:272,sourceDisplayWidth:480,sourceDisplayHeight:270,
 windows:Array.from({length:4},(_,i)=>({id:i,source:i,x:0,y:0,width:100,height:100,z:i}))};
const rowQuads=quads(rows);
assert(rowQuads[0].texture[1]>rowQuads[2].texture[5]); // each row excludes the coded padding
assert(Math.abs(rowQuads[2].texture[1]-.5/542)<1e-9);
assert(rowQuads[3].texture[0]>.5);
const mixed={...base,atlasWidth:2880,atlasHeight:1080,
 sourceRects:[{x:0,y:0,width:1920,height:1080},{x:1920,y:0,width:960,height:540},{x:1920,y:544,width:960,height:536}]};
const mixedQuads=quads(mixed),near=(a,b)=>assert(Math.abs(a-b)<1e-9);
near(mixedQuads[0].texture[0],1920/2880+.5/2880);
near(mixedQuads[1].texture[1],.5/1080);
near(mixedQuads[2].texture[2],1920/2880-.5/2880);
for(const rect of [null,{x:-1,y:0,width:100,height:100},{x:0,y:0,width:2881,height:100},
 {x:0,y:0,width:1,height:100},{x:0,y:0,width:1.5,height:100}])
 assert.throws(()=>quads({...mixed,sourceRects:[rect,...mixed.sourceRects.slice(1)]}));
assert.throws(()=>quads({...mixed,sourceRects:mixed.sourceRects.slice(1)}));
assert.throws(()=>quads({...mixed,atlasWidth:32768,atlasHeight:32768}));
const {quads:webQuads}=await import('../web/cast/receiver-model.mjs');
assert.deepEqual(webQuads(mixed),mixedQuads);
assert.deepEqual(webQuads(rows),rowQuads);
console.log('CAST_SCENE_PROTOCOL_PASS: layout, crop boundaries, overlap, portrait, mixed and multi-row geometry');

// Paused/control-only scene updates must not invalidate the retained mesh.
const copied=JSON.parse(JSON.stringify(mixed));
assert(sameSceneGeometry(mixed,{...copied,revision:5,positionMs:120,speed:1.5,playing:false}));
for(const field of ['width','height','atlasWidth','atlasHeight','sources','atlasColumns','sourceCodedWidth','sourceCodedHeight','sourceDisplayWidth','sourceDisplayHeight'])
  assert(!sameSceneGeometry(mixed,{...copied,[field]:(mixed[field]??0)+1}));
for(const field of ['id','source','x','y','width','height','z'])
  assert(!sameSceneGeometry(mixed,{...copied,windows:copied.windows.map((w,i)=>i? w:{...w,[field]:w[field]+1})}));
for(const field of ['x','y','width','height'])
  assert(!sameSceneGeometry(mixed,{...copied,sourceRects:copied.sourceRects.map((r,i)=>i?r:{...r,[field]:r[field]+1})}));
assert(!sameSceneGeometry(mixed,{...copied,windows:copied.windows.slice().reverse()}));
assert(!sameSceneGeometry(null,mixed));
const {sameSceneGeometry:webSame}=await import('../web/cast/receiver-model.mjs');
assert(webSame(mixed,copied));
console.log('RETAINED_SCENE_GEOMETRY_PASS');
