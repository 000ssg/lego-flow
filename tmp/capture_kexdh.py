#!/usr/bin/env python3
"""Capture exact OpenSSH KEXINIT bytes and replay them."""

import struct
import socket
import sys
import subprocess
import tempfile
import os

def read_ssh_packet(sock):
    """Read one SSH packet from socket."""
    header = b''
    while len(header) < 4:
        chunk = sock.recv(4 - len(header))
        if not chunk:
            return None
        header += chunk
    pkt_len = struct.unpack('>I', header)[0]
    payload = b''
    while len(payload) < pkt_len:
        chunk = sock.recv(pkt_len - len(payload))
        if not chunk:
            return None
        payload += chunk
    return header + payload

def capture_openssh_kexinit():
    """Use OpenSSH client to capture its KEXINIT bytes."""
    # Run ssh with verbose output to a log file
    log_file = tempfile.mktemp(suffix='.log')
    
    # We'll use tcpdump or ssh -G to get the exact bytes
    # For now, let's just try with a proper OpenSSH client
    cmd = [
        'ssh', '-v',
        '-o', 'StrictHostKeyChecking=no',
        '-o', 'UserKnownHostsFile=/dev/null',
        '-p', '2222',
        'legoflow@127.0.0.1',
        'echo hello'
    ]
    
    result = subprocess.run(cmd, capture_output=True, text=True, timeout=5)
    print("OpenSSH client output:")
    print(result.stderr[:2000])
    return result.returncode

def main():
    # First, let's try with a proper OpenSSH client KEXINIT
    # We need to capture the exact bytes
    
    # Method: Use ssh to connect and capture with tcpdump
    print("Attempting to capture OpenSSH KEXINIT...")
    
    # Let's try a different approach: use the server's accepted algorithms
    # and construct a valid KEXINIT
    
    host = '127.0.0.1'
    port = 2222
    
    print(f"Connecting to {host}:{port}...")
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.connect((host, port))
    sock.settimeout(5)
    
    # Read server banner
    banner = b''
    while b'\n' not in banner:
        chunk = sock.recv(1)
        if not chunk:
            break
        banner += chunk
    print(f"Server banner: {banner.decode().strip()}")
    
    # Send OpenSSH-compatible banner
    sock.sendall(b"SSH-2.0-OpenSSH_8.9\r\n")
    
    # Read server KEXINIT
    server_kexinit = read_ssh_packet(sock)
    if not server_kexinit:
        print("ERROR: No server KEXINIT")
        sys.exit(1)
    
    print(f"Server KEXINIT: {len(server_kexinit)} bytes")
    
    # Parse server KEXINIT to extract algorithms
    offset = 5  # Skip pktLen + padLen
    msg_type = server_kexinit[offset]
    offset += 1
    
    cookie = server_kexinit[offset:offset+16]
    offset += 16
    
    def read_name_list(data, off):
        length = struct.unpack('>I', data[off:off+4])[0]
        off += 4
        names = data[off:off+length].decode('utf-8')
        off += length
        return names, off
    
    kex_list, offset = read_name_list(server_kexinit, offset)
    hostkey_list, offset = read_name_list(server_kexinit, offset)
    cipher_c2s, offset = read_name_list(server_kexinit, offset)
    cipher_s2c, offset = read_name_list(server_kexinit, offset)
    mac_c2s, offset = read_name_list(server_kexinit, offset)
    mac_s2c, offset = read_name_list(server_kexinit, offset)
    comp_c2s, offset = read_name_list(server_kexinit, offset)
    comp_s2c, offset = read_name_list(server_kexinit, offset)
    lang_c2s, offset = read_name_list(server_kexinit, offset)
    lang_s2c, offset = read_name_list(server_kexinit, offset)
    
    first_kex_follows = server_kexinit[offset]
    offset += 1
    reserved = server_kexinit[offset:offset+4]
    offset += 4
    
    print(f"Server KEX algorithms: {kex_list}")
    print(f"Server host key: {hostkey_list}")
    print(f"Server cipher C2S: {cipher_c2s}")
    
    # Send our KEXINIT matching server format exactly
    def write_name_list(names):
        return struct.pack('>I', len(names)) + names.encode('utf-8')
    
    payload = bytearray()
    payload.append(20)  # SSH_MSG_KEXINIT
    payload.extend(cookie)
    payload.extend(write_name_list(kex_list))
    payload.extend(write_name_list(hostkey_list))
    payload.extend(write_name_list(cipher_c2s))
    payload.extend(write_name_list(cipher_s2c))
    payload.extend(write_name_list(mac_c2s))
    payload.extend(write_name_list(mac_s2c))
    payload.extend(write_name_list(comp_c2s))
    payload.extend(write_name_list(comp_s2c))
    payload.extend(write_name_list(lang_c2s))
    payload.extend(write_name_list(lang_s2c))
    payload.append(first_kex_follows)
    payload.extend(reserved)
    
    # Pad to 384 bytes payload
    while len(payload) < 384:
        payload.append(0)
    
    pkt_len = 1 + len(payload)
    packet = struct.pack('>I', pkt_len)
    packet += bytes(payload)
    sock.sendall(packet)
    print(f"Sent KEXINIT: {len(packet)} bytes, payload={len(payload)}")
    
    # Read response
    response = read_ssh_packet(sock)
    if not response:
        print("SERVER CLOSED CONNECTION - No response!")
        sys.exit(1)
    
    msg_type = response[5]
    print(f"Server response: {len(response)} bytes, type={msg_type}")
    
    if msg_type == 31:  # KEX_ECDH_REPLY
        print("SUCCESS: Received KEX_ECDH_REPLY!")
    else:
        print(f"Unexpected message type: {msg_type}")

if __name__ == '__main__':
    main()
