#!/usr/bin/env python3
"""Parse SSH KEXINIT packet."""

import sys

def parse_kexinit(data):
    """Parse SSH KEXINIT packet."""
    pos = 0
    msg_type = data[pos]
    pos += 1
    print(f"Message type: {msg_type} (SSH_MSG_KEXINIT)")

    cookie = data[pos:pos+16]
    pos += 16
    print(f"Cookie: {cookie.hex()}")

    # KEX algorithms
    kex_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    kex_algos = data[pos:pos+kex_len].decode('utf-8', errors='replace')
    pos += kex_len
    print(f"\nKEX algorithms ({kex_len} bytes):")
    for algo in kex_algos.split(','):
        print(f"  - {algo}")

    # Host key algorithms
    hk_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    hk_algos = data[pos:pos+hk_len].decode('utf-8', errors='replace')
    pos += hk_len
    print(f"\nHost key algorithms ({hk_len} bytes):")
    for algo in hk_algos.split(','):
        print(f"  - {algo}")

    # Cipher client to server
    cc_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    cc_algos = data[pos:pos+cc_len].decode('utf-8', errors='replace')
    pos += cc_len
    print(f"\nCipher client->server ({cc_len} bytes):")
    for algo in cc_algos.split(','):
        print(f"  - {algo}")

    # Cipher server to client
    sc_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    sc_algos = data[pos:pos+sc_len].decode('utf-8', errors='replace')
    pos += sc_len
    print(f"\nCipher server->client ({sc_len} bytes):")
    for algo in sc_algos.split(','):
        print(f"  - {algo}")

    # MAC client to server
    mc_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    mc_algos = data[pos:pos+mc_len].decode('utf-8', errors='replace')
    pos += mc_len
    print(f"\nMAC client->server ({mc_len} bytes):")
    for algo in mc_algos.split(','):
        print(f"  - {algo}")

    # MAC server to client
    ms_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    ms_algos = data[pos:pos+ms_len].decode('utf-8', errors='replace')
    pos += ms_len
    print(f"\nMAC server->client ({ms_len} bytes):")
    for algo in ms_algos.split(','):
        print(f"  - {algo}")

    # Compression
    comp_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    comp_algos = data[pos:pos+comp_len].decode('utf-8', errors='replace')
    pos += comp_len
    print(f"\nCompression ({comp_len} bytes): {comp_algos}")

    # Languages
    lang_len = int.from_bytes(data[pos:pos+4], 'big')
    pos += 4
    lang_algos = data[pos:pos+lang_len].decode('utf-8', errors='replace')
    pos += lang_len
    print(f"\nLanguages ({lang_len} bytes): {lang_algos}")

    # First kex packet follows
    first_kex = data[pos]
    print(f"\nFirst kex packet follows: {first_kex}")

if __name__ == '__main__':
    # Capture from server
    import socket
    sock = socket.create_connection(('localhost', 2222), timeout=5)
    sock.settimeout(2.0)

    # Read server banner
    banner = b''
    while True:
        chunk = sock.recv(1)
        if not chunk:
            break
        banner += chunk
        if chunk == b'\n':
            break
    print(f"[SERVER] Banner: {banner.decode().strip()}")

    # Send client banner
    client_banner = b'SSH-2.0-LegoFlow\r\n'
    sock.sendall(client_banner)

    # Read server response
    resp = b''
    while True:
        chunk = sock.recv(1)
        if not chunk:
            break
        resp += chunk
        if chunk == b'\n':
            break
    print(f"[SERVER] Response: {resp.decode().strip()}")

    # Read KEXINIT
    kexinit = b''
    try:
        while True:
            chunk = sock.recv(1)
            if not chunk:
                break
            kexinit += chunk
            if len(kexinit) >= 1100:
                break
    except socket.timeout:
        pass

    print(f"\n[KEXINIT] Total length: {len(kexinit)} bytes")
    print(f"[KEXINIT] First 50 bytes hex: {kexinit[:50].hex()}")

    parse_kexinit(kexinit)
    sock.close()
