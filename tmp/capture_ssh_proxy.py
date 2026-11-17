#!/usr/bin/env python3
"""Capture SSH wire bytes from standard OpenSSH client using socket proxy."""

import socket
import threading
import struct
import sys

def parse_ssh_packet(data, offset=0):
    """Parse SSH packet and return message type and packet info."""
    if offset + 4 > len(data):
        return None
    pkt_len = struct.unpack('>I', data[offset:offset+4])[0]
    if offset + 4 + pkt_len + 1 > len(data):
        return None
    pad_len = data[offset+4]
    msg_type = data[offset+5]
    return {
        'pkt_len': pkt_len,
        'pad_len': pad_len,
        'msg_type': msg_type,
        'total': 4 + pkt_len + 1
    }

def capture_client_to_server(local_port, remote_port):
    """Capture traffic from client to server."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(('127.0.0.1', local_port))
        s.listen(1)
        print(f"Proxy listening on port {local_port}")
        
        conn, addr = s.accept()
        print(f"Client connected from {addr}")
        
        # Connect to real server
        server_conn = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_conn.connect(('127.0.0.1', remote_port))
        print(f"Connected to server on port {remote_port}")
        
        buffers = {'c2s': b'', 's2c': b''}
        stop_event = threading.Event()
        
        def relay(src, dst, direction):
            while not stop_event.is_set():
                try:
                    data = src.recv(4096)
                    if not data:
                        break
                    buffers[direction] += data
                    dst.sendall(data)
                    print(f"[{direction}] Sent {len(data)} bytes")
                except:
                    break
        
        def t2s():
            relay(conn, server_conn, 'c2s')
        
        def s2t():
            relay(server_conn, conn, 's2c')
        
        t1 = threading.Thread(target=t2s)
        t2 = threading.Thread(target=s2t)
        t1.start()
        t2.start()
        
        # Wait for connection to close
        t1.join()
        t2.join()
        
        print("\n=== Captured Traffic ===")
        print(f"Client->Server: {len(buffers['c2s'])} bytes")
        print(f"Server->Client: {len(buffers['s2c'])} bytes")
        
        # Parse packets
        print("\n--- Client->Server Packets ---")
        offset = 0
        while offset < len(buffers['c2s']):
            pkt = parse_ssh_packet(buffers['c2s'], offset)
            if not pkt:
                break
            print(f"  pkt_len={pkt['pkt_len']}, pad_len={pkt['pad_len']}, msg_type={pkt['msg_type']}")
            offset += pkt['total']
        
        print("\n--- Server->Client Packets ---")
        offset = 0
        while offset < len(buffers['s2c']):
            pkt = parse_ssh_packet(buffers['s2c'], offset)
            if not pkt:
                break
            print(f"  pkt_len={pkt['pkt_len']}, pad_len={pkt['pad_len']}, msg_type={pkt['msg_type']}")
            offset += pkt['total']

if __name__ == '__main__':
    # Use a high port to avoid conflicts
    capture_client_to_server(2223, 2222)
