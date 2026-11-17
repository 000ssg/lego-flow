#!/usr/bin/env python3
"""Capture SSH wire bytes from standard OpenSSH client with detailed parsing."""

import subprocess
import re
import struct
import sys

def parse_ssh_packet(data, offset=0):
    """Parse a single SSH packet from raw data."""
    if offset + 4 > len(data):
        return None, offset
    
    packet_length = struct.unpack('>I', data[offset:offset+4])[0]
    offset += 4
    
    if offset + packet_length > len(data):
        return None, offset
    
    padding_length = data[offset]
    offset += 1
    
    msg_type = data[offset]
    offset += 1
    
    payload = data[offset:offset+packet_length-1-padding_length]
    offset += packet_length - 1  # Skip payload (excluding padding_length)
    offset += padding_length  # Skip padding
    
    return {
        'length': packet_length,
        'padding_length': padding_length,
        'msg_type': msg_type,
        'payload': payload,
        'total': 4 + packet_length
    }, offset

def capture_ssh_client():
    """Capture wire bytes from standard OpenSSH client."""
    print("=== Capturing OpenSSH client wire bytes ===")
    
    # Run ssh with verbose output and capture stderr
    proc = subprocess.Popen(
        ['ssh', '-v', '-o', 'StrictHostKeyChecking=no', 
         '-o', 'ConnectTimeout=5', '-p', '2222', 
         'legoflow@localhost', 'echo connected'],
        stderr=subprocess.PIPE,
        stdout=subprocess.PIPE
    )
    
    # Get verbose output
    stderr, stdout = proc.communicate(timeout=10)
    stderr_str = stderr.decode('utf-8', errors='replace')
    
    # Parse verbose output for key exchange info
    print("\n--- Key Exchange Info ---")
    for line in stderr_str.split('\n'):
        if 'kex:' in line or 'expecting' in line or 'NEWKEYS' in line or 'KEXINIT' in line:
            print(line.strip())
    
    return stderr_str

def main():
    capture_ssh_client()

if __name__ == '__main__':
    main()
