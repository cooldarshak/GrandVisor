"""Check real MP4 sample timestamps against the Rust clear AVC ingest path."""
import argparse
from hashlib import sha256
import json
import re
from pathlib import Path
from struct import pack, unpack_from
from subprocess import run
from tempfile import TemporaryDirectory
from a4_avc_sequence import field, pixels


def fixture(path, size, pattern, rate, *, gops=1):
    run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
         f"{pattern}=size={size}:rate={rate}", "-frames:v", str(rate*gops), "-pix_fmt", "yuv420p",
         "-c:v", "libx264", "-profile:v", "main", "-threads", "1",
         "-x264-params", f"keyint={rate}:scenecut=0:bframes=2:b-adapt=0:open-gop=0",
         "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
         "-bsf:v", "h264_metadata=colour_primaries=1:transfer_characteristics=1:matrix_coefficients=1:video_full_range_flag=0",
         "-color_range", "tv", "-video_track_timescale", "1000000", str(path)], check=True)
    packets = json.loads(run(["ffprobe", "-v", "error", "-show_packets", "-of", "json", str(path)],
                             capture_output=True, check=True).stdout)["packets"]
    mp4 = path.read_bytes()
    offset = mp4.index(b"avcC") + 4
    assert mp4[offset+4] & 3 == 3 and mp4[offset+5] & 31 == 1
    offset += 6
    config = []
    for i in range(2):
        length, = unpack_from(">H", mp4, offset)
        offset += 2
        config.append(b"\0\0\0\1" + mp4[offset:offset+length])
        offset += length + 1
    units = []
    for p in packets:
        pos = int(p["pos"])
        end = pos + int(p["size"])
        annex = bytearray()
        while pos < end:
            n, = unpack_from(">I", mp4, pos)
            pos += 4
            annex.extend(b"\0\0\0\1" + mp4[pos:pos+n])
            pos += n
        assert pos == end
        units.append((int(p["pts"]), annex))
    assert units[0][0] == 0 and units != sorted(units)
    assert [i for i, packet in enumerate(packets) if "K" in packet["flags"]] == [g*rate for g in range(gops)]
    raw = run(["ffmpeg", "-v", "error", "-i", str(path), "-f", "rawvideo",
               "-pix_fmt", "yuv420p", "-"], check=True, capture_output=True).stdout
    return config, units, raw


def later_gop_fixture(root):
    """Two local closed GOPs per camera. Camera 2 joins at the second IDR."""
    hashes = []
    for camera, (width, height, pattern) in enumerate(((352, 288, "testsrc2"),
                                                       (320, 180, "smptebars"),
                                                       (640, 360, "testsrc2"))):
        _, samples, raw = fixture(root / f"suffix-{camera}.mp4", f"{width}x{height}", pattern, 25, gops=2)
        size = width * height * 3 // 2
        if len(raw) != 50 * size or len(samples) != 50:
            raise ValueError("Incomplete two-GOP AVC fixture")
        for start in (0, 25):
            pts = [stamp for stamp, _ in samples[start:start+25]]
            if pts[0] != start * 40000 or sorted(pts) != [i * 40000 for i in range(start, start+25)]:
                raise ValueError("Unexpected GOP timing")
        for frame in range(25 if camera == 2 else 0, 50):
            digest = sha256(raw[frame*size:(frame+1)*size]).hexdigest()
            hashes.append(f"{camera} {width} {height} {2000000 + frame*40000} {digest}")
    (root / "suffix.sha256").write_text("\n".join(hashes)+"\n")


def mux_transport(source, output, offset_seconds):
    run(["ffmpeg", "-v", "error", "-y", "-i", str(source), "-c:v", "copy",
         "-mpegts_copyts", "1", "-muxdelay", "0", "-output_ts_offset", offset_seconds,
         "-avoid_negative_ts", "make_non_negative",
         "-f", "mpegts", str(output)], check=True)


