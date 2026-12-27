"""Pair transfer and presentation observations without excluding late choices."""
import argparse
from pathlib import Path
from compare import load, pct
from score import DELIVERY, clean


def compare(folder):
    rows=load(folder/'requests.csv')
    summary=load(folder/'summary.csv')
    modes=DELIVERY if any(s['mode']=='tight96' for s in summary) else DELIVERY[:2]
    if len(summary)!=3*len(modes) or any(s['complete']!=1 for s in summary):
        raise ValueError('Incomplete test. Use per-profile scores and report missing trials.')
    by_arm={}
    for arm in modes:
        picked={(r['profile'],r['trial']):r for r in rows if r['mode']==arm}
        if len(picked)!=36:
            raise ValueError('Missing selections')
        by_arm[arm]=picked
        for phase in [None,81,41,66,65,64]:
            targets=[81,66,41,64,65,66]*2
            cases=[r for r in picked.values() if phase is None or targets[r['trial']-1]==phase]
            fast=[r for r in cases if r['motionUs']<700000]
            print(arm,'lead',20*(96-phase) if phase else 'ALL','ms, under 700',len(fast),'of',len(cases),
                  'clean',sum(map(clean,fast)),'before last byte',sum(r['motionUs']<r['lastByteUs'] for r in cases),
                  'motion P50',pct(cases,'motionUs',.5),'P95',pct(cases,'motionUs',.95))
        for field in ['firstByteUs','usableUs','lastByteUs']:
            print(arm,field,'median',pct(list(picked.values()),field,.5))
        if 'decisionUs' in cases[0]:
            seen=[r for r in picked.values() if r['decisionUs']>0]
            print('first entry decision observations',len(seen),'ready in time',
                  sum(r['usableUs']<=r['decisionUs'] for r in seen),
                  'caught entry',sum(r['firstLegal']==r['cut'] for r in picked.values()),
                  'under pressure',sum(r['pressure']=='true' for r in seen),
                  'median lead',pct(seen,'leadUs',.5))
    pairs=[(a,by_arm['prefix96'][k]) for k,a in by_arm['whole96'].items()]
    if any(a['cam']!=b['cam'] for a,b in pairs):
        raise ValueError('Camera mismatch')
    print('Identical actual phases',sum(a['phase']==b['phase'] for a,b in pairs),
          'out of',len(pairs))
    print('Total completed cells passing all continuity checks',sum(s['fullContinuity'] for s in summary))


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('folder',type=Path)
    compare(p.parse_args().folder)
