"""Score an A7 switch export, retaining missing attempts and repeated observations."""
import argparse

import csv
from math import ceil
from pathlib import Path

MODES=('control96','deadline96','control24','deadline24','transfer96','moving')
DELIVERY=('whole96','prefix96','tight96')
COUNT=12


def parse(text):
    for line in text.splitlines():
        if '): ' in line:
            line=line.split('): ',1)[1]
        first, _, rest=line.strip().partition(' ')
        if first not in ('ROW','BEGIN','END','FINISHED','FAIL','POOL','UPGRADE','START','WIRE'):
            continue
        fields={}
        for item in rest.split():
            key,sep,value=item.partition('=')
            if not sep or key in fields:
                raise ValueError('Invalid field')
            fields[key]=int(value) if value.lstrip('-').isdigit() else value
        yield first,fields


def clean(row):
    return (row['tracks']==row['decoders']==1 and row['releases']==row['errors']==row['stalls']==0
            and row['jumps']==row['drops']==row['underruns']==row.get('flushes')==0
            and 0<row['gapUs']<=100000 and 0<row['headGapUs']<=100000 and row.get('headDelta',1)>0)


def validate(row):
    mode=row['mode']
    if not (0<row['firstUs']<row['motionUs'] and row['headDelta']>0):
        raise ValueError('Missing motion or PCM progress')
    if row['resident'] not in ('true','false') or (row['resident']=='true')!=bool(row['atMask'] & (1<<(row['cam']-1))):
        raise ValueError('Readiness does not match driver')
    if mode=='moving':
        return
    step=24 if mode.endswith('24') else 96
    boundary=(row['frame']//step+1)*step
    if row['activeAtChoice'] or row['ready'] or row['atMask'] or row['firstLegal']!=boundary:
        raise ValueError('Not a fresh request')
    if row['cut']<boundary or row['cut']%step or row['queued']>=row['cut']:
        raise ValueError('Illegal or already submitted cut')
    if mode=='transfer96' and not (0<row['firstByteUs']<=row['lastByteUs']<=row['usableUs']<row['firstUs']):
        raise ValueError('Transfer missing or misordered')
    if mode in DELIVERY:
        if not 0<row['firstByteUs']<=row['usableUs']<row['firstUs']:
            raise ValueError('Invalid access-unit readiness')
        if mode=='whole96' and not row['firstByteUs']<=row['lastByteUs']<=row['usableUs']:
            raise ValueError('Whole-response control released early')


def join_transfers(records):
    # A fast result can precede the end of the HTTP response. Cross-check
    # against the eventual transfer rather than inventing an end time.
    wires={}
    for tag,w in records:
        if tag!='WIRE':
            continue
        key=w['mode'],w['trial']
        if key in wires or w['mode'] not in DELIVERY:
            raise ValueError('Unknown or duplicate wire event')
        wires[key]=w
    for tag,r in records:
        if tag!='ROW' or r['mode'] not in DELIVERY:
            continue
        w=wires.get((r['mode'],r['trial']))
        if not w:
            continue
        if (any(r[k]!=w[k] for k in ('cam','firstByteUs','usableUs')) or
            r['lastByteUs'] not in (-1,w['lastByteUs']) or w['lastByteUs']<w['firstByteUs']):
            raise ValueError('Conflicting wire evidence')
        r['lastByteUs']=w['lastByteUs']
    return records


def percentile(rows,key,q):
    values=sorted(r[key] for r in rows)
    return round(values[ceil(q*len(values))-1]/1000,1) if values else ''


def summary(records,mode):
    def events(key):
        return [r for k,r in records if k==key and r.get('mode')==mode]
    rows=events('ROW')
    if [r['trial'] for r in rows]!=list(range(1,len(rows)+1)) or len(rows)>COUNT:
        raise ValueError('Missing or duplicate trial')
    for row in rows:
        validate(row)
    ends=events('END')
    end=ends[0] if len(ends)==1 else None
    upgrades=events('UPGRADE')
    if upgrades and mode!='moving':
        raise ValueError('Unexpected upgrade')
    for idx,u in enumerate(upgrades):
        r=rows[idx]
        if u['cam']!=r['cam'] or u['trial']!=r['trial'] or not r['motionUs']<u['firstUs']<u['motionUs']:
            raise ValueError('Invalid upgrade')
    complete=bool(end and end['n']==len(rows)==COUNT and not events('FAIL') and
        len(events('START'))==len(events('BEGIN'))==1 and events('BEGIN')[0]['total']==COUNT
        and sum(k=='FINISHED' for k,_ in records)==1
        and (mode not in DELIVERY or sorted(w['trial'] for w in events('WIRE'))==list(range(1,COUNT+1)))
        and (mode!='moving' or len(upgrades)==len(events('POOL'))==COUNT))
    metrics=dict(mode=mode,planned=COUNT,observed=len(rows),complete=int(complete),
        under700=sum(r['motionUs']<700000 for r in rows),
        continuousUnder700=sum(r['motionUs']<700000 and clean(r) for r in rows),
        resident=sum(r['resident']=='true' for r in rows),
        missedEntry='' if mode=='moving' else sum(r['firstLegal']<r['cut'] for r in rows),
        firstP50=percentile(rows,'firstUs',.5),motionP50=percentile(rows,'motionUs',.5),
        motionP95=percentile(rows,'motionUs',.95),worstMs=percentile(rows,'motionUs',1),
        qualityP50=percentile(upgrades,'motionUs',.5),fullContinuity=int(complete and clean(end) and all(map(clean,rows))))
    for key in ('codec','decoders','tracks','releases','flushes','underruns','stalls','drops','jumps','errors',
                'gapUs','headGapUs','durationUs','cpuMs','pssKiB'):
        metrics[key]=end.get(key,'') if end else ''
    return metrics


def write(file,rows):
    with file.open('w',newline='') as stream:
        writer=csv.DictWriter(stream,fieldnames=list(rows[0]),lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)


if __name__=='__main__':
    cli=argparse.ArgumentParser()
    cli.add_argument('files',nargs='+',type=Path)
    cli.add_argument('--out',type=Path)
    args=cli.parse_args()
    results=[]
    requests=[]
    for path in args.files:
        records=join_transfers(list(parse(path.read_text())))
        observed={r.get('mode') for _,r in records}
        delivery=DELIVERY if 'tight96' in observed else DELIVERY[:2]
        for mode in (delivery if observed.intersection(DELIVERY) else MODES):
            result=summary(records,mode)
            results.append(dict(profile=path.stem,**result))
            print(path.stem,mode,*(f'{k}={result[k]}' for k in
                ('under700','continuousUnder700','motionP50','motionP95','fullContinuity')))
        requests.extend(dict(profile=path.stem,**row) for tag,row in records if tag=='ROW')
    if args.out:
        write(args.out/'summary.csv',results)
        if requests:
            write(args.out/'requests.csv',requests)
