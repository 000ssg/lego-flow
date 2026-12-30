"""gRPC reference CLIENT for the `interop-grpc` group (grpcio, pinned)
— the REVERSE cell: python client -> the in-process lego-flow
GrpcServerService.

One-shot: retries the connect to the lego server on the HOST
(host.docker.internal:51071 — the lego origin binds the wildcard, so it
is reachable from this container; the CI ubuntu runner defines
host-gateway for Linux), then runs the full interop.Calc surface
against it and asserts every result. The result file lands on the
shared /results volume — the host-side test polls THAT FILE (pure
filesystem, no docker CLI needed) and asserts the server-side call
records. Exit 0 only if every scenario passed.
"""
import argparse
import sys
import time

import grpc

import interop_pb2
import interop_pb2_grpc


def run_scenarios(host, port):
    results = []

    def check(name, ok, detail=""):
        results.append((name, ok, detail))
        print(f"{name}: {'OK' if ok else 'FAIL'} {detail}", flush=True)

    channel = grpc.insecure_channel(f"{host}:{port}")
    grpc.channel_ready_future(channel).result(timeout=10)
    stub = interop_pb2_grpc.CalcStub(channel)

    # 1. unary
    r = stub.Add(interop_pb2.AddRequest(a=2, b=3), timeout=10)
    check("Add(2,3)", r.sum == 5, f"sum={r.sum}")

    # 2. server streaming
    chunks = list(stub.EchoChunks(interop_pb2.StreamRequest(count=3, text="chunk"), timeout=10))
    ok = (len(chunks) == 3
          and all(c.index == i and c.data == b"chunk" for i, c in enumerate(chunks, 1)))
    check("EchoChunks(3)", ok, f"n={len(chunks)}")

    # 3. client streaming
    reqs = [interop_pb2.Chunk(index=i) for i in range(1, 6)]
    r = stub.Sum(iter(reqs), timeout=10)
    check("Sum(1..5)", r.total == 15 and r.count == 5, f"total={r.total} count={r.count}")

    # 4. bidi streaming
    msgs = [interop_pb2.ChatMsg(text=t) for t in ("hello", "world", "grpc")]
    replies = list(stub.Chat(iter(msgs), timeout=10))
    ok = [m.text for m in replies] == ["echo:hello", "echo:world", "echo:grpc"]
    check("Chat(3)", ok, f"n={len(replies)}")

    # 5. error status (the trailers-only shape)
    try:
        stub.Fail(interop_pb2.FailRequest(code=1), timeout=10)
        check("Fail", False, "no error raised")
    except grpc.RpcError as e:
        check("Fail",
              e.code() == grpc.StatusCode.INVALID_ARGUMENT and "boom interop" in (e.details() or ""),
              f"code={e.code()} details={e.details()}")

    # 6. custom metadata echo (request headers -> trailing metadata).
    # with_call returns (response, call) — the call object carries the
    # trailing metadata accessor.
    _, call = stub.Add.with_call(interop_pb2.AddRequest(a=1, b=1),
                                 metadata=[("x-interop-trace", "abc123")], timeout=10)
    trail = dict(call.trailing_metadata())
    check("metadata-echo", trail.get("x-interop-trace") == "abc123", f"trailers={trail}")

    return results


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--host", default="host.docker.internal")
    p.add_argument("--port", type=int, default=51071)
    p.add_argument("--results", default="/results/client-result.txt")
    p.add_argument("--deadline", type=float, default=180.0)
    args = p.parse_args()

    deadline = time.monotonic() + args.deadline
    while True:
        try:
            results = run_scenarios(args.host, args.port)
            failed = [r for r in results if not r[1]]
            status = (f"OK {len(results) - len(failed)}/{len(results)}"
                      if not failed else f"FAIL {len(failed)}/{len(results)}")
            body = status + "\n" + "\n".join(f"{n}: {ok} {d}" for n, ok, d in results) + "\n"
            with open(args.results, "w") as f:
                f.write(body)
            print(body, flush=True)
            sys.exit(1 if failed else 0)
        except Exception as e:
            print(f"attempt failed: {e!r} — retrying until deadline", flush=True)
            if time.monotonic() >= deadline:
                body = f"FAIL no-connection\nlast error: {e!r}\n"
                with open(args.results, "w") as f:
                    f.write(body)
                print(body, flush=True)
                sys.exit(1)
            time.sleep(3)


if __name__ == "__main__":
    main()
