#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH client."""
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print('Server version:', data.decode('utf-8').strip())

# Read server KEXINIT
pkt = read_packet(s)
if pkt:
    print(f'Server KEXINIT: len={len(pkt)}, pkt_len={struct.unpack(">I", pkt[:4])[0]}')
    # Parse KEXINIT
    pos = 4
    pos += 16
    kex_len = struct.unpack('>I', pkt[pos:pos+4])[0]
    pos += 4
    kex_algs = pkt[pos:pos+kex_len].decode('ascii', errors='replace')
    print(f'KEX algorithms: {kex_algs}')
    
    if 'kex-strict-s-v00@openssh.com' in kex_algs:
        print('FOUND: Server supports strict KEX')
    else:
        print('NOT FOUND: Server does NOT support strict KEX')
    
    # Send KEXDH_INIT with strict KEX format (same as LegoFlow)
    # packet_length=384, padding_length=0, payload=383 bytes
    msg_type = 30
    reserved_len = 4
    reserved = b'\x00\x00\x00\x00'
    q_c_len = 65
    q_c = b'\x04' + b'\x12' * 64
    
    # Build payload
    payload = struct.pack('B', msg_type)
    payload += struct.pack('>I', reserved_len)
    payload += reserved
    payload += struct.pack('>I', q_c_len)
    payload += q_c
    
    # Pad to 383 bytes with random bytes
    import random
    padding_needed = 383 - len(payload)
    padding = bytes([random.randint(0, 255) for _ in range(padding_needed)])
    full_payload = payload + padding
    
    # Build packet
    packet = struct.pack('>I', 384)  # packet_length
    packet += struct.pack('B', 0)     # padding_length
    packet += full_payload
    
    print(f'Sending KEXDH_INIT (strict KEX): len={len(packet)}, pkt_len=384, pad_len=0')
    print(f'First 50 bytes of payload: {payload[:50].hex()}')
    
    s.sendall(packet)
    
    # Read response
    pkt = read_packet(s)
    if pkt:
        print(f'Received response: len={len(pkt)}, pkt_len={struct.unpack(">I", pkt[:4])[0]}')
        print(f'Message type: {pkt[4]}')
        if pkt[4] == 31:
            print('SUCCESS: Received KEX_ECDH_REPLY!')
        else:
            print(f'Unexpected message type: {pkt[4]}')
    else:
        print('No response (connection closed)')

s.close()