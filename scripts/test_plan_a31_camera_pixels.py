import unittest
from plan_a26_adaptive_hevc_probe import check_slots, verify_motion


class CameraIdentity(unittest.TestCase):
    def test_every_retained_tile_advances_at_add_shrink_and_rapid_replacement(self):
        counts = [3,3,4,4,4,4,4,4,3,3]
        layout = {4,5}
        frames = bytes(i+10*j for i in range(10) for j in range(4))
        def check(raw):
            return verify_motion(raw,1,1,4,counts,layout)
        result = check(frames)
        self.assertEqual(2,result["replaced"])
        self.assertEqual(12,result["retainedAtCuts"])
        self.assertEqual(1,result["added"])
        self.assertEqual(1,result["removed"])
        for i in range(1,len(counts)):
            for slot in range(min(counts[i-1],counts[i])):
                stuck = bytearray(frames)
                stuck[i*4+slot] = stuck[(i-1)*4+slot]
                with self.assertRaisesRegex(ValueError,"Frozen fixture"):
                    check(stuck)
        with self.assertRaises(ValueError):
            check(frames[:-1])

    def test_same_slot_cannot_keep_the_previous_camera(self):
        refs=(bytes(range(50)),bytes(range(50,100)))
        old=bytes([0,50,0,50])
        new=bytes([0,50,0,0])
        self.assertEqual(4,check_slots(new,1,1,4,refs,[4],{0}))
        with self.assertRaisesRegex(ValueError,"slot 3"):
            check_slots(old,1,1,4,refs,[4],{0})

    def test_every_row_after_splice_and_shrink(self):
        a, b = bytes(range(100)), bytes(range(100,200))
        frames = bytes([0,0,1,0,2,102,3,103,4,0,5,0])
        def verify(data,refs=(a,b)):
            return check_slots(data,1,2,2,refs,[1,2,1])
        self.assertEqual(4,verify(frames))
        for offset, wrong in ((5,2),(7,101),(8,104),(10,0)):
            with self.assertRaisesRegex(ValueError,"Incorrect camera"):
                verify(frames[:offset]+bytes([wrong])+frames[offset+1:])
        with self.assertRaises(ValueError):
            verify(frames[:-1])
        with self.assertRaises(ValueError):
            verify(frames,(a,a))
