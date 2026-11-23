#!/usr/bin/env python3
"""Capture and compare KEXINIT from standard SSH vs our client."""
import subprocess
import socket
import struct

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    pkt_len = struct.unpack('>I', header)[0]
    pad_len_byte = sock.recv(1)
    if len(pad_len_byte) < 1:
        return None
    pad_len = pad_len_byte[0] & 0xFF
    payload_len = pkt_len - 1 - pad_len
    payload = b''
    while len(payload) < payload_len:
        chunk = sock.recv(payload_len - len(payload))
        if not chunk:
            return None
        payload += chunk
    return payload

def write_packet(sock, payload):
    """Write SSH packet."""
    import random
    pad_len = (8 - (5 + len(payload)) % 8) % 8
    if pad_len < 4:
        pad_len += 8
    pkt_len = 1 + len(payload) + pad_len
    rand_bytes = bytes(random.randint(0, 255) for _ in range(pad_len))
    packet = struct.pack('>I', pkt_len) + bytes([pad_len]) + payload + rand_bytes
    sock.sendall(packet)

def parse_name_list(data):
    """Parse a name list from SSH binary data."""
    length = struct.unpack('>I', data[:4])[0]
    name_list = data[4:4+length].decode('utf-8')
    return name_list.split(','), 4+length

print("=" * 60)
print("Capturing standard SSH client KEXINIT...")
print("=" * 60)

# Use ssh -G to see what algorithms the client would use
result = subprocess.run(['ssh', '-G', '-p', '2222', 'legoflow@localhost'], 
                       capture_output=True, text=True, timeout=5)
output = result.stdout
for line in output.split('\n'):
    if line.startswith('kexalgorithms '):
        print(f'std SSH kexalgorithms: {line}')
        break

print("\n" + "=" * 60)
print("Capturing server KEXINIT...")
print("=" * 60)

# Connect and send a KEXINIT to get server's response
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.connect(('localhost', 2222))
sock.settimeout(5)

# Read banner
banner = b''
while b'\n' not in banner:
    banner += sock.recv(1)
print(f'Server banner: {banner.decode().strip()}')

# Send a simple KEXINIT from client
client_kexinit = bytes([
    20,  # message type
    0, 0, 0, 16,  # cookie length
    0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc, 0xde, 0xf0,
    0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88,  # cookie
    0, 0, 1, 3,  # kex_algorithms length (259)
    b'curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256,kex-strict-s-v00@openssh.com',
    0, 0, 0, 12,  # host_key_algorithms length
    b'ssh-ed25519,ecdsa-sha2-nistp521,ssh-rsa',
    0, 0, 0, 3,  # enc_c2s length
    b'aes128-gcm@openssh.com',
    0, 0, 0, 3,  # enc_s2c length
    b'aes128-gcm@openssh.com',
    0, 0, 0, 3,  # mac_c2s length
    b'hmac-sha2-256',
    0, 0, 0, 3,  # mac_s2c length
    b'hmac-sha2-256',
    0, 0, 0, 2,  # comp_c2s length
    b'none',
    0, 0, 0, 2,  # comp_s2c length
    b'none',
    0, 0, 0, 0,  # lang_c2s length
    0, 0, 0, 0,  # lang_s2c length
    0,  # first_kex_packet_follows
    0, 0, 0, 0,  # reserved
])
write_packet(sock, client_kexinit)
print('Sent KEXINIT')

# Read server KEXINIT
kexinit = read_packet(sock)
if kexinit:
    print(f'Server KEXINIT length: {len(kexinit)}')
    print(f'Server KEXINIT first 50 bytes: {list(kexinit[:50])}')
    
    # Parse kex_algorithms
    kex_algs, kex_len = parse_name_list(kexinit[17:])
    print(f'Server KEX algorithms length: {kex_len}')
    print(f'Server KEX algorithms: {", ".join(kex_algs)}')
    print(f'kex-strict-s-v00 present: {"kex-strict-s-v00@openssh.com" in kex_algs}')
else:
    print('Failed to read server KEXINIT')

sock.close()
