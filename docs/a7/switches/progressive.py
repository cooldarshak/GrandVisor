"""Loopback HEVC prefix test with the repository's clear Rust delivery gate."""
import csv
import hashlib
from http.server import BaseHTTPRequestHandler, HTTPServer
from http.client import HTTPConnection
from pathlib import Path
import struct
import subprocess as sp
import sys
import tempfile
import threading
import time
from atlas import HERE, ROOT, pool


def compile_writer(tmp):
    crate=ROOT/'native/architecture-g/src'
    test=tmp/'native/architecture-g/src'
    test.mkdir(parents=True)
    # Keep internal test-only visibility and preserve relative fixture paths.
    (tmp/'app').symlink_to(ROOT/'app',target_is_directory=True)
    for path in crate.iterdir():
        if path.name!='lib.rs':
            (test/path.name).symlink_to(path,target_is_directory=path.is_dir())
    main=test/'lib.rs'
    main.write_text((crate/'lib.rs').read_text()+'\n'+(HERE/'progressive.rs').read_text())
    sp.run(['rustc','--edition=2021','--cfg','test','-A','dead_code','-A','unused_imports','-O',
            main,'-o',tmp/'gate'],check=True)


def decode(path):
    # Decode the exported units independently from the measurement and
    # compare every marker plus every pixel with a full parent decode.
    sha=hashlib.sha256()
    with sp.Popen(['ffmpeg','-v','error','-xerror','-threads','2','-i',path,
        '-pix_fmt','yuv420p','-f','rawvideo','pipe:1'],stdout=sp.PIPE) as player:
        for i in range(96):
            frame=player.stdout.read(3072*1280*3//2)
            sha.update(frame)
            for cam,x,y,scale in [(0,0,0,4),(1,2048,0,1),(2,2560,0,1)]:
                p=(y+135*scale)*3072+x
                marker=sum((frame[p+(j*2+1)*15*scale]>128)<<j for j in range(16))
                if marker!=1|cam<<1|i<<6|(scale-1)<<13|1<<15:
                    raise ValueError((i,cam,marker))
        if player.stdout.read(1) or player.wait():
            raise ValueError('decode')
    return sha.hexdigest()


def request(tmp,server,trial,play=None):
    conn=HTTPConnection(*server.server_address,timeout=5)
    command=[tmp/'gate',tmp]+(['play'] if play else [])
    with sp.Popen(command,stdin=sp.PIPE,stdout=sp.PIPE) as gate:
        if gate.stdout.readline()!=b'ready\n':
            raise RuntimeError('writer startup')
        if play:
            play.gate_ready.set()
            if not play.choice.wait(10):
                raise TimeoutError('missing choice')
        start=play.start if play else time.monotonic_ns()
        def elapsed():
            return (time.monotonic_ns()-start)//1000
        conn.request('GET','/generated')
        reply=conn.getresponse()
        size=reply.length
        gate.stdin.write(struct.pack('>I',size))
        row=dict(trial=trial,bytes=size)
        wire=0
        while wire<size:
            block=reply.read1(65536)
            if not block:
                raise ValueError('truncated input')
            wire+=len(block)
            row.setdefault('firstByteUs',elapsed())
            if wire==size:
                row['lastByteUs']=elapsed()
            gate.stdin.write(struct.pack('>I',len(block))+block)
            gate.stdin.flush()
            line=gate.stdout.readline()
            if not line:
                raise RuntimeError('delivery rejected')
            n,prepared,ordinal,*sizes=map(int,line.split())
            if play and sizes[0]:
                play.deliver(gate.stdout.read(sizes[0]),ordinal)
            if n!=wire:
                raise ValueError('byte count')
            if ordinal>=1:
                row.setdefault('firstUnitUs',elapsed())
                row.setdefault('firstUnitBytes',wire)
            if ordinal>=2:
                row.setdefault('nineReadyUs',elapsed())
                row.setdefault('nineReadyBytes',wire)
        if gate.wait():
            raise RuntimeError('parent invalid')
        row['verifiedParentUs']=elapsed()
        row['unitsHash']=hashlib.sha256((tmp/'units.mp4').read_bytes()).hexdigest()
    conn.close()
    return row


def run(tmp,runner=None):
    compile_writer(tmp)
    for i in range(3):
        pool.encode((tmp,i))
    if '--suffix' in sys.argv:
        sp.run([tmp/'gate',tmp,'suffix'],check=True)
        if decode(tmp/'units.mp4') != decode(tmp/'whole.mp4'):
            raise ValueError('Single-response units differ from the full decode')
        print('single_body decoded_frames=96 markers=matched pixels=identical')
        return
    body=(tmp/'2.frag').read_bytes()
    class Origin(BaseHTTPRequestHandler):
        def do_GET(self):
            time.sleep(.48)
            self.send_response(200)
            self.send_header('Content-Length',str(len(body)))
            self.end_headers()
            for i in range(11):
                if i:
                    time.sleep(.05)
                self.wfile.write(body[i*len(body)//11:(i+1)*len(body)//11])
        def log_message(self,*args):
            pass
    with HTTPServer(('127.0.0.1',0),Origin) as server:
        worker=threading.Thread(target=server.serve_forever,daemon=True)
        worker.start()
        try:
            if runner:
                rows=runner(tmp,server)
            else:
                rows=[request(tmp,server,i+1) for i in range(12)]
        finally:
            server.shutdown()
            worker.join()
    if len({r['unitsHash'] for r in rows})!=1 or decode(tmp/'units.mp4')!=decode(tmp/'whole.mp4'):
        raise ValueError('output differs')
    writer=csv.DictWriter(sys.stdout,fieldnames=list(rows[0]),lineterminator='\n')
    writer.writeheader()
    writer.writerows(rows)


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as tmp:
        run(Path(tmp))
