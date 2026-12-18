"""Bounded lossless evidence decoding; raw and compressed digests are distinct."""
import contextlib
import gzip
import io
import hashlib
import json
import re
import tempfile
from pathlib import Path

TRACE_MAX = 1024**3
TRACE_GZIP_MAX = TRACE_MAX + 2*1024**2
LOG_MAX = 6*1024**2
LOG_GZIP_MAX = LOG_MAX + 64*1024
CHUNK = 64*1024

def checked_digest(stream, limit, output=None):
    sha = hashlib.sha256()
    size = 0
    while True:
        block = stream.read(CHUNK)
        if not block:
            break
        size += len(block)
        if size > limit:
            raise ValueError("diagnostic stream exceeds declared bound")
        sha.update(block)
        if output is not None:
            output.write(block)
    if not size:
        raise ValueError("empty diagnostic stream")
    return {"bytes": size, "sha256": sha.hexdigest()}

def expected(bytes_, sha, limit):
    if not isinstance(bytes_, int) or not 0 < bytes_ <= limit or not re.fullmatch(r"[0-9a-f]{64}", sha or ""):
        raise ValueError("invalid archive integrity metadata")
    return {"bytes": bytes_, "sha256": sha}

def verify_gzip(path, raw, compressed, output=None):
    with path.open("rb") as stream:
        if checked_digest(stream, compressed["bytes"]) != compressed:
            raise ValueError("compressed size or SHA-256 mismatch")
    try:
        with gzip.open(path, "rb") as stream:
            if checked_digest(stream, raw["bytes"], output) != raw:
                raise ValueError("decompressed size or SHA-256 mismatch")
    except (OSError, EOFError) as exc:
        raise ValueError("invalid or truncated gzip") from exc

@contextlib.contextmanager
def verified_trace(path, row):
    path = Path(path)
    raw = expected(int(row["bytes"]), row["sha256"], TRACE_MAX)
    if path.name.endswith(".gz"):
        if row.get("compression") != "gzip":
            raise ValueError("missing gzip provenance")
        compressed = expected(int(row["compressedBytes"]), row["compressedSha256"], TRACE_GZIP_MAX)
        # Trace processor expects a raw file. Temporary output is bounded by
        # the original declared raw size and removed on every exit.
        with tempfile.TemporaryDirectory(prefix="pitwall-trace-") as td:
            decoded = Path(td)/"trace.pftrace"
            with decoded.open("wb") as out:
                verify_gzip(path, raw, compressed, out)
            yield decoded
    else:
        if row.get("compression") not in (None, "none"):
            raise ValueError("wrong archive encoding")
        with path.open("rb") as stream:
            if checked_digest(stream, raw["bytes"]) != raw:
                raise ValueError("trace bytes or hash mismatch")
        yield path

def verify_log_archive(path, manifest):
    path = Path(path)
    if manifest.get("schema") != 1 or manifest.get("compression") != "gzip" or manifest.get("file") != path.name:
        raise ValueError("wrong compressed log manifest")
    raw = expected(manifest["raw"]["bytes"], manifest["raw"]["sha256"], LOG_MAX)
    compressed = expected(manifest["compressed"]["bytes"], manifest["compressed"]["sha256"], LOG_GZIP_MAX)
    verify_gzip(path, raw, compressed)

def open_log(path, errors="strict"):
    path = Path(path)
    if path.name.endswith(".gz"):
        sidecar = path.with_name(path.name + ".integrity.json")
        if sidecar.is_file():
            verify_log_archive(path, json.loads(sidecar.read_text(encoding="utf-8")))
        # Even without a sidecar, bound decompression to one sealed segment.
        # No sidecar means original full-file provenance is unavailable.
        with gzip.open(path, "rb") as stream:
            data=stream.read(LOG_MAX+1)
        if len(data)>LOG_MAX:
            raise ValueError("gzip log exceeds segment bound")
        return io.TextIOWrapper(io.BytesIO(data), encoding="utf-8", errors=errors)
    return path.open(encoding="utf-8", errors=errors)
