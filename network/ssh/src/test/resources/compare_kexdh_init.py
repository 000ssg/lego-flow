#!/usr/bin/env python3
"""Capture and compare KEXDH_INIT from standard SSH client."""
import socket
import struct
import os

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    length = struct.unpack('>I', header)[0]
    packet_type = sock.recv(1)
    if len(packet_type) < 1:
        return None
    packet_type = packet_type[0]
    payload = sock.recv(length - 1)
    return packet_type, payload

def parse_kexdh_init(payload, label):
    """Parse KEXDH_INIT message."""
    print(f"\n{label}:")
    print(f"  Total bytes: {len(payload)}")
    print(f"  Hex: {payload.hex()}")

    pos = 0
    msg_type = payload[pos]
    print(f"  Message type: {msg_type} (30=KEX_ECDH_INIT)")
    pos += 1

    # Try parsing with algorithm name first (OpenSSH format)
    alg_len = struct.unpack('>I', payload[pos:pos+4])[0]
    if alg_len <= 100 and alg_len > 0:  # Reasonable algorithm name length
        alg_name = payload[pos+4:pos+4+alg_len].decode('ascii', errors='replace')
        print(f"  Algorithm name length: {alg_len}")
        print(f"  Algorithm name: {alg_name}")
        pos += 4 + alg_len

        # Check if next 4 bytes look like reserved length (should be 4)
        reserved_len = struct.unpack('>I', payload[pos:pos+4])[0]
        if reserved_len == 4:
            print(f"  Reserved length: {reserved_len}")
            pos += 4

            # Parse public key
            pub_len = struct.unpack('>I', payload[pos:pos+4])[0]
            print(f"  Public key length: {pub_len}")
            pos += 4
            if pos + pub_len <= len(payload):
                pub_key = payload[pos:pos+pub_len]
                print(f"  Public key point format: 0x{pub_key[0]:02x}")
                print(f"  Public key hex: {pub_key.hex()}")
            return

    # Try parsing without algorithm name (RFC 5656 format)
    reserved_len = struct.unpack('>I', payload[pos:pos+4])[0]
    if reserved_len == 4:
        print(f"  Reserved length: {reserved_len}")
        pos += 4

        pub_len = struct.unpack('>I', payload[pos:pos+4])[0]
        print(f"  Public key length: {pub_len}")
        pos += 4
        if pos + pub_len <= len(payload):
            pub_key = payload[pos:pos+pub_len]
            print(f"  Public key point format: 0x{pub_key[0]:02x}")
            print(f"  Public key hex: {pub_key.hex()}")

# Connect to server
sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
sock.settimeout(5)
sock.connect(('localhost', 2222))

# Read version
version = b''
while b'\n' not in version:
    version += sock.recv(1)
print(f"Server version: {version.strip()}")

# Send our version
sock.send(b'SSH-2.0-test\n')

# Read server KEXINIT
pkt = read_packet(sock)
if pkt:
    msg_type, payload = pkt
    print(f"Server KEXINIT type: {msg_type}")

    # Parse kex_algorithms
    kex_len = struct.unpack('>I', payload[17:21])[0]
    kex_algs = payload[21:21+kex_len].decode('ascii')
    print(f"Server kex_algorithms: {kex_algs}")

    # Send our KEXINIT
    cookie = os.urandom(16)
    kex_algs_client = b'ecdh-sha2-nistp256,curve25519-sha256'
    hostkey_algs = b'ssh-ed25519'
    c2s_cipher = b'aes128-gcm@openssh.com'
    s2c_cipher = b'aes128-gcm@openssh.com'
    c2s_mac = b'hmac-sha2-256'
    s2c_mac = b'hmac-sha2-256'
    c2s_comp = b'none'
    s2c_comp = b'none'
    c2s_lang = b''
    s2c_lang = b''

    kexinit = bytearray([20])  # message type
    kexinit += cookie
    kexinit += struct.pack('>I', len(kex_algs_client)) + kex_algs_client
    kexinit += struct.pack('>I', len(hostkey_algs)) + hostkey_algs
    kexinit += struct.pack('>I', len(c2s_cipher)) + c2s_cipher
    kexinit += struct.pack('>I', len(s2c_cipher)) + s2c_cipher
    kexinit += struct.pack('>I', len(c2s_mac)) + c2s_mac
    kexinit += struct.pack('>I', len(s2c_mac)) + s2c_mac
    kexinit += struct.pack('>I', len(c2s_comp)) + c2s_comp
    kexinit += struct.pack('>I', len(s2c_comp)) + s2c_comp
    kexinit += struct.pack('>I', len(c2s_lang)) + c2s_lang
    kexinit += struct.pack('>I', len(s2c_lang)) + s2c_lang
    kexinit += bytes([0])  # first_kex_packet_follows
    kexinit += bytes([0, 0, 0, 0])  # reserved

    # Send KEXINIT
    sock.send(struct.pack('>I', len(kexinit) + 1) + bytes([len(kexinit)]) + bytes(kexinit))
    print(f"Sent KEXINIT, length: {len(kexinit)}")

    # Wait for KEXDH_INIT from server
    pkt = read_packet(sock)
    if pkt:
        msg_type, payload = pkt
        parse_kexdh_init(payload, "Server KEXDH_INIT")

        # Now send our KEXDH_INIT with algorithm name
        alg_name = b'ecdh-sha2-nistp256'
        dummy_pub = bytes([0x04]) + os.urandom(32) + os.urandom(32)
        our_kexdh_init = bytearray([30])  # message type
        our_kexdh_init += struct.pack('>I', len(alg_name)) + alg_name
        our_kexdh_init += struct.pack('>I', 4) + bytes(4)  # reserved
        our_kexdh_init += struct.pack('>I', len(dummy_pub)) + dummy_pub

        parse_kexdh_init(bytes(our_kexdh_init), "Our KEXDH_INIT")

        # Send KEXDH_INIT
        sock.send(struct.pack('>I', len(our_kexdh_init) + 1) + bytes([len(our_kexdh_init)]) + bytes(our_kexdh_init))
        print(f"Sent KEXDH_INIT, length: {len(our_kexdh_init)}")

        # Read server KEXDH_REPLY
        pkt = read_packet(sock)
        if pkt:
            msg_type, payload = pkt
            print(f"\nServer KEXDH_REPLY type: {msg_type}")
            print(f"Server KEXDH_REPLY length: {len(payload)}")
        else:
            print("No KEXDH_REPLY received")
    else:
        print("No KEXDH_INIT received")

sock.close()
print("\nDone")