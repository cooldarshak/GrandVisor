"""Verify every distinct access-unit sequence with a real HEVC decode.
All queue-policy trials share a small dictionary of byte-checked inputs.
"""
if not __debug__:
    raise RuntimeError("Verification requires Python assertions. Run without -O or PYTHONOPTIMIZE.")

import csv
import hashlib
import struct
from collections import Counter

import av
import numpy as np


def frame_hash(frame):
    return hashlib.sha256(frame.to_ndarray().tobytes()).digest()


def reference(name):
    with av.open(name + ".mp4") as src:
        stream = src.streams.video[0]
        times = [int(packet.pts * stream.time_base * 50) for packet in src.demux(stream) if packet.size]
    order = [t - min(times) for t in times]
    assert sorted(order) == list(range(96))
    expected, programme = [], []
    with av.open(name + ".mp4") as src:
        for frame in src.decode(video=0):
            expected.append(frame_hash(frame))
            # Compare the full moving programme, including chroma, independently.
            h = hashlib.sha256()
            for plane in frame.planes:
                scale = frame.width // plane.width
                data = np.frombuffer(plane, dtype=np.uint8).reshape(-1, plane.line_size)
                h.update(data[:128 // scale, :256 // scale].tobytes())
            programme.append(h.digest())
    assert len(expected) == 96
    return order, expected, programme


def verify_sequence(ids, units, order, expected):
    codec = av.CodecContext.create("hevc", "r")
    codec.thread_count = 1
    codec.open()
    decoded = set()

    def check(frame):
        # Unique dictionary ID instead of time. An old, hidden and replacement
        # output can share a presentation slot but must never trade identities.
        tile_set, index = divmod(frame.pts, 96)
        assert frame.pts not in decoded
        decoded.add(frame.pts)
        assert frame_hash(frame) == expected[tile_set][order[index]], (ids, frame.pts)

    for index, item in enumerate(ids):
        packet = av.Packet(units[item])
        packet.pts = item
        packet.dts = index
        for frame in codec.decode(packet):
            check(frame)
    for frame in codec.decode(None):
        check(frame)
    assert decoded == set(ids)
    return len(decoded)


def main():
    order, old, primary = reference("old")
    order2, new, primary2 = reference("new")
    assert order == order2 and primary == primary2
    assert len(set(primary)) > 1 and all(a != b for a, b in zip(old, new))
    with open("units.bin", "rb") as src:
        units = [src.read(struct.unpack(">I", src.read(4))[0]) for _ in range(192)]
        assert not src.read()
    counts = Counter()
    unique = set()
    with open("queue.csv", newline="") as table:
        for row in csv.DictReader(table):
            counts[row["outcome"]] += 1
            if row["outcome"] != "decoded":
                continue
            sent, proposed, reveal = (int(row[k]) for k in ("sent", "proposed", "reveal"))
            ids = tuple(map(int, row["units"].split()))
            assert ids[:sent] == tuple(range(sent))
            assert all(i >= 96 for i in ids[sent:])
            assert proposed <= reveal <= sent
            counts["offered"] += proposed < sent
            if reveal < sent:
                counts["replaced"] += 1
                counts[f"API{row['api']}"] += 1
                counts["ticks_saved"] += sent - reveal
            for tick in range(96):
                assert order.index(tick) + (96 if tick >= reveal else 0) in ids
            if ids not in unique:
                counts["pictures"] += verify_sequence(ids, units, order, (old, new))
                unique.add(ids)
    assert counts["API33"] and counts["API34"] and counts["declined"]
    assert counts["offered"] > counts["replaced"]
    assert counts["flushed"] == counts["released"] == 2
    print("Unique decoded sequences", len(unique), dict(counts))


if __name__ == "__main__":
    main()
