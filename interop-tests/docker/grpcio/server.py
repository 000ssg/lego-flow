"""gRPC reference SERVER for the `interop-grpc` group (grpcio, pinned).

Serves the interop.Calc contract from interop.proto on 0.0.0.0:51070:
  Add         unary            (a+b); echoes x-interop-* request
                                   metadata back in the trailing metadata
  EchoChunks  server streaming count N -> N chunks
  Sum         client streaming N chunks -> total + count
  Chat        bidi streaming   echo each message as "echo:<text>"
  Fail        unary            aborts INVALID_ARGUMENT "boom interop"

Also the healthcheck probe in --probe mode: a one-shot client Add(1,1)
against the in-container server; exit 0 on sum == 2.
"""
import sys

import grpc
from concurrent import futures

import interop_pb2
import interop_pb2_grpc

PORT = 51070


class Calc(interop_pb2_grpc.CalcServicer):
    def Add(self, request, context):
        echo = [(k, v) for (k, v) in context.invocation_metadata()
                if k.startswith("x-interop-")]
        if echo:
            context.set_trailing_metadata(echo)
        return interop_pb2.AddResponse(sum=request.a + request.b)

    def EchoChunks(self, request, context):
        for i in range(1, request.count + 1):
            yield interop_pb2.Chunk(index=i, data=request.text.encode("utf-8"))

    def Sum(self, request_iterator, context):
        total = 0
        count = 0
        for chunk in request_iterator:
            total += chunk.index
            count += 1
        return interop_pb2.SumResponse(total=total, count=count)

    def Chat(self, request_iterator, context):
        for msg in request_iterator:
            yield interop_pb2.ChatMsg(text="echo:" + msg.text)

    def Fail(self, request, context):
        context.abort(grpc.StatusCode.INVALID_ARGUMENT, "boom interop")


def serve():
    server = grpc.server(futures.ThreadPoolExecutor(max_workers=10))
    interop_pb2_grpc.add_CalcServicer_to_server(Calc(), server)
    server.add_insecure_port(f"[::]:{PORT}")
    server.start()
    print(f"grpcio reference server listening on :{PORT}", flush=True)
    server.wait_for_termination()


def probe():
    channel = grpc.insecure_channel(f"127.0.0.1:{PORT}")
    grpc.channel_ready_future(channel).result(timeout=5)
    stub = interop_pb2_grpc.CalcStub(channel)
    response = stub.Add(interop_pb2.AddRequest(a=1, b=1), timeout=5)
    if response.sum != 2:
        print(f"probe failed: sum {response.sum} != 2", flush=True)
        return 1
    print("probe ok", flush=True)
    return 0


if __name__ == "__main__":
    if "--probe" in sys.argv:
        sys.exit(probe())
    serve()