def exercise(tool, root, rate):
    expected, hashes = [], []
    stream = bytearray()
    sizes = [(352, 288), (640, 360)]
    for group in range(2):
        wire = bytearray(b"GVAS" + pack(">I", len(sizes)))
        transport_wire = wire.copy() if rate == 50 else None
        for index, (width, height) in enumerate(sizes):
            config, samples, raw = fixture(root/f"extract-{rate}-{group}-{index}.mp4",
                f"{width}x{height}", ("testsrc2", "smptebars")[index], rate)
            if transport_wire is not None:
                source = root / f"extract-{rate}-{group}-{index}.mp4"
                output = root / f"avc-transport-{group}-{index}.ts"
                mux_transport(source, output, str(group + 1))
                packets = json.loads(run(["ffprobe", "-v", "error", "-show_packets", "-show_data",
                    "-of", "json", str(output)], capture_output=True, check=True).stdout)["packets"]
                times = [round(float(packet["pts_time"]) * 1_000_000) for packet in packets]
                assert times[0] == (group + 1) * 1_000_000
                assert [time - times[0] for time in times] == [time for time, _ in samples]
                assert "K" in packets[0]["flags"]
                transport_wire.extend(pack(">III", index, width, height) + field(config[0]) + field(config[1]))
                transport_wire.extend(pack(">I", len(packets)))
                for time, packet in zip(times, packets):
                    rows = (line.split(": ", 1)[1].split("  ", 1)[0]
                            for line in packet["data"].splitlines() if line)
                    access_unit = bytes.fromhex(" ".join(rows))
                    assert len(access_unit) == int(packet["size"])
                    transport_wire.extend(pack(">Q", group * 1_000_000 + time - times[0]) + field(access_unit))
            if group == 0 and rate == 25:
                run(["ffmpeg", "-v", "error", "-y", "-i", str(root/f"extract-{rate}-{group}-{index}.mp4"),
                     "-map", "0:v", "-c", "copy", "-hls_segment_type", "fmp4",
                     "-hls_fmp4_init_filename", f"camera-{index}-init.mp4", "-hls_playlist_type", "vod",
                     "-hls_time", "1", "-f", "hls", str(root/f"camera-{index}.m3u8")], check=True)
                playlist = root/f"camera-{index}.m3u8"
                playlist.write_text(playlist.read_text().replace("#EXTINF:",
                    "#EXT-X-PROGRAM-DATE-TIME:2024-01-01T00:00:00Z\n#EXTINF:"))
                names = [line for line in playlist.read_text().splitlines() if line and not line.startswith("#")]
                assert len(names) == 1
                fragment = (root/f"camera-{index}-init.mp4").read_bytes() + (root/names[0]).read_bytes()
                packets = json.loads(run(["ffprobe", "-v", "error", "-show_entries", "packet=pts_time,flags",
                    "-of", "json", "-"], input=fragment, capture_output=True, check=True).stdout)["packets"]
                pts = [round(float(packet["pts_time"]) * 1_000_000) for packet in packets]
                assert "K" in packets[0]["flags"]
                assert [time - pts[0] for time in pts] == [time for time, _ in samples]
                recovered = run(["ffmpeg", "-v", "error", "-i", "pipe:0", "-fps_mode", "passthrough",
                    "-f", "rawvideo", "-pix_fmt", "yuv420p", "-"], input=fragment,
                    check=True, capture_output=True).stdout
                assert recovered == raw
                print(f"Camera {index}: {len(pts)} HLS pictures verified, presentation origin {pts[0]} us")
            wire.extend(pack(">III", index, width, height) + field(config[0]) + field(config[1]))
            wire.extend(pack(">I", len(samples)))
            size = width*height*3//2
            assert len(samples) == rate and len(raw) == size*rate
            for i, (timestamp, data) in enumerate(samples):
                wire.extend(pack(">Q", group*1000000 + timestamp) + field(data))
                digest = sha256(raw[i*size:(i+1)*size]).hexdigest()
                stamp = group*1000000 + i*1000000//rate
                expected.append((index, width, height, stamp, size, digest))
                hashes.append(f"{index} {width} {height} {stamp} {digest}")
        args = [tool, str(group*len(sizes)*rate), str(group*1000000)]
        result = run(args, input=wire, check=True, capture_output=True).stdout
        if transport_wire is not None:
            transport_result = run(args, input=transport_wire, check=True, capture_output=True).stdout
            assert transport_result == result, "Transport and MP4 inputs packed different AVC access units"
        for invalid in (wire[:-1], wire + b"!", wire[:12] + pack(">I", 10) + wire[16:]):
            failed = run(args, input=invalid, capture_output=True)
            assert failed.returncode == 2 and not failed.stdout
        magic, needed, count, period, frames, end = unpack_from(">4sQIIIQ", result)
        assert (magic, count, period, frames, end) == (
            b"GVQ1", len(sizes) * rate, 1000000 // rate, rate, (group + 1) * 1000000)
        assert needed == sum(w * h * 3 // 2 for w, h in sizes) * rate
        pos = 32
        for _ in range(len(sizes)*rate):
            token, race, camera, w, h, n = unpack_from(">QQIIII", result, pos)
            assert expected[token][:4] == (camera, w, h, race)
            pos += 32
            stream.extend(result[pos:pos+n])
            pos += n
        assert pos == len(result)
        sizes.reverse()
    decoded = pixels(stream)
    pos = 0
    for *_, length, digest in expected:
        assert sha256(decoded[pos:pos+length]).hexdigest() == digest
        pos += length
    assert pos == len(decoded)
    (root / f"extract-{rate}.sha256").write_text("\n".join(hashes)+"\n")
    print(f"{rate} fps: {len(expected)} MP4 pictures and timestamps matched after size change")
    if rate == 50:
        print(f"{len(expected)} original MPEG-TS pictures packed identically across consecutive windows")


def low_priority_parameters(target, groups):
    """Change only the synthetic video parameter NAL priorities, before probing."""
    ts = bytearray(target.read_bytes())
    assert len(ts) % 188 == 0
    for kind in (7, 8):
        marker = bytes([0, 0, 1, 0x60 | kind])
        count = 0
        for start in range(0, len(ts), 188):
            assert ts[start] == 0x47
            # ffmpeg's synthetic single-video TS, default video PID 0x100.
            if (ts[start + 1] & 31, ts[start + 2]) != (1, 0) or not ts[start + 3] & 16:
                continue
            payload = start + 4
            if ts[start + 3] & 32:
                payload += 1 + ts[payload]
            match = ts.find(marker, payload, start + 188)
            if match >= 0:
                ts[match + 3] = 0x20 | kind
                count += 1
        assert count == groups, (kind, count)
    target.write_bytes(ts)


def verify_priority_sequence(root, tool):
    """Decode both 100-picture phase packets with one decoder, without scaling."""
    cases = [(root / f"transport-{h}-nri1.ts", w, h, 100, 2_000_000)
             for w, h in ((1920, 1080), (960, 540))]
    verify_clock_sequence(cases, tool, low_priority=True)


def verify_fractional_transport(root, tool):
    cases = []
    for name, rate, count, duration in [
            ("30", "30", 60, 2_000_000), ("2997", "30000/1001", 60, 2_002_000),
            ("60", "60", 120, 2_000_000), ("23976", "24000/1001", 48, 2_002_000),
            ("5994", "60000/1001", 120, 2_002_000)]:
        target = root / f"clock-{name}.ts"
        run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
             f"testsrc2=size=640x360:rate={rate}", "-frames:v", str(count),
             "-c:v", "libx264", "-profile:v", "high", "-preset", "veryfast", "-threads", "2",
             "-x264-params", f"keyint={count}:scenecut=0:bframes=2:b-adapt=0:open-gop=0",
             "-bsf:v", "h264_metadata=colour_primaries=1:transfer_characteristics=1:matrix_coefficients=1:video_full_range_flag=0",
             "-muxdelay", "0", "-output_ts_offset", "1.0", "-f", "mpegts", str(target)], check=True)
        cases.append((target, 640, 360, count, duration))
    verify_clock_sequence(cases, tool)


