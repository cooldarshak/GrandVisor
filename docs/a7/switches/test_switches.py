import tempfile
from pathlib import Path
import unittest
import score
import source_probe


class SwitchTests(unittest.TestCase):
    def setUp(self):
        self.row=dict(mode='deadline96',trial=1,frame=852,cam=1,firstUs=235000,motionUs=265000,
            activeAtChoice=0,atMask=0,resident='false',ready=0,firstLegal=864,queued=863,cut=864,
            headDelta=10,headGapUs=33000,gapUs=42000,decoders=1,tracks=1,jumps=0,errors=0,stalls=0,
            drops=0,underruns=0,releases=0,flushes=0)

    def test_fresh(self):
        score.validate(self.row)
        for key,value in dict(queued=864,cut=865,headDelta=0,ready=1,resident='true',
                              activeAtChoice=2,firstUs=265000,firstLegal=960).items():
            with self.subTest(k=key), self.assertRaises(ValueError):
                score.validate({**self.row,key:value})

    def test_incomplete_never_passes(self):
        result=score.summary([('ROW',self.row)],'deadline96')
        self.assertEqual((result['planned'],result['observed'],result['fullContinuity']),(12,1,0))

    def test_continuity(self):
        self.assertTrue(score.clean(self.row))
        for key,value in dict(underruns=-1,headGapUs=100001,gapUs=100001,drops=1,decoders=2,
                              releases=1,tracks=2,flushes=1,jumps=1,stalls=1,errors=1).items():
            self.assertFalse(score.clean({**self.row,key:value}))

    def test_transfer(self):
        transfer=dict(self.row,mode='transfer96',firstByteUs=50000,lastByteUs=60000,usableUs=70000)
        score.validate(transfer)
        with self.assertRaises(ValueError):
            score.validate(dict(transfer,firstByteUs=80000))

    def test_early_wire_join(self):
        row=dict(self.row,mode='prefix96',firstByteUs=30000,usableUs=60000,lastByteUs=-1)
        wire=dict(mode='prefix96',trial=1,cam=1,firstByteUs=30000,usableUs=60000,lastByteUs=333000)
        events=[('ROW',row),('WIRE',wire)]
        score.join_transfers(events)
        self.assertEqual(row['lastByteUs'],333000)
        score.validate(row)
        with self.assertRaises(ValueError):
            score.validate(dict(row,mode='whole96'))
        with self.assertRaises(ValueError):
            score.join_transfers(events+[('WIRE',wire)])
        with self.assertRaises(ValueError):
            score.join_transfers([('ROW',row),('WIRE',dict(wire,cam=2))])

    def test_offers_only_and_redaction(self):
        x=source_probe.inventory([b'HEVC_ARCHIVE_V1 event=HLS_MASTER feed=private formats=480x270/50/10/20/hvc1/-1/-1/0/0/false|480x270/50/20/22/avc1/-1/-1/16384/0/false'])
        self.assertEqual(x['advertisedHevcFeedCounts'],{'480x270':1})
        self.assertEqual(x['trickPlayOffersExcluded'],1)
        self.assertFalse(x['openedHevc'])
        self.assertNotIn('private',str(x))
        x=source_probe.playlist('#EXTM3U\n#EXT-X-PART:DURATION=0.2,INDEPENDENT=YES,URI="private"')
        self.assertEqual(x['independentParts'],1)
        self.assertNotIn('private',str(x))

    def test_protected_rejected(self):
        with tempfile.TemporaryDirectory() as folder:
            source=Path(folder)/'x.mp4'
            source.write_bytes(b'encv')
            with self.assertRaises(ValueError):
                source_probe.inspect_mp4(source)

    def test_lane_join(self):
        def pairs(rows):
            return source_probe.inventory(rows)['laneZeroPairs']
        base=(b'HEVC_ARCHIVE_V1 event=SOURCE_FRAGMENT protected=false timingComplete=true '
              b'atlas=2 epoch=3 group=5 samples=96 syncIndexes=0,24,48,72 baseDts=0 ')
        main=base+b'lane=0 scale=50 ticks=96 syncDtsPtsTicks=0/0,24/24,48/48,72/72'
        other=base+b'lane=1 scale=100 ticks=192 syncDtsPtsTicks=0/0,48/48,96/96,144/144'
        self.assertEqual(pairs([main,other]),{'matchingSyncTicks':1})
        self.assertEqual(pairs([main,other.replace(b'48/48',b'48/47')]),{'differentSyncTicks':1})
        self.assertEqual(pairs([main,other.split(b' syncDts')[0]]),{'sameIndexesAndStartOnly':1})
        self.assertEqual(pairs([main,other.replace(b'0,24,48,72',b'0')]),{'differentShapeOrStart':1})
        self.assertEqual(pairs([main,other,other]),{'ambiguous':1})
        self.assertFalse(pairs([main,b'',other]))
        self.assertFalse(pairs([main,other.replace(b'epoch=3',b'epoch=4')]))
        self.assertFalse(pairs([main,other.replace(b'protected=false',b'protected=true')]))


if __name__=='__main__':
    unittest.main()
