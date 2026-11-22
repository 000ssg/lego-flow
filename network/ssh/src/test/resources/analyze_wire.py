#!/usr/bin/env python3
"""Analyze SSH wire traffic for AES-GCM interop debugging."""
import struct

def analyze_packet(hex_str, label):
    """Analyze an SSH packet from hex string."""
    data = bytes.fromhex(hex_str.replace(' ', ''))
    if len(data) < 4:
        print(f"{label}: too short")
        return
    pkt_len = struct.unpack('>I', data[:4])[0]
    print(f"{label}:")
    print(f"  Total bytes: {len(data)}")
    print(f"  Prefix: {data[:4].hex()}")
    print(f"  packetLength: {pkt_len}")
    print(f"  Expected wire: {4 + pkt_len + 16} (with 16-byte GCM tag)")
    print(f"  Actual wire: {len(data)}")
    if len(data) >= 8:
        print(f"  First 8 bytes: {data[:8].hex()}")
    print()

# Client sends SERVICE_REQUEST
client_send = "00 00 00 20 80 fc 86 b1 79 c4 7d ec c4 bc a7 64 7d 67 90 b8 97 3e 59 55 d6 c6 5c 1d e6 03 2c a0 ee 03 05 a4 12 b4 d1 1c 14 84 5f 47 18 62 97 c0 54 70 d9 d3"
analyze_packet(client_send, "Client SERVICE_REQUEST")

# Server response (what client reads)
server_recv = "00 00 01 30 0a d8 e8 10 31 86 37 84 44 34 53 3a 2a 18 45 f3 eb a0 5e 23 3c 72 c7 2d 52 84 07 e7 8d 42 52 4b c7 d4 44 f5 b1 58 a6 82 06 47 5a 9b 0f fc 12 1a ff e9 03 30 50 ca 98 88 94 5f 92 bc"
analyze_packet(server_recv, "Server response (client reads)")

# SSH message types
MSG_TYPES = {
    1: "DISCONNECT",
    2: "IGNORE",
    3: "UNIMPLEMENTED",
    4: "DEBUG",
    5: "SERVICE_REQUEST",
    6: "SERVICE_ACCEPT",
    10: "USERAUTH_BANNER",
    20: "KEXINIT",
    21: "NEWKEYS",
    30: "KEX_ECDH_INIT",
    31: "KEX_ECDH_REPLY",
}

# First byte after prefix
first_byte = 0x0A
print(f"First byte after prefix: 0x{first_byte:02X} = {MSG_TYPES.get(first_byte, 'UNKNOWN')}")
print()

# The server is sending SSH_MSG_USERAUTH_BANNER (10)
# But we expect SERVICE_ACCEPT (6)
# Let me check if the server is sending multiple packets

# Actually, let me check if the server is sending a banner first
# OpenSSH can send a banner before SERVICE_ACCEPT

print("Analysis:")
print("The server is sending SSH_MSG_USERAUTH_BANNER (10) instead of SERVICE_ACCEPT (6).")
print("This is unexpected - OpenSSH should send SERVICE_ACCEPT after SERVICE_REQUEST.")
print()
print("Possible explanations:")
print("1. Server is configured to send a banner")
print("2. Server is sending multiple packets in one read")
print("3. There is a cipher/mode mismatch causing corruption")
