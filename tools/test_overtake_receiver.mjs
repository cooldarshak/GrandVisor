import assert from 'node:assert/strict';
import {decodeOvertakes,OvertakePresentation,overtakePlacement} from '../web/cast/overtake-receiver.mjs';
import {fitScene} from '../web/cast/receiver-model.mjs';
assert.deepEqual(overtakePlacement(fitScene(1920,1080,1920,1080)),{left:96,top:32.4,maxWidth:1728});
assert.deepEqual(overtakePlacement(fitScene(1920,800,1920,1080)),{left:96,top:164,maxWidth:1728});
assert.deepEqual(overtakePlacement(fitScene(1080,1920,1920,1080)),{left:686.625,top:32.4,maxWidth:546.75});
const wire=(events)=>({version:1,size:100,opacity:90,sound:false,events});
const pred=(a,b,pos)=>[0,a,b,pos,187,null,null,0];
const pass=(a,b,pos)=>[1,a,b,pos,null,4,3,0];
assert.equal(decodeOvertakes(undefined),null);
assert.equal(decodeOvertakes(wire([pass('1','1',1000)])),null);
assert.equal(decodeOvertakes(wire([[0,'1','44',1000,6000,null,null,0]])),null);
assert.equal(decodeOvertakes(wire(Array.from({length:17},()=>pred('1','44',1000)))),null);
const m=new OvertakePresentation();
const payload=decodeOvertakes(wire([pred('1','44',1000)]));
assert.equal(m.update(payload,1000,0,'a',true,3).length,0); // initial snapshot
const fresh=decodeOvertakes(wire([pred('1','44',1100),pred('16','63',1100),pass('14','55',1100)]));
let visible=m.update(fresh,1100,100,'a',true,3);
assert.equal(visible.length,3);assert.equal(visible[0].kind,1);
const since=visible.map(x=>x.since);
assert.deepEqual(m.update(fresh,1300,300,'a',true,3).map(x=>x.since),since);
assert.equal(m.update(fresh,2100,1100,'a',true,3).length,0);
assert.equal(m.update(fresh,2100,1200,'a',false,3).length,0);
assert.equal(m.update(fresh,2100,1300,'a',true,3).length,0);
assert.equal(m.update(fresh,1100,1400,'b',true,3).length,0);
const future=decodeOvertakes(wire([pass('1','44',1200)]));
assert.equal(m.update(future,1150,1450,'b',true,3).length,0);
assert.equal(m.update(future,1200,1500,'b',true,3).length,1);
console.log('PLAN_O_WEB_RECEIVER_PASS: optional schema, multiple events, priority, one-second lifetime, pause, seek, future event');

const withdraw=new OvertakePresentation();
withdraw.update(decodeOvertakes(wire([])),1000,0,'a',true,1);
const one=decodeOvertakes(wire([pred('1','44',1100)]));
assert.equal(withdraw.update(one,1100,100,'a',true,1).length,1);
const two=decodeOvertakes(wire([pred('1','44',1100),pred('16','63',1200)]));
assert.equal(withdraw.update(two,1200,200,'a',true,1).length,1);
assert.equal(withdraw.update(decodeOvertakes(wire([])),2100,1100,'a',true,1).length,0);
assert.equal(withdraw.update(decodeOvertakes(wire([pass('1','44',800)])),800,1200,'a',true,1).length,0);
console.log('PLAN_O_WEB_WITHDRAWAL_PASS');

for(const ms of Array.from({length:21},(_,i)=>1000+100*i)){
  const model=new OvertakePresentation();
  const initial=decodeOvertakes({...wire([]),durationMs:ms});
  const payload=decodeOvertakes({...wire([pred('1','44',1100)]),durationMs:ms});
  model.update(initial,1000,0,'duration',true,2);
  const first=model.update(payload,1100,100,'duration',true,2)[0];
  assert.equal(first.durationMs,ms);
  assert.deepEqual(model.update(initial,1200,99+ms,'duration',true,2)[0],first);
  assert.equal(model.update(initial,1300,100+ms,'duration',true,2).length,0);
}
for(const invalid of [undefined,2550,900,3100,-1,1500.5,'3000',null])
  assert.equal(decodeOvertakes({...wire([]),durationMs:invalid}).durationMs,1000);
console.log('PLAN_O_DURATION_PASS');

const priority=new OvertakePresentation();
priority.update(decodeOvertakes(wire([])),1000,0,'priority',true,1);
priority.update(decodeOvertakes({...wire([pred('1','44',1100)]),durationMs:3000}),1100,100,'priority',true,1);
assert.equal(priority.update(decodeOvertakes({...wire([pass('1','44',1200)]),durationMs:3000}),1200,200,'priority',true,1)[0].kind,1);
console.log('PLAN_O_CONFIRMATION_PRIORITY_PASS');

for(const reverse of [true,false]){
  const m=new OvertakePresentation(),epoch='reverse';
  const publish=(events,pos)=>m.update(decodeOvertakes(wire(events)),pos,pos,epoch,true,3);
  publish([],900);
  const events=[pred('1','44',1100),pass('1','44',1200)];
  assert.deepEqual(publish(reverse?events.reverse():events,1200).map(e=>e.kind),[1]);
  assert.deepEqual(publish([pred('1','44',1150)],1300).map(e=>e.kind),[1]);
  assert.deepEqual(publish([pred('1','44',1400)],1500).map(e=>e.kind),[1,0]);
}
