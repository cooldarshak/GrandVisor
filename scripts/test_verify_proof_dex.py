import struct,unittest
from verify_proof_dex import classes
class DexProofTest(unittest.TestCase):
    def test_definitions_not_just_type_references(self):
        raw=bytearray(256)
        def put(offset,value):struct.pack_into("<I",raw,offset,value)
        raw[:8]=b"dex\n035\0"
        put(56,2);put(60,112);put(64,2);put(68,120);put(96,1);put(100,128)
        put(112,192);put(116,210);put(120,0);put(124,1);put(128,0)
        raw[192:199]=b"\x05LAaa;\0";raw[210:217]=b"\x05LBbb;\0"
        self.assertEqual({"LAaa;"},classes(raw))
