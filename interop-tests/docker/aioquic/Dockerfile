# HTTP/3 reference server for the `interop-http3` group.
#
# The aioquic project (aiortc/aioquic) ships no runnable h3 server image, so —
# like the Dovecot reference (built from the distro package, interop-email) —
# the reference is BUILT here: python slim + the pinned library version + the
# minimal interop server (server.py, the project's own verified primitives:
# QuicConnectionProtocol + serve() + H3Connection, aioquic 1.10.0 source).
# The container serves the localhost fixture certificate (certs/) so the lego
# client can pin it (QuicTls13Trust.pinned — the certificate's SAN is
# DNS:localhost; an IP literal would fail RFC 6125 host verification).
FROM python:3.12-slim

RUN pip install --no-cache-dir aioquic==1.10.0

COPY server.py /app/server.py
COPY certs/ /certs/

EXPOSE 8443/udp

HEALTHCHECK --interval=5s --timeout=10s --retries=12 \
    CMD python /app/server.py --probe || exit 1

CMD ["python", "/app/server.py"]
