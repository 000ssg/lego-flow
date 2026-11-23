#!/usr/bin/env python3
"""Parse and compare KEXINIT from LegoFlow vs standard SSH."""
import struct

def read_packet(data, pos):
    """Read SSH packet from data."""
    if pos + 4 > len(data):
        return None, pos
    pkt_len = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    if pos + 1 > len(data):
        return None, pos
    pad_len = data[pos]
    pos += 1
    if pos + pkt_len > len(data):
        return None, pos
    payload = data[pos:pos+pkt_len]
    pos += pkt_len
    return payload, pos

def parse_kexinit(payload):
    """Parse KEXINIT message."""
    pos = 0
    msg_type = payload[pos]
    pos += 1
    
    cookie = payload[pos:pos+16]
    pos += 16
    
    def read_name_list():
        nonlocal pos
        len_bytes = struct.unpack('>I', payload[pos:pos+4])[0]
        pos += 4
        name_list = payload[pos:pos+len_bytes].decode('utf-8', errors='replace')
        pos += len_bytes
        return name_list
    
    kex_algs = read_name_list()
    server_key_algs = read_name_list()
    enc_c2s = read_name_list()
    enc_s2c = read_name_list()
    mac_c2s = read_name_list()
    mac_s2c = read_name_list()
    comp_c2s = read_name_list()
    comp_s2c = read_name_list()
    lang_c2s = read_name_list()
    lang_s2c = read_name_list()
    
    first_kex = payload[pos]
    pos += 1
    reserved = struct.unpack('>I', payload[pos:pos+4])[0]
    pos += 4
    
    return {
        'msg_type': msg_type,
        'cookie': cookie.hex(),
        'kex_algs': kex_algs,
        'kex_algs_len': len(kex_algs.encode()),
        'server_key_algs': server_key_algs,
        'enc_c2s': enc_c2s,
        'enc_s2c': enc_s2c,
        'first_kex': first_kex,
        'reserved': reserved,
        'total_len': len(payload)
    }

# LegoFlow KEXINIT from test (first 50 bytes):
# [20, 114, 27, 39, -65, -43, -27, 93, -118, 39, 108, 31, 22, -13, -43, -16, -73, 0, 0, 0, 47, 101, 99, 100, 104, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 50, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57]
lf_bytes = bytes([20, 114, 27, 39, -65 & 0xFF, -43 & 0xFF, -27 & 0xFF, 93, -118 & 0xFF, 39, 108, 31, 22, -13 & 0xFF, -43 & 0xFF, -16 & 0xFF, -73 & 0xFF, 0, 0, 0, 47, 101, 99, 100, 104, 45, 115, 104, 97, 50, 45, 110, 105, 115, 116, 112, 50, 54, 44, 99, 117, 114, 118, 101, 50, 53, 53, 49, 57])

print("=" * 60)
print("LegoFlow KEXINIT (first 50 bytes):")
print("=" * 60)
print(f"hex: {lf_bytes.hex()}")
print(f"Message type: {lf_bytes[0]} (expected 20)")
print(f"Cookie: {lf_bytes[1:17].hex()}")

# Parse kex_algorithms
kex_len = struct.unpack('>I', lf_bytes[17:21])[0]
print(f"kex_algorithms length: {kex_len}")
kex_algs = lf_bytes[21:21+kex_len].decode('utf-8', errors='replace')
print(f"kex_algorithms: {kex_algs[:100]}...")
print(f"kex-strict-c present: {'kex-strict-c' in kex_algs}")

# Expected standard SSH kex_algorithms
expected = "curve25519-sha256,curve25519-sha256@libssh.org,ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512,diffie-hellman-group18-sha512,diffie-hellman-group14-sha256"
print(f"\nExpected length: {len(expected.encode())}")
print(f"Actual length: {kex_len}")
print(f"Difference: {kex_len - len(expected.encode())}")

# Check if kex-strict is in the list
if 'kex-strict-c-v00@openssh.com' in kex_algs:
    print("\nWARNING: LegoFlow client advertises kex-strict-c-v00@openssh.com")
    print("But standard SSH client does NOT advertise it!")
else:
    print("\nOK: LegoFlow client does not advertise kex-strict")
