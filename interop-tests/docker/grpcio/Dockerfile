# gRPC reference for the `interop-grpc` group (grpcio, pinned).
#
# Like the aioquic reference (interop-http3): the reference is BUILT here —
# python slim + the pinned grpcio/grpcio-tools + the interop contract
# (interop.proto, THE WIRE TRUTH the lego runtime descriptors must match)
# + server.py (the reference SERVER, the forward cell: lego client -> here)
# + client.py (the reference CLIENT, the reverse cell: here -> the lego
# GrpcServerService on the host via host.docker.internal). Code generation
# runs at BUILD time (protoc from grpcio-tools) — no runtime codegen.
#
# The two compose services of the group share this one image:
#   grpcio-test       CMD server.py            (the reference server, :51070)
#   grpcio-client-test command client.py ...   (the reverse-cell client, one-shot)
FROM python:3.12-slim

RUN pip install --no-cache-dir grpcio==1.62.1 grpcio-tools==1.62.1

COPY interop.proto /app/
RUN python -m grpc_tools.protoc -I/app --python_out=/app --grpc_python_out=/app /app/interop.proto

COPY server.py /app/server.py
COPY client.py /app/client.py

EXPOSE 51070

# The functional healthcheck is a real gRPC round trip: the in-container
# one-shot client Add(1,1) must return sum 2 (the probe lives in
# server.py — the single unary of the contract, no result file).
HEALTHCHECK --interval=5s --timeout=10s --retries=12 \
    CMD python /app/server.py --probe || exit 1

CMD ["python", "/app/server.py"]
