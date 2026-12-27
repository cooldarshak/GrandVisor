"""Optional PyAV host control. No AudioTrack, hardware decoder, or surface."""
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
from pathlib import Path
import tempfile
import threading
import time
import sys

import av
import progressive


def packets(data):
    with av.open(BytesIO(data),format='mov') as movie:
        return movie.streams.video[0].codec_context.extradata, [p for p in movie.demux(video=0) if p.size]


def verify(picture,idx,activated):
    luma=picture.planes[0]
    view=memoryview(luma)
    for cam,x,y,scale in [(0,0,0,4),(1,2048,0,1),(2 if activated else 1,2560,0,1)]:
        offset=(y+135*scale)*luma.line_size+x
        marker=sum((view[offset+(j*2+1)*15*scale]>128)<<j for j in range(16))
        if marker!=1|cam<<1|idx<<6|(scale-1)<<13|1<<15:
            raise ValueError(('motion',idx,cam,marker))


class Player:
    def __init__(self):
        self.gate_ready=threading.Event()
        self.choice=threading.Event()
        self.ready=threading.Event()
        self.pending=[]

    def deliver(self,data,ordinal):
        csd,more=packets(self.init+data)
        if csd!=self.csd:
            raise ValueError('unexpected decoder configuration')
        self.pending.extend(more)
        if ordinal>=2 and not self.ready.is_set():
            self.available=time.monotonic_ns()
            self.ready.set()

    def present(self,folder,lead,early,ahead):
        if not self.gate_ready.wait(10):
            raise TimeoutError('native writer')
        self.init=(folder/'init.mp4').read_bytes()
        self.csd,prior=packets((folder/'prior.mp4').read_bytes())
        codec=av.CodecContext.create('hevc','r')
        codec.thread_count=1
        codec.extradata=self.csd
        codec.open()
        if ahead:
            return self.buffered(lead,early,codec,prior)
        start=time.monotonic_ns()
        activated=False
        first=motion=last=0
        max_gap=0
        # Three distinct timing probes. A late choice must continue with
        # the incumbent until the next closed group. Never wait for bytes.
        for frame in range(3*96):
            target=start+frame*20_000_000
            time.sleep(max(0,(target-time.monotonic_ns())*1e-9))
            idx=frame%96
            if frame==96-lead//20:
                self.start=time.monotonic_ns()
                self.choice.set()
            if idx==0 and frame>0:
                prepared=self.ready.is_set() and self.available<=target-40_000_000
                activated=prepared and (early or len(self.pending)==96)
                if activated:
                    cut=frame
            source=self.pending if activated else prior
            if idx>=len(source):
                raise ValueError('playback starvation')
            # Each test group has local timestamps starting at zero. Map
            # them to the ongoing 90 kHz programme timeline exactly once.
            packet=av.Packet(bytes(source[idx]))
            if source[idx].pts!=idx*1800 or source[idx].dts!=idx*1800:
                raise ValueError('source time')
            packet.time_base=source[idx].time_base
            packet.pts=packet.dts=frame*1800
            image,=codec.decode(packet)
            if image.pts!=frame*1800:
                raise ValueError('decoder time')
            verify(image,idx,activated)
            now=time.monotonic_ns()
            if last:
                max_gap=max(max_gap,now-last)
            last=now
            if activated and idx==0:
                first=now
            if activated and idx==1:
                motion=now
            if activated and idx==95:
                break
        if not motion or codec.decode(None):
            raise ValueError('output incomplete')
        return dict(leadMs=lead,policy='prefix' if early else 'whole',cutFrame=cut,
                    readyUs=(self.available-self.start)//1000,firstUs=(first-self.start)//1000,
                    motionUs=(motion-self.start)//1000,maxGapUs=max_gap//1000,frames=frame+1)


    def buffered(self,lead,early,codec,prior):
        # Keep at most two decoded pictures in front of the paced sink.
        # The same codec and gate apply. Never reserve an extra 1.92 s group.
        def decode(source,frame):
            idx=frame%96
            if idx>=len(source):
                raise ValueError('playback starvation')
            packet=av.Packet(bytes(source[idx]))
            if source[idx].pts!=idx*1800 or source[idx].dts!=idx*1800:
                raise ValueError('source time')
            packet.time_base=source[idx].time_base
            packet.pts=packet.dts=frame*1800
            picture,=codec.decode(packet)
            if picture.pts!=frame*1800:
                raise ValueError('decoder time')
            return picture

        origin=time.monotonic_ns()+40_000_000
        first=motion=last=max_gap=0
        activated=False
        with ThreadPoolExecutor(max_workers=1) as decoder:
            queued={}
            cut=None
            for frame in range(3*96):
                # The sink drives decode. Decide the next group just after
                # presenting the frame 40 ms before the cut.
                if frame==0:
                    for n in (0,1):
                        queued[n]=decoder.submit(decode,prior,n)
                picture=queued.pop(frame).result(timeout=2)
                target=origin+frame*20_000_000
                time.sleep(max(0,(target-time.monotonic_ns())*1e-9))
                idx=frame%96
                activated=cut is not None and frame>=cut
                verify(picture,idx,activated)
                now=time.monotonic_ns()
                if last:
                    max_gap=max(max_gap,now-last)
                last=now
                if frame==96-lead//20:
                    self.start=time.monotonic_ns()
                    self.choice.set()
                if activated and idx==0:
                    first=now
                if activated and idx==1:
                    motion=now
                if activated and idx==95:
                    break
                future=frame+2
                if future%96==0 and cut is None:
                    prepared=self.ready.is_set() and self.available<=target
                    if prepared and (early or len(self.pending)==96):
                        cut=future
                if cut is None or future<cut+96:
                    source=self.pending if cut is not None and future>=cut else prior
                    queued[future]=decoder.submit(decode,source,future)
        if not motion or codec.decode(None):
            raise ValueError('output incomplete')
        return dict(leadMs=lead,policy='prefix' if early else 'whole',cutFrame=cut,
                    readyUs=(self.available-self.start)//1000,firstUs=(first-self.start)//1000,
                    motionUs=(motion-self.start)//1000,maxGapUs=max_gap//1000,frames=frame+1)


def trials(tmp,server):
    rows=[]
    with ThreadPoolExecutor(max_workers=1) as work:
        for lead,early in [(600,True),(600,False),(1100,True),(300,True)]*3:
            playback=Player()
            fetch=work.submit(progressive.request,tmp,server,len(rows)+1,playback)
            stats=playback.present(tmp,lead,early,'--ahead' in sys.argv)
            rows.append({**fetch.result(),**stats})
    return rows


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as folder:
        progressive.run(Path(folder),trials)