def verify_clock_sequence(cases, tool, low_priority=False):
    stream = bytearray()
    checks = []
    base = 500
    for camera, (target, width, height, count, duration) in enumerate(cases):
        packets = json.loads(run(["ffprobe", "-v", "error", "-show_packets", "-show_data",
            "-read_intervals", f"%+#{count}", "-of", "json", str(target)],
            capture_output=True, check=True).stdout)["packets"]
        assert len(packets) == count
        units = []
        for packet in packets:
            rows = (line.split(": ", 1)[1].split("  ", 1)[0]
                    for line in packet["data"].splitlines() if line)
            unit = bytes.fromhex(" ".join(rows))
            assert len(unit) == int(packet["size"])
            units.append((int(packet["pts"]) * 1_000_000 // 90_000, unit))
        start = units[0][0]
        end = start + duration
        wire = bytearray(b"GVAP" + pack(">IQIII", 1, end, camera, width, height))
        nals = re.split(b"\x00\x00+\x01", units[0][1])
        repeated_parameters = bytearray()
        for header in (0x27, 0x28):
            parameter, = [nal for nal in nals if nal and nal[0] & 31 == header & 31]
            assert not low_priority or parameter[0] == header
            wire.extend(field(b"\x00\x00\x01" + parameter))
            repeated_parameters.extend(b"\x00\x00\x01" + bytes([0x40 | (header & 31)]) + parameter[1:])
        wire.extend(pack(">I", len(units)))
        for index, (stamp, unit) in enumerate(units):
            if low_priority and index == 58:
                unit = repeated_parameters + unit
            if low_priority and index == 59:
                unit = unit + repeated_parameters + b"\x00\x00"
            wire.extend(pack(">Q", stamp) + field(unit))
        budget = width * height * 3 // 2 * len(units)
        result = run([tool, str(base), str(start), str(budget)], input=wire,
                     check=True, capture_output=True).stdout
        assert unpack_from(">4sQIIIQ", result) == (b"GVP1", budget, count, (duration + count//2)//count, count, end)
        pos = 32
        for stamp, _ in units:
            token, race, lane, w, h, size = unpack_from(">QQIIII", result, pos)
            assert (token, race, lane, w, h) == (base + ((stamp-start)*count + duration//2)//duration, stamp, camera, width, height)
            pos += 32
            stream.extend(result[pos:pos+size])
            pos += size
        assert pos == len(result)
        base += count
        reference = run(["ffmpeg", "-v", "error", "-xerror", "-i", str(target),
                         "-frames:v", str(count), "-pix_fmt", "yuv420p", "-f", "hash", "-"],
                        check=True, capture_output=True).stdout.decode().strip()
        checks.append((budget, reference))
    decoded = memoryview(pixels(stream))
    for size, reference in checks:
        assert len(decoded) >= size and "SHA256=" + sha256(decoded[:size]).hexdigest() == reference
        decoded = decoded[size:]
    assert not decoded
    print("Verified AVC pixels and timestamps in a single stream", [case[0].name for case in cases])


def full_size_transport(root):
    """Synthetic Main Profile inputs, matching the observed resolutions and rate.
    The packetization and pictures are independent of the provider stream.
    """
    for width, height, level, bounded, suffix in (
            (1920, 1080, "4.2", False, ""), (960, 540, "3.1", True, ""),
            (1920, 1080, "4.2", False, "-untagged"), (960, 540, "3.1", True, "-untagged"),
            (1920, 1080, "4.2", False, "-nri1"), (960, 540, "3.1", True, "-nri1"),
            (960, 540, "3.1", True, "-matrix")):
        low_priority = suffix == "-nri1"
        gop = 100 if low_priority else 50
        untagged = low_priority or suffix == "-untagged"
        target = root / f"transport-{height}{suffix}.ts"
        # Verify the actual SPS. ffmpeg defaults vary across hosted runners.
        primaries = 1 if not suffix else 2
        matrix = 2 if untagged else 1
        colour = ["-bsf:v", f"h264_metadata=colour_primaries={primaries}:transfer_characteristics={primaries}"
                  f":matrix_coefficients={matrix}:video_full_range_flag=0"] if not untagged else []
        run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
             f"testsrc2=size={width}x{height}:rate=50", "-frames:v", "300", "-pix_fmt", "yuv420p",
             "-c:v", "libx264", "-preset", "veryfast", "-crf", "30", "-threads", "2",
             "-profile:v", "main", "-level:v", level, *colour,
             "-x264-params", f"keyint={gop}:scenecut=0:bframes={2 if low_priority else 1}:b-adapt=0:ref=2:slices=4:open-gop=0",
             "-omit_video_pes_length", "0" if bounded else "1", "-muxdelay", "0",
             "-output_ts_offset", "1.038" if bounded else "1.0", "-f", "mpegts", str(target)], check=True)
        if low_priority:
            low_priority_parameters(target, 300 // gop)
            run(["ffmpeg", "-v", "error", "-xerror", "-i", str(target), "-f", "null", "-"], check=True)
        probe = json.loads(run(["ffprobe", "-v", "error", "-select_streams", "v:0",
                                "-show_entries", "packet=pts_time,flags:stream=profile,width,height,color_space,color_transfer,color_primaries",
                                "-of", "json", str(target)], capture_output=True, check=True).stdout)
        stream = probe["streams"][0]
        assert (stream["profile"], stream["width"], stream["height"]) == ("Main", width, height)
        for key in ("color_space", "color_transfer", "color_primaries"):
            code = matrix if key == "color_space" else primaries
            assert stream.get(key, "unknown") == ("bt709" if code == 1 else "unknown"), (target, stream)
        packets = probe["packets"]
        pts = [round(float(packet["pts_time"]) * 1_000_000) for packet in packets]
        assert pts != sorted(pts) and sorted(pts) == [pts[0] + i * 20_000 for i in range(300)]
        assert [i for i, packet in enumerate(packets) if "K" in packet["flags"]] == list(range(0, 300, gop))
        target.with_suffix(".pts").write_text("".join(f"{stamp}\n" for stamp in pts))


def phased_transport_playlists(root):
    """Fixed renditions and original source clocks, 7 ms apart."""
    for camera in range(2):
        phase_ms = camera * 7
        playlist = [
            "#EXTM3U", "#EXT-X-TARGETDURATION:1",
            f"#EXT-X-PROGRAM-DATE-TIME:2024-01-01T00:00:00.{phase_ms:03d}Z",
        ]
        source = root / f"extract-50-0-{camera}.mp4"
        for group in range(3):
            name = f"phase-{group}-{camera}.ts"
            output = root / name
            mux_transport(source, output, f"{group + 1}.{phase_ms:03d}")
            result = run(["ffprobe", "-v", "error", "-show_entries", "packet=pts_time,flags",
                          "-of", "json", str(output)], capture_output=True, check=True)
            packets = json.loads(result.stdout)["packets"]
            pts = [round(float(packet["pts_time"]) * 1_000_000) for packet in packets]
            start = (group + 1) * 1_000_000 + phase_ms * 1000
            assert pts[0] == start and pts != sorted(pts)
            assert sorted(pts) == [start + frame * 20_000 for frame in range(50)]
            assert [idx for idx, packet in enumerate(packets) if "K" in packet["flags"]] == [0]
            playlist.extend(["#EXTINF:1.0,", name])
        playlist.append("#EXT-X-ENDLIST")
        (root / f"phase-{camera}.m3u8").write_text("\n".join(playlist) + "\n")
        # A transport parent can contain several independent GOPs. Preserve
        # original PTS across adjacent six-second parents at 50 Hz.
        playlist[1] = "#EXT-X-TARGETDURATION:6"
        del playlist[3:]
        for group in range(2):
            name = f"long-phase-{group}-{camera}.ts"
            start = 1 + 6 * group
            run(["ffmpeg", "-v", "error", "-y", "-stream_loop", "5", "-i", str(source),
                 "-c:v", "copy", "-mpegts_copyts", "1", "-muxdelay", "0", "-output_ts_offset",
                 f"{start}.{phase_ms:03d}", "-f", "mpegts", str(root / name)], check=True)
            data = run(["ffprobe", "-v", "error", "-show_entries", "packet=pts_time,flags",
                        "-of", "json", str(root / name)], capture_output=True, check=True)
            packets = json.loads(data.stdout)["packets"]
            assert [i for i, packet in enumerate(packets) if "K" in packet["flags"]] == list(range(0, 300, 50))
            assert sorted(round(float(packet["pts_time"]) * 1_000_000) for packet in packets) == [
                start * 1_000_000 + phase_ms * 1000 + i * 20_000 for i in range(300)]
            playlist.extend(["#EXTINF:6.0,", name])
        playlist.append("#EXT-X-ENDLIST")
        (root / f"long-phase-{camera}.m3u8").write_text("\n".join(playlist) + "\n")
    print("Verified four six-second phased transport parents, 1,200 pictures")
    print("Verified six phased AVC groups with independent 50 fps transport clocks")


def switching_playlists(root):
    """Two independent camera masters. Each offers both sizes across three real intervals."""
    for camera, pattern in enumerate(("testsrc2", "smptebars")):
        master = ["#EXTM3U", "#EXT-X-VERSION:7"]
        for w,h in ((320,180),(640,360)):
            name = f"switch-{camera}-{h}"
            playlist = root / f"{name}.m3u8"
            init = root / f"{name}-init.mp4"
            run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
                 f"{pattern}=size={w}x{h}:rate=25", "-frames:v", "75", "-pix_fmt", "yuv420p",
                 "-c:v", "libx264", "-profile:v", "main", "-threads", "1",
                 "-x264-params", "keyint=25:scenecut=0:bframes=2:b-adapt=0:open-gop=0",
                 "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709",
                 "-bsf:v", "h264_metadata=colour_primaries=1:transfer_characteristics=1:matrix_coefficients=1:video_full_range_flag=0",
                 "-color_range", "tv", "-hls_segment_type", "fmp4", "-hls_time", "1",
                 "-hls_fmp4_init_filename", init.name, "-hls_playlist_type", "vod",
                 "-f", "hls", str(playlist)], check=True)
            text = playlist.read_text()
            names = [line for line in text.splitlines() if line and not line.startswith("#")]
            if len(names) != 3:
                raise ValueError("Missing AVC segment")
            playlist.write_text(text.replace("#EXTINF:", "#EXT-X-PROGRAM-DATE-TIME:2024-01-01T00:00:00Z\n#EXTINF:", 1))
            header = init.read_bytes()
            config = header.index(b"avcC") + 5
            codec = header[config:config+3].hex()
            peak = 0
            for segment, filename in enumerate(names):
                body = (root / filename).read_bytes()
                peak = max(peak, len(body)*8)
                result = run(["ffprobe","-v","error","-show_entries","packet=pts_time,flags",
                              "-of","json","-"], input=header+body, capture_output=True, check=True)
                packets = json.loads(result.stdout)["packets"]
                times = sorted(round(float(p["pts_time"])*1000000) for p in packets)
                if "K" not in packets[0]["flags"] or times != [segment*1000000+80000+i*40000 for i in range(25)]:
                    raise ValueError("Unaligned or non-independent AVC fragment")
            master.extend([f'#EXT-X-STREAM-INF:BANDWIDTH={peak},RESOLUTION={w}x{h},FRAME-RATE=25,CODECS="avc1.{codec}"',
                           playlist.name])
        (root / f"switch-{camera}.m3u8").write_text("\n".join(master)+"\n")
    print("Verified 300 timestamped AVC samples across 12 switch fragments")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--android-assets", type=Path)
    with TemporaryDirectory() as directory:
        folder = Path(directory)
        assets = parser.parse_args().android_assets or folder
        assets.mkdir(exist_ok=True, parents=True)
        tool = folder/"extract"
        run(["rustc", "--edition=2021", "-O", Path(__file__).with_name("a4_avc_sequence.rs"),
             "-o", tool], check=True)
        switching_playlists(assets)
        later_gop_fixture(assets)
        for fps in (25, 50):
            exercise(tool, assets, fps)
        phased_transport_playlists(assets)
        full_size_transport(assets)
        verify_priority_sequence(assets, tool)
        verify_fractional_transport(assets, tool)
