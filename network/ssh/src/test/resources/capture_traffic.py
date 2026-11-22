#!/usr/bin/env python3
"""Capture and compare SSH wire bytes between standard client and LegoFlow."""
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

MSG_TYPES = {
    1: "DISCONNECT",
    5: "SERVICE_REQUEST",
    6: "SERVICE_ACCEPT",
    20: "KEXINIT",
    21: "NEWKEYS",
    30: "KEX_ECDH_INIT",
    31: "KEX_ECDH_REPLY",
}

print("=" * 80)
print("CAPTURING STANDARD SSH CLIENT TRAFFIC")
print("=" * 80)

s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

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
    msg_type = pkt[4]
    print(f'\nKEXINIT: len={len(pkt)}, pkt_len={pkt_len}, msg_type={msg_type} ({MSG_TYPES.get(msg_type, "UNKNOWN")})')
    print(f'Hex: {pkt.hex()}')
    
    # Parse KEXINIT
    pos = 5
    pad_len = pkt[pos]
    pos += pad_len + 1
    
    def read_string(data, pos):
        length = struct.unpack('>I', data[pos:pos+4])[0]
        return data[pos+4:pos+4+length], pos+4+length
    
    kex_algs, pos = read_string(pkt, pos)
    print(f'KEX algorithms: {kex_algs.decode()}')
    
    if b'kex-strict-s-v00@openssh.com' in pkt:
        print('Server supports kex-strict-s-v00@openssh.com')
    else:
        print('Server does NOT support kex-strict-s-v00@openssh.com')

print('\n' + '=' * 80)
print("CAPTURING LEGO FLOW CLIENT TRAFFIC")
print("=" * 80)

# Now let's see what LegoFlow sends by looking at the test output
# We'll capture the KEXDH_INIT from the test
