"""Describe pooled, matched-phase emulator screens. No modelled rows."""
from collections import defaultdict
from pathlib import Path
import argparse
import csv
from math import ceil
from score import MODES, clean, parse

PROFILES = ('phone31','tv31-lowram','tv31-standard')


def load(path):
    with path.open() as data:
        return [{k:int(v) if v.lstrip('-').isdigit() else v for k,v in r.items()} for r in csv.DictReader(data)]


def pct(rows,field,fraction):
    values=sorted(r[field] for r in rows)
    if not values:
        return '—'
    return f'{values[ceil(len(values)*fraction)-1]/1000:.1f}'


def compare(folder):
    rows=load(folder/'requests.csv')
    summary=load(folder/'summary.csv')
    groups=defaultdict(list)
    for row in rows:
        groups[row['mode']].append(row)
    if len(summary)!=len(MODES)*len(PROFILES) or set((s['mode'],s['profile']) for s in summary)!={(m,p) for m in MODES for p in PROFILES}:
        raise ValueError('Incomplete profile coverage')
    key=lambda r: (r['profile'],r['trial'])
    if len({(r['mode'],key(r)) for r in rows})!=len(rows):
        raise ValueError('Duplicate row')
    for s in summary:
        if s['observed']!=sum(r['profile']==s['profile'] for r in groups[s['mode']]):
            raise ValueError('Stale summary')
    for row in groups['moving']:
        groups['prepared' if row['resident']=='true' else 'unprepared'].append(row)
        groups[row['requestClass']].append(row)
    print('| Test | Moving by 700 ms | With request continuity | First P50 | Motion P50 | Motion P95 | Worst |')
    print('|---|---:|---:|---:|---:|---:|---:|')
    for mode in (*MODES,'prepared','unprepared','picker','director'):
        observed=groups[mode]
        planned=sum(s['planned'] for s in summary if s['mode']==mode) or len(observed)
        fast=[r for r in observed if r['motionUs']<700000]
        print(f'| {mode} | {len(fast)}/{planned} | {sum(map(clean,fast))}/{planned} |',
              pct(observed,'firstUs',.5),'|',pct(observed,'motionUs',.5),'|',
              pct(observed,'motionUs',.95),'|',pct(observed,'motionUs',1),'|')
    for m in MODES[:-1]:
        cases=groups[m]
        print(m,'over 700 ms until next entry',sum((r['firstLegal']-r['frame'])*20>=700 for r in cases),
            'later entry',sum(r['cut']>r['firstLegal'] for r in cases),
            'saved after extraction',sum(r['frame']+r['ahead']>=r['cut']>r['queued'] for r in cases))
    for field in ['firstByteUs','lastByteUs','usableUs']:
        print('HTTP',field,'p50 ms',pct(groups['transfer96'],field,.5))
    for suffix in ('96','24'):
        before={key(r):r for r in groups['control'+suffix]}
        after={key(r):r for r in groups['deadline'+suffix]}
        pairs=[(before[k],after[k]) for k in before.keys() & after.keys()]
        if any(a['cam']!=b['cam'] for a,b in pairs):
            raise ValueError('Different camera order')
        print(suffix,'matched intentions',len(pairs),
              'actual phase identical',sum(a['phase']==b['phase'] for a,b in pairs),
              'miss to hit',sum(b['motionUs']<700000<=a['motionUs'] for a,b in pairs),
              'hit to miss',sum(a['motionUs']<700000<=b['motionUs'] for a,b in pairs))
    lead={}
    upgrades=[]
    for profile in PROFILES:
        for tag,r in parse((folder/(profile+'.txt')).read_text()):
            if tag=='UPGRADE':
                upgrades.append(r)
            if tag=='POOL':
                lead[profile,r['trial']]=r['leadMs']
    for ms in (450,2600):
        observed=[r for r in groups['moving'] if lead[key(r)]==ms]
        print(ms,'ms lead, ready',sum(r['resident']=='true' for r in observed),'of',len(observed),
              'cue to motion P50',pct(observed,'fromOpenUs',.5))
    print('540p upgrades',len(upgrades),'P50',pct(upgrades,'motionUs',.5),
          'P95',pct(upgrades,'motionUs',.95))
    print('Full run continuity by mode')
    for mode in MODES:
        group=[s for s in summary if s['mode']==mode]
        print(mode,'full passes',sum(s['fullContinuity'] for s in group),
              'drops',sum(s['drops'] for s in group),'stalls',sum(s['stalls'] for s in group),
              'head underruns',sum(s['underruns'] for s in group))


if __name__=='__main__':
    cli=argparse.ArgumentParser()
    cli.add_argument('runs',type=Path,nargs='+')
    for run in cli.parse_args().runs:
        print(run)
        compare(run)
