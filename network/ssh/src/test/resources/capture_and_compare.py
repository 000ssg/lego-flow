#!/usr/bin/env python3
"""
Capture and compare wire bytes from reference SSH client vs our implementation.
"""
import socket
import threading
import struct
import sys
import json

captured = {}
lock = threading.Lock()

def capture_direction(label, client_conn, server_conn):
    """Capture traffic in one direction."""
    try:
        while True:
            data = client_conn.recv(4096)
            if not data:
                break
            with lock:
                captured.setdefault(label, []).append(data)
            server_conn.sendall(data)
    except:
        pass
    finally:
        client_conn.close()

def run_proxy(port, server_host, server_port):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(('127.0.0.1', port))
    server.listen(1)
    print(f'Proxy listening on port {port}', flush=True)
    
    try:
        client_conn, _ = server.accept()
        server_conn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_conn.connect((server_host, server_port))
        
        t1 = threading.Thread(target=capture_direction, args=('client->server', client_conn, server_conn))
        t2 = threading.Thread(target=capture_direction, args=('server->client', client_conn, server_conn))
        
        t1.start()
        t2.start()
        
        t1.join()
        t2.join()
    finally:
        server.close()
        server_conn.close()

if __name__ == '__main__':
    port = int(sys.argv[1])
    run_proxy(port, '127.0.0.1', 2222)
