#!/usr/bin/env python3
"""Capture SSH KEXDH_INIT from standard OpenSSH client."""
import socket
import sys
import time

def capture_ssh():
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.connect(('localhost', 2222))
    sock.settimeout(5)

    # Read version
    version = b''
    while b'\n' not in version:
        chunk = sock.recv(1)
        if not chunk:
            break
        version += chunk
    print(f"Server version: {version.decode().strip()}")

    # Send KEXINIT - need to match our implementation
    # First, let's capture what OpenSSH sends
    print("Now run: ssh -vvv -p 2222 legoflow@localhost echo test")
    print("And capture the send/receive packets")

    sock.close()

if __name__ == '__main__':
    capture_ssh()
