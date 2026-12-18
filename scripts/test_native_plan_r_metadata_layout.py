"""Guard the lint-sensitive optional timing tail of the native metadata reader."""
from pathlib import Path
import unittest

SOURCE = (Path(__file__).resolve().parents[1] /
          "app/src/main/java/app/grandvisor/NativePlanRMediaSource.kt")


class NativePlanRMetadataLayoutTest(unittest.TestCase):
    def test_optional_timing_block_and_unconditional_header_publication(self):
        lines = SOURCE.read_text().splitlines()
        start = next(i for i, line in enumerate(lines)
                     if line.strip() == "if(input.available()==16){")
        block = lines[start:start+9]
        self.assertEqual([line.strip() for line in block], [
            "if(input.available()==16){",
            "val headersWait=input.readLong()",
            "val admission=input.readLong()",
            'if(headersWait<0 || admission<0)throw IOException("Invalid native media timing")',
            "onNativeOpenTiming?.invoke(admission,headersWait)",
            "}",
            'if(input.available()!=0)throw IOException("Native media trailing metadata")',
            "headers=h",
            "size",
        ])
        base = len(block[0]) - len(block[0].lstrip())
        self.assertEqual([len(line)-len(line.lstrip()) for line in block],
                         [base, base+4, base+4, base+4, base+4, base, base, base, base])
        reader_start = next(line for line in lines
                            if "DataInputStream(ByteArrayInputStream(metadata)).use" in line)
        self.assertEqual(base, len(reader_start)-len(reader_start.lstrip())+4)
