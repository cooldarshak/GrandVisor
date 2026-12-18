#!/usr/bin/env python3
"""Extract exact startup and seek samples from a single Pitwall log export.

Codec acknowledgements and physical screen presentation are distinct. This
script does not infer physical presentation from codec output or EGL swaps.
"""
import argparse
import json
import math
import re
from collections import defaultdict
from datetime import datetime
from pathlib import Path

LINE = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})\s+(\d+)\s+\d+\s+[VDIWEFAS]\s+(\S+):\s+(.*)$")
KV = re.compile(r"(?:^|\s)([A-Za-z][A-Za-z0-9_]*)=([^\s]+)")

def millis(value):
    return int(datetime.strptime("2000-" + value,"%Y-%m-%d %H:%M:%S.%f").timestamp()*1000)

def percentile(values, q):
    return sorted(values)[max(0, math.ceil(len(values)*q)-1)]

def analyze(lines):
    preflight, active, atlas, installs, seeks, direct = {}, {}, {}, {}, {}, {}
    samples, incomplete = [], []
    def complete(kind, identity, duration, line, extra=None):
        if duration < 0:
            raise ValueError("negative duration")
        row={"kind":kind,"identity":list(identity),"elapsedMs":duration,
             "endLine":line,"physicalPresentation":"NOT_MEASURED"}
        if extra: row.update(extra)
        samples.append(row)
    for no,line in enumerate(lines,1):
        matched=LINE.match(line)
        if not matched: continue
        stamp,pid,tag,message=matched.groups()
        at=millis(stamp)
        fields=dict(KV.findall(message))
        if message.startswith("F1_STARTUP_STAGE "):
            key=(pid,fields.get("path"),fields.get("content"),fields.get("generation"))
            stage=fields.get("stage")
            if stage=="PREFLIGHT":
                # Retire ambiguous/stale previous generation, not its successor.
                previous=active.get(pid)
                if previous in preflight:
                    incomplete.append({"kind":"composition","identity":list(previous),"reason":"superseded"})
                    preflight.pop(previous)
                active[pid]=key
                preflight[key]={"start":at,"startLine":no}
            elif key in preflight:
                preflight[key][stage]=at
                if stage in ("FAILED","SUPERSEDED","PREFLIGHT_FAILED","PREFLIGHT_SUPERSEDED"):
                    incomplete.append({"kind":"composition","identity":list(key),"reason":stage})
                    preflight.pop(key)
                    if active.get(pid)==key: active.pop(pid,None)
        elif message.startswith("ARCHIVE_STARTUP_STAGE "):
            key=(pid,fields.get("atlasSession"),fields.get("epoch"))
            stage=fields.get("stage")
            if stage=="HOST_MEDIA_SOURCE_INSTALL":
                current=active.get(pid)
                pending=preflight.get(current)
                if pending and current[1]=="CLEAR" and "SOURCES_RELEASED" in pending:
                    atlas[key]=current
            elif stage=="DECODER_FIRST_FRAME":
                current=atlas.pop(key,None)
                pending=preflight.pop(current,None)
                if pending:
                    complete("clear-composition-preflight-to-codec",current,at-pending["start"],no,
                             {"startLine":pending["startLine"],"atlasSession":key[1]})
                    if active.get(pid)==current: active.pop(pid,None)
        elif tag=="PitwallPlayback":
            event=fields.get("event")
            if event=="startup-created" and fields.get("feed"):
                key=(pid,fields["feed"])
                if key in direct:
                    incomplete.append({"kind":"direct-startup","identity":list(key),"reason":"superseded"})
                direct[key]=(at,no)
            elif event=="startup-rendered" and fields.get("feed"):
                key=(pid,fields["feed"])
                start=direct.pop(key,None)
                if start and "elapsedMs" in fields:
                    complete("player-created-to-codec",key,int(fields["elapsedMs"]),no,
                             {"startLine":start[1]})
            elif event=="archive-startup-begin":
                key=(pid,fields.get("feed"),fields.get("generation"))
                installs[key]=(at,no)
            elif event=="archive-startup-rendered":
                key=(pid,fields.get("feed"),fields.get("generation"))
                start=installs.pop(key,None)
                if start and "elapsedMs" in fields:
                    complete("archive-host-install-to-codec",key,int(fields["elapsedMs"]),no,
                             {"startLine":start[1]})
            elif event in ("position-discontinuity","discontinuity") and fields.get("seek") not in (None,"0") and fields.get("reason")=="1":
                key=(pid,fields.get("feed"),fields.get("seek"))
                seeks[key]=(at,no)
            elif event=="seek-rendered":
                key=(pid,fields.get("feed"),fields.get("seek"))
                start=seeks.pop(key,None)
                if start and "elapsedMs" in fields:
                    complete("committed-seek-to-codec",key,int(fields["elapsedMs"]),no,
                             {"startLine":start[1]})
    for key in preflight:
        incomplete.append({"kind":"composition","identity":list(key),"reason":"no unambiguous first-frame acknowledgement"})
    for key in installs:
        incomplete.append({"kind":"archive-host","identity":list(key),"reason":"no matching rendered acknowledgement"})
    for key in direct:
        incomplete.append({"kind":"direct-startup","identity":list(key),"reason":"no matching codec acknowledgement"})
    for key in seeks:
        incomplete.append({"kind":"seek","identity":list(key),"reason":"no matching seek-rendered acknowledgement"})
    by_kind=defaultdict(list)
    for sample in samples: by_kind[sample["kind"]].append(sample["elapsedMs"])
    return {"scope":"CODEC_ACKNOWLEDGEMENT_ONLY", "samples":samples, "incomplete":incomplete,
            "physicalPresentation":"NOT_MEASURED",
            "statistics":{kind:{"count":len(values),"p50Ms":percentile(values,.5),
                                  "p95Ms":percentile(values,.95),"p99Ms":percentile(values,.99),
                                  "p99Qualified":len(values)>=100}
                          for kind,values in sorted(by_kind.items())}}

if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log",type=Path)
    args=parser.parse_args()
    with args.log.open(encoding="utf-8",errors="replace") as stream:
        print(json.dumps(analyze(stream),indent=2))
