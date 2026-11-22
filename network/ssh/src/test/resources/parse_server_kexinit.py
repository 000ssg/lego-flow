#!/usr/bin/env python3
"""Capture and fully parse server KEXINIT."""
import socket
import struct

def read_packet(sock):
    """Read SSH packet with length prefix."""
    # Read 4-byte packet length
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    # Read the rest of the packet
    data = header + sock.recv(pkt_len)
    return data

s = socket.socket()
s.connect(('localhost', 2222))
s.settimeout(5)

# Read server version
data = b''
while b'\n' not in data:
    data += s.recv(1)
print(f'Server version: {data.decode().strip()}')

# Send KEXINIT (type=20)
kexinit = bytes.fromhex('141e2b85489535630ae8d12578b500000103637572766532353531392d7368613235362c637572766532353531392d736861323536406c69627373682e6f72672c656364682d736861322d6e697374703235362c656364682d736861322d6e697374703338342c656364682d736861322d6e697374703532312c6469666669652d68656c6c6d616e2d67726f75702d65786368616e67652d7368613235362c6469666669652d68656c6c6d616e2d67726f757031362d7368613531322c6469666669652d68656c6c6d616e2d67726f757031382d7368613531322c6469666669652d68656c6c6d616e2d67726f757031342d736861323536')
print(f'Sending KEXINIT len={len(kexinit)}')
s.send(kexinit)

# Read server KEXINIT
pkt = read_packet(s)
print(f'Server KEXINIT len={len(pkt)}')

# Parse
buf = pkt[4:]  # Skip 4-byte length prefix
pos = 0
msg_type = buf[pos]
pos += 1
print(f'Message type: {msg_type} (20=KEXINIT)')

if msg_type != 20:
    print(f'ERROR: Expected message type 20, got {msg_type}')
    print(f'Hex: {pkt.hex()}')
    s.close()
    exit(1)

cookie = buf[pos:pos+16]
pos += 16
print(f'Cookie: {cookie.hex()}')

kex_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
print(f'KEX algorithms length: {kex_len}')

kex_algs = buf[pos:pos+kex_len].decode()
pos += kex_len
print(f'KEX algorithms: {kex_algs}')
print(f'KEX algorithms contains kex-strict-s-v00: {"kex-strict-s-v00@openssh.com" in kex_algs}')

# Continue parsing
hostkey_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
hostkey_algs = buf[pos:pos+hostkey_len].decode()
pos += hostkey_len
print(f'Host key algorithms: {hostkey_algs}')

enc_c2s_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
enc_c2s = buf[pos:pos+enc_c2s_len].decode()
pos += enc_c2s_len
print(f'Encrypt C2S: {enc_c2s}')

enc_s2c_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
enc_s2c = buf[pos:pos+enc_s2c_len].decode()
pos += enc_s2c_len
print(f'Encrypt S2C: {enc_s2c}')

mac_c2s_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
mac_c2s = buf[pos:pos+mac_c2s_len].decode()
pos += mac_c2s_len
print(f'MAC C2S: {mac_c2s}')

mac_s2c_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
mac_s2c = buf[pos:pos+mac_s2c_len].decode()
pos += mac_s2c_len
print(f'MAC S2C: {mac_s2c}')

comp_c2s_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
comp_c2s = buf[pos:pos+comp_c2s_len].decode()
pos += comp_c2s_len
print(f'Comp C2S: {comp_c2s}')

comp_s2c_len = struct.unpack('>I', buf[pos:pos+4])[0]
pos += 4
comp_s2c = buf[pos:pos+comp_s2c_len].decode()
pos += comp_s2c_len
print(f'Comp S2C: {comp_s2c}')

# Check for kex-strict
has_strict = 'kex-strict-s-v00@openssh.com' in kex_algs
print()
print(f'=== SUMMARY ===')
print(f'Server KEXINIT length: {len(pkt)} bytes')
print(f'Has kex-strict-s-v00@openssh.com: {has_strict}')
if has_strict:
    print('Server supports strict KEX - client should use strict padding')
else:
    print('Server does NOT support strict KEX - client should use non-strict padding')

s.close()
