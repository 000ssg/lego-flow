"""Modbus TCP reference device for the `interop-iot` group (pymodbus 3.17).

Lego's `ModbusClient` (socket branch) interops with this device over the
published port (custom host 5020 -> container 502 — see
docker-compose.iot.yml; the container keeps the standard 502 internally,
the same host-level remap pattern as the filetransfer group).

Known initial values per table (PDU addresses, 0-based):

  coils              0..31 : alternating True/False (bit0 = addr0, LSB-first
                             packing — every byte of a read is 0xAA)
  discrete inputs    0..31 : all True (every byte 0xFF)
  input registers    0..7  : 0x0001 .. 0x0007, 0x0000
  holding registers  0..23 : 0x1111, 0x2222, ..., 0xFFFF, 0x0000,
                             0x0001, ..., 0x0008

The interop test allocates its write regions so that JUnit's
deterministic-but-unordered method run order cannot let one test's write
read another test's state (the filetransfer one-login-per-session lesson):
reads never touch the write regions, and each write test owns its range.

Every request PDU is logged via the trace_pdu hook — a failed lego run
has the reference-side view of the exchange in `docker logs modbus-test`.
"""
import asyncio
import logging

from pymodbus.datastore import (
    ModbusDeviceContext,
    ModbusSequentialDataBlock,
    ModbusServerContext,
)
from pymodbus.server import ModbusTcpServer

logging.basicConfig(level=logging.INFO)
LOG = logging.getLogger("modbus-reference")


def trace_pdu(is_send, pdu):
    if not is_send:
        LOG.info("request  fc=%s %s", getattr(pdu, "function_code", "?"), pdu)
    return pdu


# The 3.x block ctor is 1-indexed (SimData(address - 1) in the 3.17 source)
# — address=1 starts the block at PDU address 0.
DEVICE = ModbusDeviceContext(
    co=ModbusSequentialDataBlock(1, values=[i % 2 == 0 for i in range(32)]),
    di=ModbusSequentialDataBlock(1, values=[True] * 32),
    ir=ModbusSequentialDataBlock(1, values=[1, 2, 3, 4, 5, 6, 7, 0]),
    hr=ModbusSequentialDataBlock(
        1,
        values=[0x1111, 0x2222, 0x3333, 0x4444, 0x5555, 0x6666, 0x7777, 0x8888,
                0x9999, 0xAAAA, 0xBBBB, 0xCCCC, 0xDDDD, 0xEEEE, 0xFFFF, 0x0000,
                0x0001, 0x0002, 0x0003, 0x0004, 0x0005, 0x0006, 0x0007, 0x0008],
    ),
)
# single-device TCP server: route unit id 1 to the device (a request for
# any other unit id gets the reference's no-device exception).
CONTEXT = ModbusServerContext({1: DEVICE})


async def main():
    server = ModbusTcpServer(
        context=CONTEXT,
        address=("0.0.0.0", 502),
        trace_pdu=trace_pdu,
    )
    LOG.info("modbus reference device listening on 0.0.0.0:502 (unit id 1)")
    await server.serve_forever()


asyncio.run(main())
