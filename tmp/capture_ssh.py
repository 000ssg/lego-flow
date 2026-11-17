#!/usr/bin/env python3
"""Capture SSH wire bytes from standard OpenSSH client."""

import socket
import struct
import sys

def capture_ssh_client():
    """Connect to OpenSSH server and capture wire bytes."""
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
    print(f"[CLIENT] Sent: {client_banner.decode().strip()}")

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

    # Read remaining data (KEXINIT from server)
    print("\n[CAPTURE] Reading KEXINIT from server...")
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
    print(f"[SERVER] KEXINIT: {len(kexinit)} bytes")
    print(f"[SERVER] KEXINIT hex: {kexinit[:50].hex()}...")

    # Try to read KEXDH_INIT from client (should have been sent before)
    # Actually, let's just close and report
    sock.close()
    print("\n[RESULT] Connection closed")

if __name__ == '__main__':
    capture_ssh_client()
