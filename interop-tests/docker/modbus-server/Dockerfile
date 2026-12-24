# pymodbus 3.17.0 — the de-facto industry Modbus stack, pinned.
# The 3.x scripted-server contract used by server.py
# (ModbusDeviceContext + ModbusSequentialDataBlock + ModbusServerContext +
# ModbusTcpServer.serve_forever, FramerType.SOCKET) was verified live from
# the installed 3.17 source on python:3.12-slim: all 9 data function codes
# incl. FC 23 (PDUreadWriteMultipleRegisters), the exception PDU path, and
# the trace_pdu request hook. The ModbusDeviceContext / data-block shape is
# DEPRECATED in 3.x (v4 removal) — pinned at 3.17 it is the stable
# scripted-server form.
FROM python:3.12-slim
RUN pip install --no-cache-dir pymodbus==3.17.0
COPY server.py /server.py
EXPOSE 502
ENTRYPOINT ["python", "/server.py"]
