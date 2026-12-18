#!/usr/bin/env python3
"""Fail closed on missing/duplicate clear production playback cases.
A capability fallback is explicit, never counts as candidate activation."""
import json
import re
import sys
from pathlib import Path
from plan_j_compare import NAMED,CUSTOM
TV_NAMED=("J-MOB-00","J-MOB-01","J-MOB-03","J-TV-03","J-MOB-04","J-TV-05","J-MOB-02","J-MOB-05","J-MOB-06")
def audit(feeds,lines,device="phone"):
    if device not in ("phone","tv"):raise ValueError("unknown device")
    profiles=[(p,"named") for p in TV_NAMED] if device=="tv" else [(p,"named") for p in NAMED]+[("J-MOB-07",v) for v in CUSTOM]
    expected={(i,s) for i in range(len(profiles)) for s in ("OFF","map","tower","map+tower")}
    seen={};complete=[];fixtures=set();overlap={}
    expected_overlap=set() if device=="tv" else set(profiles[1:])
    for line in lines:
        if not any(tag in line for tag in ("PLAN_J_PLAYBACK_CASE ","PLAN_J_PLAYBACK_MATRIX_COMPLETE ","PLAN_J_OVERLAP_CASE ")):continue
        fields=dict(re.findall(r"(\w+)=([^\s]+)",line))
        if int(fields["feeds"])!=feeds:raise ValueError("unexpected feed count")
        if "PLAN_J_OVERLAP_CASE " not in line and fields.get("device","phone")!=device:raise ValueError("wrong device evidence")
        digest=fields["fixtureSha256"]
        if not re.fullmatch(r"[0-9a-f]{64}",digest):raise ValueError("bad fixture identity")
        fixtures.add(digest)
        if "PLAN_J_OVERLAP_CASE " in line:
            key=(fields["profile"],fields.get("customCase","named"))
            allowed={"ACTIVE","CAPABILITY_FALLBACK"} if key==("J-MOB-07","gl-extras") else {"ACTIVE"}
            if key not in expected_overlap or key in overlap or fields.get("outcome") not in allowed or fields.get("decoderOwners")!="1" or any(fields.get(k)!="true" for k in ("unlocked","alpha","overlap","videoOverlap")):
                raise ValueError("invalid or duplicate overlapping playback case")
            if fields.get("outcome")=="CAPABILITY_FALLBACK" and fields.get("capability")!="GL_FLAG_NOT_OBSERVED":raise ValueError("unproven hardware capability fallback")
            overlap[key]=fields
            continue
        if "PLAN_J_PLAYBACK_MATRIX_COMPLETE " in line:
            complete.append(fields);continue
        key=(int(fields["index"]),fields["scope"])
        if key not in expected or key in seen or fields["outcome"] not in ("ACTIVE_OR_OFF","CAPABILITY_FALLBACK"):raise ValueError("unknown, duplicate or invalid case")
        if (fields["profile"],fields["customCase"])!=profiles[key[0]]:raise ValueError("profile or Custom vector mismatch")
        if fields["qualification"]!="CLEAR_ACTUAL_DECODER_NOT_PHYSICAL":raise ValueError("wrong qualification")
        if fields["scope"]=="OFF" and fields["outcome"]!="ACTIVE_OR_OFF":raise ValueError("OFF failed")
        seen[key]=fields
    if set(seen)!=expected or len(fixtures)!=1 or len(complete)!=1 or int(complete[0]["cases"])!=len(expected) or complete[0]["decoderOwners"]!="1":
        raise ValueError("missing case or completion evidence")
    if set(overlap)!=expected_overlap:raise ValueError("missing named or Custom overlapping playback cases")
    return {"feeds":feeds,"device":device,"cases":len(seen),"overlapCases":len(overlap),"overlapFallbacks":[x for x in overlap.values() if x["outcome"]!="ACTIVE"],"activatedOrOff":sum(x["outcome"]=="ACTIVE_OR_OFF" for x in seen.values()),
            "fallbacks":[x for x in seen.values() if x["outcome"]=="CAPABILITY_FALLBACK"],
            "fixtureSha256":next(iter(fixtures)),"qualification":"CLEAR_ACTUAL_DECODER_NOT_PHYSICAL"}
if __name__=="__main__":
    n,log,out,*device=sys.argv[1:]
    Path(out).write_text(json.dumps(audit(int(n),Path(log).read_text().splitlines(),device[0] if device else "phone"),indent=2))
