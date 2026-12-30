"""Synthetic, immutable, credential-free TLS fixture for R-10 transport experiments."""
import asyncio
import hashlib
import re
import os
from pathlib import Path

SIZE = 4 * 1024 * 1024
PAYLOAD = (bytes(range(251)) * (SIZE // 251 + 1))[:SIZE]
SHA = hashlib.sha256(PAYLOAD).hexdigest()
ETAG = ('"' + SHA + '"').encode()
CHUNK = 64 * 1024
shared = asyncio.Lock()


if os.environ.get("A31_STALL_FIXTURE"):
    # Only the isolated Hypercorn 0.17.3 loopback process. Its H3 handler
    # ignores STOP_SENDING and otherwise attempts a 500 on a reset QUIC
    # stream, aborting the entire UDP server and unrelated selected reads.
    from aioquic.quic.events import StopSendingReceived
    from hypercorn.protocol import quic
    from hypercorn.protocol.events import StreamClosed

    class StallAwareH3(quic.H3Protocol):
        async def handle(self, event):
            if isinstance(event, StopSendingReceived):
                stream = self.streams.get(event.stream_id)
                if stream is not None and stream.scope["path"].startswith("/fixture/hold/"):
                    await stream.handle(StreamClosed(stream_id=event.stream_id))
            await super().handle(event)

    quic.H3Protocol = StallAwareH3


async def app(scope, receive, send):
    if scope["type"] == "lifespan":
        while True:
            event = await receive()
            if event["type"] == "lifespan.startup":
                await send({"type": "lifespan.startup.complete"})
            elif event["type"] == "lifespan.shutdown":
                await send({"type": "lifespan.shutdown.complete"})
                return
    if scope["type"] != "http":
        return
    path = scope["path"]
    async def simple(status, data=b""):
        await send({"type": "http.response.start", "status": status,
                    "headers": [(b"content-length", str(len(data)).encode())]})
        await send({"type": "http.response.body", "body": data})
    if scope["method"] != "GET":
        return await simple(405)
    if path == "/health":
        return await simple(200, b"ok")
    # Isolated loopback probe only. Keep the transport fixture inert unless
    # the harness has provided a private rendezvous directory.
    stall = re.fullmatch(r"/fixture/hold/(headers|body)-([123])", path)
    signal = os.environ.get("A31_STALL_FIXTURE")
    if stall and signal:
        body = stall[1] == "body"
        if body:
            await send({"type": "http.response.start", "status": 200,
                        "headers": [(b"content-length", b"2")]})
            await send({"type": "http.response.body", "body": b"x", "more_body": True})
        marker = Path(signal) / (stall[1] + "-" + stall[2])
        marker.write_text(scope["http_version"], encoding="ascii")
        # No additional bytes until the test has observed cancellation.
        for _ in range(400):
            if marker.with_suffix(".done").is_file():
                if scope["http_version"] == "3":
                    # The marker and the actual QUIC reset travel separately.
                    # Do not attempt to write another byte on a reset stream.
                    while (await asyncio.wait_for(receive(), timeout=2))["type"] != "http.disconnect":
                        pass
                    return
                break
            await asyncio.sleep(.02)
        if not body:
            return await simple(200, b"ok")
        return await send({"type": "http.response.body", "body": b"y"})
    if path not in ("/fixture/shared", "/fixture/per-stream"):
        return await simple(404)
    headers = dict(scope["headers"])
    if headers.get(b"if-match", ETAG) != ETAG:
        return await simple(412)
    start, end, status = 0, SIZE - 1, 200
    extra = []
    if b"range" in headers:
        match = re.fullmatch(rb"bytes=(\d+)-(\d+)", headers[b"range"])
        if not match or headers.get(b"if-match") != ETAG:
            return await simple(416)
        start, end = map(int, match.groups())
        if not 0 <= start <= end < SIZE:
            return await simple(416)
        status = 206
        extra = [(b"content-range", f"bytes {start}-{end}/{SIZE}".encode())]
    await asyncio.sleep(0.03)
    await send({"type": "http.response.start", "status": status,
                "headers": [(b"content-length", str(end-start+1).encode()),
                            (b"etag", ETAG), (b"accept-ranges", b"bytes"),
                            (b"cache-control", b"no-store"),
                            (b"x-pitwall-fixture-http", scope["http_version"].encode())] + extra})
    for at in range(start, end + 1, CHUNK):
        stop = min(end + 1, at + CHUNK)
        event = {"type": "http.response.body", "body": PAYLOAD[at:stop],
                 "more_body": stop <= end}
        if path.endswith("/shared"):
            async with shared:
                await asyncio.sleep(0.002)
                await send(event)
        else:
            await asyncio.sleep(0.002)
            await send(event)
