#!/usr/bin/env python3
"""Capture all SSH packets from server."""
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
    2: "IGNORE",
    3: "UNIMPLEMENTED",
    4: "DEBUG",
    5: "SERVICE_REQUEST",
    6: "SERVICE_ACCEPT",
    10: "USERAUTH_BANNER",
    20: "KEXINIT",
    21: "NEWKEYS",
    30: "KEX_ECDH_INIT",
    31: "KEX_ECDH_REPLY",
}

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

# Read all packets
for i in range(10):
    pkt = read_packet(s)
    if pkt is None:
        print(f'Packet {i}: None (connection closed)')
        break
    
    pkt_len = struct.unpack('>I', pkt[:4])[0]
    msg_type = pkt[4]
    msg_name = MSG_TYPES.get(msg_type, f'UNKNOWN({msg_type})')
    
    print(f'\nPacket {i}: len={len(pkt)}, pkt_len={pkt_len}, msg_type={msg_type} ({msg_name})')
    print(f'  First 100 bytes: {pkt[4:104].hex()}')
    
    # Try to parse as KEXINIT
    if msg_type == 20:
        pos = 5
        pad_len = pkt[pos]
        pos += pad_len + 1
        
        def read_string(data, pos):
            length = struct.unpack('>I', data[pos:pos+4])[0]
            return data[pos+4:pos+4+length], pos+4+length
        
        try:
            kex_algs, pos = read_string(pkt, pos)
            print(f'  KEX algorithms: {kex_algs.decode()}')
            
            hostkey_algs, pos = read_string(pkt, pos)
            print(f'  Host key algorithms: {hostkey_algs.decode()}')
            
            if b'kex-strict-s-v00@openssh.com' in pkt:
                print(f'  Server supports kex-strict-s-v00@openssh.com')
            else:
                print(f'  Server does NOT support kex-strict-s-v00@openssh.com')
        except Exception as e:
            print(f'  Error parsing: {e}')
    
    # If it's a SERVICE_REQUEST, show the service name
    if msg_type == 5:
        pos = 5
        pad_len = pkt[pos]
        pos += pad_len + 1
        try:
            service_name, pos = read_string(pkt, pos)
            print(f'  Service name: {service_name.decode()}')
        except:
            pass
