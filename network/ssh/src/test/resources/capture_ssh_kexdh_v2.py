#!/usr/bin/env python3
"""Capture KEXDH_INIT from standard SSH client using tcpdump."""
import subprocess
import socket
import struct
import threading
import time
import os

def read_packet(sock):
    """Read SSH packet."""
    header = sock.recv(4)
    if len(header) < 4:
        return None
    length = struct.unpack('>I', header[:4])[0]
    padding_len = struct.unpack('>I', header[4:])[0]
    packet_length = length + 1 + padding_len
    payload = sock.recv(packet_length)
    if len(payload) < packet_length:
        return None
    return {
        'length': length,
        'padding_len': padding_len,
        'payload_length': packet_length,
        'payload': payload,
        'type': payload[0]
    }

def capture_packets():
    """Capture packets using tcpdump."""
    # Run tcpdump in background
    pcap_file = '/tmp/ssh_kex.pcap'
    if os.path.exists(pcap_file):
        os.remove(pcap_file)

    proc = subprocess.Popen(
        ['tcpdump', '-i', 'lo', '-w', pcap_file, 'port 2222', '-c', '10'],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE
    )

    # Give tcpdump time to start
    time.sleep(0.5)

    # Connect and do SSH handshake
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.connect(('localhost', 2222))
    sock.settimeout(5)

    # Read version
    version = b''
    while b'\n' not in version:
        version += sock.recv(1)

    # Read server KEXINIT
    pkt = read_packet(sock)
    if not pkt:
        print("Failed to read server KEXINIT")
        proc.kill()
        return

    # Send client KEXINIT (minimal)
    client_kex = bytearray([20])  # MSG_KEXINIT
    client_kex += os.urandom(16)  # cookie
    client_kex += b'ecdh-sha2-nistp256'
    client_kex += b'ssh-ed25519'
    client_kex += b'aes128-gcm@openssh.com'
    client_kex += b'aes128-gcm@openssh.com'
    client_kex += b'none'
    client_kex += b'none'
    client_kex += b''
    client_kex += b''
    client_kex += b'\x00'  # firstKexPacketFollows
    client_kex += os.urandom(60)  # padding to 368 bytes

    payload_bytes = bytes(client_kex)
    sock.send(struct.pack('>I', len(payload_bytes)) + payload_bytes)

    # Read server KEXDH_REPLY
    pkt = read_packet(sock)
    if pkt:
        print(f"Server KEXDH_REPLY: type={pkt['type']}, len={pkt['length']}")
        print(f"Server KEXDH_REPLY hex: {pkt['payload'].hex(' ')}")

    # Send SSH2_MSG_NEWKEYS
    newkeys = bytearray([21])
    newkeys += os.urandom(16)  # padding
    payload_bytes = bytes(newkeys)
    sock.send(struct.pack('>I', len(payload_bytes)) + payload_bytes)

    sock.close()
    time.sleep(1)
    proc.kill()

    # Parse pcap
    if os.path.exists(pcap_file):
        result = subprocess.run(
            ['tcpdump', '-r', pcap_file, '-X'],
            capture_output=True,
            text=True
        )
        print("\nCaptured packets:")
        print(result.stdout)

if __name__ == '__main__':
    capture_packets()
