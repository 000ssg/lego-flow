#!/usr/bin/env python3
"""Capture reference OpenSSH client's KEX bytes for byte-by-byte comparison."""
import socket, struct, os

def read_line(s):
    line = b''
    while True:
        c = s.recv(1)
        if c == b'\n' or not c: break
        line += c
    return line.decode('utf-8', errors='replace').strip()

def write_packet(sock, msg_type, payload):
    if isinstance(payload, str):
        payload = payload.encode()
    data = struct.pack('>I', len(payload)) + payload
    sock.sendall(struct.pack('>I', len(data)) + data)

def read_packet(s):
    header = s.recv(4)
    if len(header) < 4: return None
    plen = struct.unpack('>I', header)[0]
    data = s.recv(plen)
    while len(data) < plen:
        chunk = s.recv(plen - len(data))
        if not chunk: return None
        data += chunk
    return data

# Connect
s = socket.socket()
s.settimeout(10)
s.connect(('127.0.0.1', 2222))

# Read banner
banner = b''
s.settimeout(2)
while b'\r\n' not in banner:
    chunk = s.recv(1)
    if not chunk: break
    banner += chunk
print(f"Server banner: {banner.decode().strip()}")

# Send client version
version = "SSH-2.0-OpenSSH_10.3\r\n"
s.sendall(version.encode())

# Read server KEXINIT
pkt = read_packet(s)
print(f"\n=== Server KEXINIT ({len(pkt)} bytes) ===")
print(f"Type: {pkt[0]}, hex[:100]: {pkt[:100].hex()}")

# Parse server KEXINIT
pos = 17
skex_len = struct.unpack('>I', pkt[pos:pos+4])[0]; pos += 4
skex = pkt[pos:pos+skex_len].decode('latin-1'); pos += skex_len
print(f"Server kex: {skex[:80]}")

# Check firstKexPacketFollows
pos_end = len(pkt) - 5  # 1 byte firstKex + 4 reserved
first_kex = pkt[pos_end]
print(f"Server firstKexPacketFollows: {first_kex}")

# Send client KEXINIT
cookie = os.urandom(16)
ckex = "ecdh-sha2-nistp256,curve25519-sha256,kex-strict-c-v00@openssh.com,ext-info-c"
hostkey = "ssh-ed25519,ecdsa-sha2-nistp256"
enc = "aes128-gcm@openssh.com,chacha20-poly1305@openssh.com"
mac = "hmac-sha2-256-etm@openssh.com,hmac-sha2-256"
comp = "none"

buf = bytearray()
buf.append(20)
buf.extend(cookie)
for val in [ckex, hostkey, enc, enc, mac, mac, comp, comp]:
    enc_val = val.encode()
    buf.extend(struct.pack('>I', len(enc_val)))
    buf.extend(enc_val)
buf.extend(struct.pack('>I', 0))  # lang_c2s
buf.extend(struct.pack('>I', 0))  # lang_s2c
buf.append(0)  # firstKexPacketFollows = FALSE
buf.extend(struct.pack('>I', 0))  # reserved

print(f"\n=== Our KEXINIT ({len(buf)} bytes) ===")
print(f"Hex: {bytes(buf).hex()}")
write_packet(s, 20, bytes(buf))

# Read server response
pkt = read_packet(s)
if pkt:
    print(f"\n=== Server response ({len(pkt)} bytes) ===")
    print(f"Type: {pkt[0]}")
    print(f"Hex: {pkt[:200].hex()}")
    if pkt[0] == 1:
        code = struct.unpack('>I', pkt[1:5])[0]
        msg_len = struct.unpack('>I', pkt[5:9])[0]
        msg = pkt[9:9+msg_len].decode('latin-1')
        print(f"DISCONNECT: code={code} msg={msg}")
else:
    print("\nNo response from server (connection closed)")

s.close()
