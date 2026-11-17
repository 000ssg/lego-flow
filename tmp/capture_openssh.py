#!/usr/bin/env python3
"""Capture SSH wire bytes from standard OpenSSH client using strace."""

import subprocess
import re
import struct

def capture_openssh_client():
    """Capture wire bytes from standard OpenSSH client."""
    # Use strace to capture system calls
    cmd = ['strace', '-f', '-e', 'trace=write,read', '-s', '256',
           'ssh', '-v', '-o', 'StrictHostKeyChecking=no',
           '-o', 'ConnectTimeout=5',
           '-p', '2222', 'legoflow@localhost', 'echo connected']

    result = subprocess.run(cmd, capture_output=True, text=True, timeout=10)

    # Parse output to find write/read calls
    output = result.stderr
    lines = output.split('\n')

    print("=" * 80)
    print("CAPTURED SSH WIRE BYTES")
    print("=" * 80)

    # Find version exchange
    for i, line in enumerate(lines):
        if 'write' in line and 'SSH-2.0' in line:
            print(f"\n[VERSION] Client sent: {line.strip()}")
        if 'read' in line and 'SSH-2.0' in line:
            print(f"[VERSION] Server responded: {line.strip()}")

    # Find KEXINIT
    for i, line in enumerate(lines):
        if 'write' in line and 'MSG_KEXINIT' in line:
            print(f"\n[KEXINIT] Client sent KEXINIT")
        if 'read' in line and 'MSG_KEXINIT' in line:
            print(f"[KEXINIT] Server responded with KEXINIT")

    # Find KEX_ECDH_INIT
    for i, line in enumerate(lines):
        if 'write' in line and 'MSG_KEX_ECDH_INIT' in line:
            print(f"\n[KEX_ECDH] Client sent KEX_ECDH_INIT")
        if 'read' in line and 'MSG_KEX_ECDH_REPLY' in line:
            print(f"[KEX_ECDH] Server responded with KEX_ECDH_REPLY")

    print("\n" + "=" * 80)

if __name__ == '__main__':
    capture_openssh_client()
