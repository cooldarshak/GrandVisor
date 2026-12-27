"""Rebuild the A7 preview result tables from the emitted, unrounded A7P events."""
import csv
import math
from pathlib import Path

HERE = Path(__file__).resolve().parent
PROFILES = ('phone31','tv31-lowram','tv31-standard')
FULL = dict(fresh=8, picker=8, director=10, pool8=8, pool25=25, pool22=22)
COMPACT = dict(compactFresh=8, pair=100, compactDirector=10)
EXPECTED = {**FULL, **COMPACT}
SETS = [('',FULL,300),('compact-',COMPACT,120),('control-',COMPACT,300)]


def events(path):
    for line in path.read_text().splitlines():
        kind, *parts = line.strip().split()
        if kind not in ('START','BEGIN','ROW','READY','UPGRADE','END','HINT','FAIL','OPEN'):
            continue
        values = {}
        for kv in parts:
            k,v = kv.split('=',1)
            if k in values:
                raise ValueError(f'duplicate key {kv}')
            values[k] = int(v) if v.lstrip('-').isdigit() else v
        yield kind,values


def percentile(values, pct):
    if not values:
        return '—'
    return round(sorted(values)[math.ceil(len(values)*pct/100)-1]/1000,1)


def continuous(row):
    return (row['decoders']==1 and row['tracks']==1 and row['releases']==0 and
            row['stalls']==row['drops']==row['jumps']==row['errors']==row['underruns']==0 and
            row['gapUs']<=100000 and row['headGapUs']<=100000 and row.get('headDelta',1)>0)


def summarize(profile, mode, data):
    def rows(key):
        return [r for k,r in data if k==key and r['mode']==mode]
    expected = EXPECTED[mode]
    begin, = rows('BEGIN')
    end, = rows('END')
    choices = rows('ROW')
    assert begin['total']==expected and end['n']==len(choices)<=expected
    assert [r['trial'] for r in choices]==list(range(1,len(choices)+1))
    assert all(0<r['firstUs']<r['motionUs'] and r['headDelta']>0 for r in choices)
    if mode in ('fresh','compactFresh'):
        assert all(r['resident']=='false' and r['ready']==0 and r['cut']>r['frame']
                   and r['cut']%96==0 for r in choices)
    if mode.startswith('pool') or mode in ('picker','pair'):
        if choices:
            ready, = rows('READY')
            assert ready['moving']==begin['slots'] and ready['fromStartUs']>0
        if mode=='pair':
            assert all(a['cam']!=b['cam'] for a,b in zip(choices,choices[1:]))
        assert all(r['resident']=='true' and r['ready']==begin['slots'] for r in choices)
        if mode.startswith('pool'):
            assert len({r['cam'] for r in choices})==len(choices)
    if mode in ('director','compactDirector'):
        assert len(rows('HINT'))>=len(choices)
    upgrades = rows('UPGRADE')
    assert all(r['trial']==i+1 and r['cam']==choices[i]['cam'] and
               r['motionUs']>r['firstUs']>choices[i]['motionUs'] for i,r in enumerate(upgrades))
    complete = (len(choices)==expected and not rows('FAIL') and
                (mode!='picker' or len(upgrades)==expected))
    clean = complete and continuous(end) and all(continuous(r) for r in choices)
    motion = [r['motionUs'] for r in choices]
    hits = sum(x<700000 for x in motion)
    per_request = sum(continuous(r) and r['motionUs']<700000 for r in choices)
    prepared = sum(r['resident']=='true' for r in choices)
    ready = rows('READY')
    start = rows('START')
    stats = dict(profile=profile,case=mode,planned=expected,observed=len(choices),prepared=prepared,
        firstP50ms=percentile([r['firstUs'] for r in choices],50),
        p50ms=percentile(motion,50),p95ms=percentile(motion,95),worstMs=percentile(motion,100),
        under200=sum(x<200000 for x in motion),under700=hits,cleanRequestsUnder700=per_request,
        wholeCellClean=int(clean),mainGapMaxMs=round(end['gapUs']/1000,1),
        headObservationGapMaxMs=round(end['headGapUs']/1000,1),underruns=end['underruns'],
        stalls=end['stalls'],drops=end['drops'],skipped=end['skipped'],codec=end['codec'],
        decoderStarts=end['decoders'],releases=end['releases'],audioTracks=end['tracks'],
        firstProgrammeMs=round(start[0]['mainUs']/1000,1) if start else '',
        readyFromStartMs=round(ready[0]['fromStartUs']/1000,1) if ready else '',
        pickerOpenToReadyMs=round(ready[0]['openUs']/1000,1) if ready and mode=='picker' else '',
        upgradeP50ms=percentile([r['motionUs'] for r in upgrades],50),
        upgradeP95ms=percentile([r['motionUs'] for r in upgrades],95),
        appCpuCorePct=round(end['cpuMs']*100000/max(1,end['durationUs']),1),
        finalPssMiB=round(end['pssKiB']/1024,1))
    return stats, [dict(profile=profile,**r) for r in choices]


def write(name, rows):
    with (HERE/name).open('w',newline='') as f:
        writer = csv.DictWriter(f,fieldnames=rows[0],lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)


def main():
    stats, trials = [], []
    for profile in PROFILES:
        previous = {}
        for prefix, modes, lead in SETS:
            raw=list(events(HERE/(prefix+profile+'.txt')))
            assert {r['mode'] for k,r in raw}==set(modes)
            for mode in modes:
                if prefix=='control-':
                    begin, = [r for k,r in raw if k=='BEGIN' and r['mode']==mode]
                    assert begin['leadUs']==lead*1000
                row, choices = summarize(profile,mode,raw)
                if prefix=='compact-':
                    previous[mode]=[r['cam'] for r in choices]
                if prefix=='control-':
                    assert previous[mode][:len(choices)]==[r['cam'] for r in choices]
                stats.append(dict(videoLeadMs=lead,**row))
                trials.extend(dict(videoLeadMs=lead,**r) for r in choices)
    write('summary.csv',stats)
    write('requests.csv',trials)
    print(f"{len(trials)}/{sum(s['planned'] for s in stats)} measured, "
          f"{sum(s['wholeCellClean'] for s in stats)}/{len(stats)} continuous by lab checks")


if __name__=='__main__':
    main()
