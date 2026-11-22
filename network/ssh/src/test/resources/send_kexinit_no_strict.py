#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH client vs LegoFlow."""
import socket
import struct

def read_packet(sock):
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    data = header + sock.recv(pkt_len)
    return data

def write_packet(sock, packet):
    sock.sendall(packet)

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
    
    # Parse KEXINIT to get kex-algorithms
    pos = 4
    pos += 16  # skip cookies
    kex_len = struct.unpack('>I', pkt[pos:pos+4])[0]
    pos += 4
    kex_algs = pkt[pos:pos+kex_len].decode('ascii', errors='replace')
    
    if 'kex-strict-s-v00@openssh.com' in kex_algs:
        print('Server supports strict KEX')
    else:
        print('Server does NOT support strict KEX')
    
    # Send KEXINIT without strict KEX (like standard SSH client)
    # Build client KEXINIT without kex-strict-c-v00@openssh.com
    import struct
    
    # Client KEXINIT (same as LegoFlow but without strict KEX)
    client_kexinit = bytes([
        20,  # message type
        0x40, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0xDE,  # cookie (16 bytes)
        0xF0, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC, 0xDE,
        0x00, 0x00, 0x00, 0x33,  # kex-algorithms length = 51
        0x65, 0x63, 0x64, 0x68, 0x2D, 0x73, 0x68, 0x61, 0x32, 0x2D,  # ecdh-sha2-nistp256
        0x6E, 0x69, 0x73, 0x74, 0x70, 0x32, 0x35, 0x36,
        0x00, 0x00, 0x00, 0x0D,  # host-key-algorithms length = 13
        0x73, 0x73, 0x68, 0x2D, 0x65, 0x64, 0x32, 0x35, 0x35, 0x31, 0x39,
        0x00, 0x00, 0x00, 0x14,  # enc-c2s length = 20
        0x61, 0x65, 0x73, 0x31, 0x32, 0x38, 0x2D, 0x67, 0x63, 0x6D,  # aes128-gcm@openssh.com
        0x40, 0x6F, 0x70, 0x65, 0x6E, 0x73, 0x73, 0x68, 0x2E, 0x63, 0x6F, 0x6D,
        0x00, 0x00, 0x00, 0x14,  # enc-s2c length = 20
        0x61, 0x65, 0x73, 0x31, 0x32, 0x38, 0x2D, 0x67, 0x63, 0x6D,  # aes128-gcm@openssh.com
        0x40, 0x6F, 0x70, 0x65, 0x6E, 0x73, 0x73, 0x68, 0x2E, 0x63, 0x6F, 0x6D,
        0x00, 0x00, 0x00, 0x0B,  # mac-c2s length = 11
        0x68, 0x6D, 0x61, 0x63, 0x2D, 0x73, 0x68, 0x61, 0x32, 0x32, 0x36,  # hmac-sha2-256
        0x00, 0x00, 0x00, 0x0B,  # mac-s2c length = 11
        0x68, 0x6D, 0x61, 0x63, 0x2D, 0x73, 0x68, 0x61, 0x32, 0x32, 0x36,  # hmac-sha2-256
        0x00, 0x00, 0x00, 0x03,  # comp-c2s length = 3
        0x6E, 0x6F, 0x6E,  # none
        0x00, 0x00, 0x00, 0x03,  # comp-s2c length = 3
        0x6E, 0x6F, 0x6E,  # none
        0x00, 0x00, 0x00, 0x00,  # lang-c2s length = 0
        0x00, 0x00, 0x00, 0x00,  # lang-s2c length = 0
        0x00,  # first_kex_follows = 0
        0x00, 0x00, 0x00, 0x00,  # reserved
    ])
    
    # Pad to 32 bytes minimum
    if len(client_kexinit) < 32:
        client_kexinit += b'\x00' * (32 - len(client_kexinit))
    
    # Build packet
    pkt_len = len(client_kexinit) + 1  # +1 for padding length
    padding_len = 16  # random padding
    pkt_len += padding_len
    
    packet = struct.pack('>I', pkt_len)
    packet += struct.pack('B', padding_len)
    packet += client_kexinit
    packet += bytes([0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
                     0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10])
    
    print(f'Sending KEXINIT: len={len(packet)}, pkt_len={struct.unpack(">I", packet[:4])[0]}')
    write_packet(s, packet)
    
    # Read server response
    pkt = read_packet(s)
    if pkt:
        print(f'Server response: len={len(pkt)}, pkt_len={struct.unpack(">I", pkt[:4])[0]}')
        msg_type = pkt[4]
        print(f'Message type: {msg_type}')
        
        if msg_type == 20:
            print('SUCCESS: Received KEXINIT reply!')
        else:
            print(f'Unexpected message type: {msg_type}')
    else:
        print('No response (connection closed)')

s.close()