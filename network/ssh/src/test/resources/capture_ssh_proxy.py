#!/usr/bin/env python3
"""
Capture exact wire bytes from reference SSH client using a local proxy.
"""
import socket
import threading
import struct
import sys

captured_packets = []

def capture_client_direction(client_conn, server_conn):
    """Capture client -> server traffic."""
    try:
        while True:
            data = client_conn.recv(4096)
            if not data:
                break
            captured_packets.append(('client->server', data))
            server_conn.sendall(data)
    except:
        pass
    finally:
        client_conn.close()

def capture_server_direction(client_conn, server_conn):
    """Capture server -> client traffic."""
    try:
        while True:
            data = server_conn.recv(4096)
            if not data:
                break
            captured_packets.append(('server->client', data))
            client_conn.sendall(data)
    except:
        pass
    finally:
        server_conn.close()

def run_proxy(port, server_host, server_port):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(('127.0.0.1', port))
    server.listen(1)
    print(f'Proxy listening on port {port}', flush=True)
    
    try:
        client_conn, client_addr = server.accept()
        print(f'Client connected from {client_addr}', flush=True)
        
        server_conn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_conn.connect((server_host, server_port))
        print(f'Connected to server {server_host}:{server_port}', flush=True)
        
        t1 = threading.Thread(target=capture_client_direction, args=(client_conn, server_conn))
        t2 = threading.Thread(target=capture_server_direction, args=(client_conn, server_conn))
        
        t1.start()
        t2.start()
        
        t1.join()
        t2.join()
        
        print(f'Total packets captured: {len(captured_packets)}', flush=True)
        
        # Output all captured packets
        for direction, data in captured_packets:
            hex_str = ' '.join(f'{b:02x}' for b in data)
            print(f'{direction}: len={len(data)} hex={hex_str}', flush=True)
            
    except Exception as e:
        print(f'Proxy error: {e}', flush=True)
    finally:
        server.close()

if __name__ == '__main__':
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 2223
    run_proxy(port, '127.0.0.1', 2222)
