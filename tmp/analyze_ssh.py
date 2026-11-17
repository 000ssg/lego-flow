import struct
import sys

def read_name_list(data, pos):
    length = struct.unpack('>I', data[pos:pos+4])[0]
    pos += 4
    names = data[pos:pos+length].decode('ascii', errors='replace').split(',')
    pos += length
    return names, pos

def parse_ssh_packets(data):
    packets = []
    offset = 0
    while offset < len(data) - 4:
        pkt_len = struct.unpack('>I', data[offset:offset+4])[0]
        if pkt_len > 35000 or offset + 5 + pkt_len > len(data):
            offset += 1
            continue
        pad_len = data[offset+4]
        msg_type = data[offset+5]
        payload = data[offset+6:offset+5+pkt_len]
        packets.append({
            'offset': offset,
            'len': pkt_len,
            'pad_len': pad_len,
            'type': msg_type,
            'payload': payload
        })
        offset += 5 + pkt_len + pad_len
    return packets

try:
    with open('/tmp/ssh_kex.pcap', 'rb') as f:
        data = f.read()
    print(f"Total data: {len(data)} bytes\n")
    
    packets = parse_ssh_packets(data)
    print(f"Found {len(packets)} packets\n")
    
    for i, pkt in enumerate(packets):
        print(f"=== Packet {i} at offset {pkt['offset']} ===")
        print(f"Type: {pkt['type']}, Length: {pkt['len']}, Pad: {pkt['pad_len']}")
        print(f"First 50 bytes: {pkt['payload'][:50].hex()}")
        
        if pkt['type'] == 20:  # KEXINIT
            payload = pkt['payload']
            pos = 16  # skip cookie
            kex, pos = read_name_list(payload, pos)
            print(f"KEX ({len(kex)}): {kex[:5]}...")
            
            hostkey, pos = read_name_list(payload, pos)
            print(f"Host key ({len(hostkey)}): {hostkey[:3]}...")
            
            cipher_c2s, pos = read_name_list(payload, pos)
            print(f"Cipher C->S ({len(cipher_c2s)}): {cipher_c2s[:3]}...")
            
            cipher_s2c, pos = read_name_list(payload, pos)
            print(f"Cipher S->C ({len(cipher_s2c)}): {cipher_s2c[:3]}...")
        
        elif pkt['type'] == 30:  # KEX_ECDH_INIT
            payload = pkt['payload']
            pubkey_len = struct.unpack('>I', payload[1:5])[0]
            print(f"Public key length: {pubkey_len}")
            print(f"Public key first bytes: {payload[5:25].hex()}")
        
        print()
        
except FileNotFoundError:
    print("No pcap file found")
except Exception as e:
    print(f"Error: {e}")
    import traceback
    traceback.print_exc()
