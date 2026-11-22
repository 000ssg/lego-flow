#!/usr/bin/env python3
"""Capture KEXDH_INIT from standard SSH client and compare."""
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

def write_packet(sock, msg_type, payload):
    # Standard SSH client uses non-strict KEX (no padding)
    # For non-strict: packet = 4 + 1 + 1 + len(payload) + pad_len
    payload_len = 1 + len(payload)
    pad_len = 16  # minimum padding
    
    packet_len = 4 + 1 + payload_len + pad_len
    packet = struct.pack('>I', packet_len)
    packet += struct.pack('B', pad_len)
    packet += bytes([msg_type])
    packet += payload
    packet += bytes([0] * pad_len)
    
    sock.sendall(packet)

s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(10)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print('Server version:', data.decode().strip())

# Send client version
s.sendall(b'SSH-2.0-LegoFlow-1.0\n')

# Read KEXINIT
pkt = read_packet(s)
if pkt:
    pkt_len = struct.unpack('>I', pkt[:4])[0]
    print(f'Received KEXINIT: len={len(pkt)}, pkt_len={pkt_len}')

# Send KEXDH_INIT with P-256 point (like LegoFlow) - NON-STRICT
msg_type = 30  # KEX_ECDH_INIT
reserved_len = 4
reserved = bytes([0] * 4)
# P-256 uncompressed point: 0x04 + 32 bytes x + 32 bytes y = 65 bytes
q_c = bytes([0x04] + [0x12] * 32 + [0x34] * 32)  # 65-byte point

payload = struct.pack('>I', reserved_len) + reserved
payload += struct.pack('B', len(q_c)) + q_c

write_packet(s, msg_type, payload)
print(f'Sent KEXDH_INIT (non-strict): len={len(payload) + 1}')
print(f'  Total packet: {4 + 1 + len(payload) + 16} bytes')
print(f'  Full packet hex: ', end='')
pkt = struct.pack('>I', 4 + 1 + len(payload) + 16)
pkt += struct.pack('B', 16)
pkt += bytes([msg_type])
pkt += payload
pkt += bytes([0] * 16)
print(pkt.hex())

# Wait for KEXDH_REPLY
for i in range(5):
    pkt = read_packet(s)
    if pkt is None:
        print(f'Packet {i}: None (connection closed)')
        break
    
    pkt_len = struct.unpack('>I', pkt[:4])[0]
    pos = 5
    pad_len = pkt[pos]
    pos += pad_len + 1
    msg_type = pkt[pos]
    
    print(f'Packet {i}: len={len(pkt)}, pkt_len={pkt_len}, msg_type={msg_type}')
    
    if msg_type == 31:
        print('  Got KEXDH_REPLY!')
        break
    
    if msg_type == 1:
        print(f'  DISCONNECT received')
        break
