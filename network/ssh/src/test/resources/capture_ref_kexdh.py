#!/usr/bin/env python3
"""
Capture reference SSH client's KEXDH_INIT by using a local proxy.
"""
import socket
import threading
import subprocess
import sys
import struct

def run_proxy(server_host, server_port, client_port):
    """Proxy that captures KEXDH_INIT from client."""
    server_socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server_socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server_socket.bind(('127.0.0.1', client_port))
    server_socket.listen(1)
    
    print(f"[PROXY] Listening on port {client_port}")
    
    client_conn = None
    server_conn = None
    
    def handle_client():
        nonlocal client_conn, server_conn
        client_conn, addr = server_socket.accept()
        print(f"[PROXY] Client connected")
        
        # Connect to real server
        server_conn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_conn.connect((server_host, server_port))
        
        # Read server version
        server_version = b''
        while not server_version.endswith(b'\r\n'):
            server_version += server_conn.recv(1)
        print(f"[PROXY] Server version: {server_version.decode()}")
        
        # Send to client
        client_conn.sendall(server_version)
        
        # Read client version
        client_version = b''
        while not client_version.endswith(b'\r\n'):
            client_version += client_conn.recv(1)
        print(f"[PROXY] Client version: {client_version.decode()}")
        
        # Send to server
        server_conn.sendall(client_version)
        
        # Read server KEXINIT
        pkt_len_bytes = recv_exact(server_conn, 4)
        pkt_len = struct.unpack('>I', pkt_len_bytes)[0]
        pkt_data = recv_exact(server_conn, pkt_len)
        server_kex = pkt_len_bytes + pkt_data
        print(f"[PROXY] Server KEXINIT: {len(server_kex)} bytes")
        
        # Send to client
        client_conn.sendall(server_kex)
        
        # Read client KEXINIT
        pkt_len_bytes = recv_exact(client_conn, 4)
        pkt_len = struct.unpack('>I', pkt_len_bytes)[0]
        pkt_data = recv_exact(client_conn, pkt_len)
        client_kex = pkt_len_bytes + pkt_data
        print(f"[PROXY] Client KEXINIT: {len(client_kex)} bytes")
        print(f"[PROXY] Client KEXINIT hex: {client_kex.hex()}")
        
        # Send to server
        server_conn.sendall(client_kex)
        
        # Read client KEXDH_INIT
        pkt_len_bytes = recv_exact(client_conn, 4)
        pkt_len = struct.unpack('>I', pkt_len_bytes)[0]
        pkt_data = recv_exact(client_conn, pkt_len)
        client_kexdh = pkt_len_bytes + pkt_data
        print(f"[PROXY] Client KEXDH_INIT: {len(client_kexdh)} bytes")
        print(f"[PROXY] Client KEXDH_INIT hex: {client_kexdh.hex()}")
        
        # Send to server
        server_conn.sendall(client_kexdh)
        
        # Read server KEXDH_REPLY
        pkt_len_bytes = recv_exact(server_conn, 4)
        pkt_len = struct.unpack('>I', pkt_len_bytes)[0]
        pkt_data = recv_exact(server_conn, pkt_len)
        server_reply = pkt_len_bytes + pkt_data
        print(f"[PROXY] Server KEXDH_REPLY: {len(server_reply)} bytes")
        print(f"[PROXY] Server KEXDH_REPLY hex: {server_reply.hex()}")
        
        # Send to client
        client_conn.sendall(server_reply)
        
        # Now relay everything
        import select
        while True:
            readable, _, _ = select.select([client_conn, server_conn], [], [], 0.1)
            if client_conn in readable:
                data = client_conn.recv(4096)
                if not data:
                    break
                server_conn.sendall(data)
            if server_conn in readable:
                data = server_conn.recv(4096)
                if not data:
                    break
                client_conn.sendall(data)
        
        client_conn.close()
        server_conn.close()
    
    t = threading.Thread(target=handle_client)
    t.start()
    return t

def recv_exact(sock, n):
    data = b''
    while len(data) < n:
        chunk = sock.recv(n - len(data))
        if not chunk:
            break
        data += chunk
    return data

if __name__ == '__main__':
    proxy_port = 2224
    t = run_proxy('localhost', 2222, proxy_port)
    
    # Run SSH client through proxy
    result = subprocess.run(
        ['ssh', '-v', '-o', 'StrictHostKeyChecking=no', '-o', 'UserKnownHostsFile=/dev/null',
         '-o', 'KexAlgorithms=curve25519-sha256', '-p', str(proxy_port),
         'legoflow@localhost', 'echo test'],
        capture_output=True, text=True, timeout=10
    )
    
    t.join(timeout=5)
    print("\nSSH client output:")
    print(result.stdout)
    print(result.stderr)
