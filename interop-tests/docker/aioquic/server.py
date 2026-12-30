"""
Minimal HTTP/3 reference server for the `interop-http3` group (aioquic 1.10.0).

The aioquic project ships an ASGI-style example server; this script keeps the
same verified primitives (`QuicConnectionProtocol` + `serve()` +
`H3Connection` — aioquic 1.10.0 source) but routes a small fixed set of
interop endpoints:

  GET  /          -> 200 "aioquic h3 interop"
  GET  /probe     -> 200 "probe ok" + response header X-Echo-Probe echoing the
                     request's X-Interop-Probe header (QPACK round trip: the
                     lego client encodes a new-name header, aioquic decodes it,
                     echoes it, and the lego client decodes the response)
  POST /echo-body -> 200 + the request body verbatim (DATA frame round trip)

`--probe` runs an HTTP/3 CLIENT (insecure TLS) against the server and exits 0
once a 200 arrives — the container healthcheck.
"""

import argparse
import asyncio
import functools
import ssl
import sys

from aioquic.asyncio import QuicConnectionProtocol, serve
from aioquic.asyncio.client import connect
from aioquic.h3.connection import H3_ALPN, H3Connection
from aioquic.h3.events import DataReceived, HeadersReceived, H3Event
from aioquic.quic.configuration import QuicConfiguration
from aioquic.quic.logger import QuicFileLogger
from aioquic.quic.events import ProtocolNegotiated, QuicEvent

HOST = "0.0.0.0"
PORT = 8443
CERT = "/certs/localhost.crt"
KEY = "/certs/localhost.key"


def _headers_of(event: HeadersReceived) -> dict:
    return {name.decode(): value.decode() for name, value in event.headers}


class EchoProtocol(QuicConnectionProtocol):
    """One QUIC connection; the H3 layer drives request routing."""

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self._http = None
        self._requests = {}
        self._bodies = {}

    def quic_event_received(self, event: QuicEvent) -> None:
        if isinstance(event, ProtocolNegotiated):
            if event.alpn_protocol in H3_ALPN:
                self._http = H3Connection(self.quic_connection)

        if self._http is not None:
            for http_event in self._http.handle_event(event):
                self.http_event_received(http_event)

    def http_event_received(self, event: H3Event) -> None:
        if isinstance(event, HeadersReceived) and not event.is_trailers:
            headers = _headers_of(event)
            self._requests[event.stream_id] = headers
            self._respond(
                event.stream_id,
                headers,
                self._bodies.get(event.stream_id, b""),
                event.stream_ended,
            )
        elif isinstance(event, DataReceived):
            self._bodies[event.stream_id] = (
                self._bodies.get(event.stream_id, b"") + event.data
            )
            headers = self._requests.get(event.stream_id)
            if headers is not None and event.stream_ended:
                self._respond(
                    event.stream_id,
                    headers,
                    self._bodies.pop(event.stream_id, b""),
                    True,
                )

    def _respond(self, stream_id: int, headers: dict, body: bytes, ended: bool) -> None:
        if not ended or self._http is None:
            return
        method = headers.get(":method", "GET")
        path = headers.get(":path", "/")
        if method == "POST" and path == "/echo-body":
            self._http.send_headers(
                stream_id=stream_id,
                headers=[
                    (b":status", b"200"),
                    (b"content-type", b"application/octet-stream"),
                ],
                end_stream=False,
            )
            self._http.send_data(stream_id=stream_id, data=body, end_stream=True)
        elif path == "/probe":
            self._http.send_headers(
                stream_id=stream_id,
                headers=[
                    (b":status", b"200"),
                    (b"content-type", b"text/plain"),
                    (b"x-echo-probe", headers.get("x-interop-probe", "").encode()),
                    # x-frame-options: deny is static index 97 in the RFC 9204
                    # table (the indices >= 55 that the lego draft-era table
                    # used to get wrong) — pins the high-index decode in both
                    # directions through the round trip.
                    (b"x-frame-options", b"deny"),
                    (b"x-echo-frame-options", headers.get("x-frame-options", "").encode()),
                ],
                end_stream=False,
            )
            self._http.send_data(stream_id=stream_id, data=b"probe ok", end_stream=True)
        elif path == "/":
            self._http.send_headers(
                stream_id=stream_id,
                headers=[(b":status", b"200"), (b"content-type", b"text/plain")],
                end_stream=False,
            )
            self._http.send_data(
                stream_id=stream_id, data=b"aioquic h3 interop", end_stream=True
            )
        else:
            self._http.send_headers(
                stream_id=stream_id,
                headers=[(b":status", b"404"), (b"content-type", b"text/plain")],
                end_stream=True,
            )


class ProbeProtocol(QuicConnectionProtocol):
    """The healthcheck client: GET /, report the status, resolve the future."""

    def __init__(self, *args, done=None, **kwargs):
        super().__init__(*args, **kwargs)
        self._http = None
        self._done = done
        self._sent = False

    def quic_event_received(self, event: QuicEvent) -> None:
        if isinstance(event, ProtocolNegotiated) and self._http is None:
            if event.alpn_protocol in H3_ALPN:
                self._http = H3Connection(self.quic_connection)
                stream_id = self.quic_connection.get_next_available_stream_id()
                self._http.send_headers(
                    stream_id=stream_id,
                    headers=[
                        (b":method", b"GET"),
                        (b":path", b"/"),
                        (b":authority", b"localhost"),
                    ],
                    end_stream=True,
                )
                self._sent = True
                self.transmit()

        if self._http is not None:
            for http_event in self._http.handle_event(event):
                if isinstance(http_event, HeadersReceived) and self._done is not None:
                    status = None
                    for name, value in http_event.headers:
                        if name == b":status":
                            status = value.decode()
                    self._done(status == "200")


async def run_server() -> None:
    import os
    configuration = QuicConfiguration(is_client=False, alpn_protocols=H3_ALPN)
    if os.environ.get("QLOG_DIR"):
        configuration.quic_logger = QuicFileLogger(os.environ["QLOG_DIR"])
    configuration.load_cert_chain(CERT, KEY)
    await serve(HOST, PORT, configuration=configuration, create_protocol=EchoProtocol)
    await asyncio.Future()


async def run_probe() -> int:
    configuration = QuicConfiguration(is_client=True, alpn_protocols=H3_ALPN)
    configuration.verify_mode = ssl.CERT_NONE
    loop = asyncio.get_running_loop()
    result = loop.create_future()
    async with connect(
        "127.0.0.1",
        PORT,
        configuration=configuration,
        create_protocol=functools.partial(ProbeProtocol, done=result.set_result),
    ):
        try:
            await asyncio.wait_for(result, timeout=10)
        except asyncio.TimeoutError:
            return 1
    return 0 if result.result() else 1


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--probe", action="store_true")
    args = parser.parse_args()
    try:
        if args.probe:
            return asyncio.run(run_probe())
        asyncio.run(run_server())
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
