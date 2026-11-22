#!/usr/bin/env python3
"""
SSH wire capture proxy: captures encrypted packets between client and server.
Run: python3 capture_ssh.py
Then connect: ssh -p 2223 legoflow@localhost
"""
import socket
import threading
import sys
import struct
from Crypto.Cipher import AES
from Crypto.Util import Counter

# OpenSSH AES-GCM nonce: fixed_iv(8) || (initial_counter + seq)(4 bytes BE)
# But OpenSSH increments IV by 1 for each packet via EVP_CTRL_GCM_IV_GEN
# So the nonce for seq N is: fixed_iv(8) || (initial_counter + N)(4 bytes BE)
# Wait - let me check the actual behavior

def make_nonce(fixed_iv, initial_counter, seq):
    """OpenSSH nonce construction"""
    # OpenSSH cipher.c: EVP_CTRL_GCM_IV_GEN increments IV by 1
    # So seq=0 uses initial_counter+1, seq=1 uses initial_counter+2
    counter = initial_counter + seq + 1
    return fixed_iv + struct.pack('>I', counter)

def make_nonce_v2(fixed_iv, initial_counter, seq):
    """Alternative: maybe seq starts at 1, not 0?"""
    counter = initial_counter + seq
    return fixed_iv + struct.pack('>I', counter)

def parse_packet(data):
    """Parse SSH wire packet: [pktLen:4][encrypted_data][tag:16]"""
    if len(data) < 4:
        return None
    pkt_len = struct.unpack('>I', data[:4])[0]
    encrypted = data[4:-16] if len(data) > 20 else data[4:]
    tag = data[-16:] if len(data) > 20 else b''
    return pkt_len, encrypted, tag

def main():
    server_host = 'localhost'
    server_port = 2222
    proxy_port = 2223

    print(f"[PROXY] Starting on port {proxy_port}, forwarding to {server_host}:{server_port}")

    # We'll capture raw bytes and print them
    captured = {'c2s': [], 's2c': []}

    def handle_client(client_sock):
        print(f"[PROXY] Client connected")
        try:
            # Read server banner
            banner = b''
            while not banner.endswith(b'\r\n'):
                banner += client_sock.recv(1)
            print(f"[PROXY] Server banner: {banner.decode().strip()}")

            # Send our banner
            client_sock.sendall(b'SSH-2.0-OpenSSH_10.3\r\n')

            # Read client KEXINIT
            client_data = b''
            while len(client_data) < 4:
                client_data += client_sock.recv(4 - len(client_data))
            pkt_len = struct.unpack('>I', client_data[:4])[0]
            while len(client_data) < 4 + pkt_len:
                client_data += client_sock.recv(4 + pkt_len - len(client_data))

            print(f"[PROXY] Client KEXINIT: {len(client_data)} bytes")

            # Forward to server
            server_sock = socket.create_connection((server_host, server_port))
            server_sock.settimeout(10)

            # Read server KEXINIT
            server_data = b''
            while len(server_data) < 4:
                server_data += server_sock.recv(4 - len(server_data))
            server_pkt_len = struct.unpack('>I', server_data[:4])[0]
            while len(server_data) < 4 + server_pkt_len:
                server_data += server_sock.recv(4 + server_pkt_len - len(server_data))

            print(f"[PROXY] Server KEXINIT: {len(server_data)} bytes")

            # Forward server KEXINIT to client
            client_sock.sendall(server_data)

            # Now perform KEX manually...
            # This is getting complex. Let's just forward everything and capture.
            print(f"[PROXY] KEX done, now forwarding encrypted traffic...")

            # Forward client -> server
            while True:
                data = client_sock.recv(65536)
                if not data:
                    break
                server_sock.sendall(data)
                captured['c2s'].append(data)
                print(f"[CAPTURE] C2S: {len(data)} bytes, first8={data[:8].hex()}")

            # Forward server -> client
            while True:
                data = server_sock.recv(65536)
                if not data:
                    break
                client_sock.sendall(data)
                captured['s2c'].append(data)
                print(f"[CAPTURE] S2C: {len(data)} bytes, first8={data[:8].hex()}")

        except Exception as e:
            print(f"[PROXY] Error: {e}")
        finally:
            client_sock.close()
            server_sock.close()

    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(('', proxy_port))
    server.listen(1)
    print(f"[PROXY] Listening on port {proxy_port}")

    while True:
        client_sock, addr = server.accept()
        threading.Thread(target=handle_client, args=(client_sock,), daemon=True).start()

if __name__ == '__main__':
    main()
