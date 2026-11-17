#!/usr/bin/env python3
"""Parse and compare SSH KEXDH_INIT packets."""

def parse_ssh_packet(data):
    """Parse SSH packet from bytes."""
    if len(data) < 4:
        print(f"ERROR: Data too short: {len(data)} bytes")
        return None
    pkt_len = int.from_bytes(data[0:4], 'big')
    if len(data) < pkt_len + 4:
        print(f"ERROR: Data truncated: need {pkt_len + 4}, have {len(data)}")
        return None
    payload = data[4:4+pkt_len]
    if len(payload) < 1:
        print(f"ERROR: Payload too short: {len(payload)} bytes")
        return None
    msg_type = payload[0]
    
    # Parse based on message type
    result = {
        'pkt_len': pkt_len,
        'msg_type': msg_type,
        'msg_name': get_msg_name(msg_type),
        'payload_hex': payload.hex(),
        'payload_len': len(payload)
    }
    
    # Parse KEXDH_INIT (type 30)
    if msg_type == 30:
        if len(payload) < 68:
            result['parse_error'] = f'KEXDH_INIT too short: {len(payload)} bytes'
        else:
            offset = 1
            k_len = int.from_bytes(payload[offset:offset+4], 'big')
            offset += 4
            ec_point = payload[offset:offset+k_len]
            offset += k_len
            ext_len = int.from_bytes(payload[offset:offset+4], 'big')
            offset += 4
            extensions = payload[offset:offset+ext_len]
            offset += ext_len
            padding = payload[offset:]
            
            result['ec_point_len'] = k_len
            result['extensions_len'] = ext_len
            result['padding_len'] = len(padding)
    
    return result

def get_msg_name(msg_type):
    names = {
        20: 'SSH_MSG_KEXINIT',
        30: 'SSH_MSG_KEX_ECDH_INIT',
        31: 'SSH_MSG_KEX_ECDH_REPLY',
        21: 'SSH_MSG_NEWKEYS',
        1: 'SSH_MSG_UNIMPLEMENTED',
        2: 'SSH_MSG_DEBUG',
        4: 'SSH_MSG_DISCONNECT'
    }
    return names.get(msg_type, f'UNKNOWN({msg_type})')

# Our KEXDH_INIT from debug (74 bytes payload)
our_kexdh_init = bytes([
    0x1e,  # msg type 30 (KEX_ECDH_INIT)
    0x00, 0x00, 0x00, 0x41,  # k = 65 bytes
    0x04, 0x5f, 0xc9, 0x67, 0xc5, 0x91, 0x75, 0xff,
    0xec, 0xd8, 0x47, 0x4f, 0x0d, 0xdc, 0xcb, 0x6d,
    0xdb, 0x8a, 0x10, 0x45, 0xc1, 0x14, 0xd8, 0x11,
    0xd9, 0x95, 0xa3, 0x39, 0xc5, 0x28, 0x18, 0x56,
    0xb6, 0xcb, 0xc4, 0xe9, 0x3c, 0xb3, 0xda, 0x1b,
    0x3a, 0x37, 0x79, 0xac, 0x10, 0x7f, 0x11, 0x3c,
    0x16, 0xa7, 0x00, 0xd6, 0x82, 0x06, 0x1b, 0xeb,
    0x63, 0x0a, 0xdb, 0x8f, 0x9b, 0x77, 0x36, 0x13,
    0x72,  # 65 bytes EC point
    0x00, 0x00, 0x00, 0x00   # empty extensions
])

print(f"Total bytes: {len(our_kexdh_init)}")
parsed = parse_ssh_packet(our_kexdh_init)
if parsed:
    print("\n=== Our KEXDH_INIT ===")
    print(f"Message type: {parsed['msg_type']} ({parsed['msg_name']})")
    print(f"Packet length: {parsed['pkt_len']}")
    print(f"Payload length: {parsed['payload_len']}")
    if 'ec_point_len' in parsed:
        print(f"EC point length: {parsed['ec_point_len']}")
        print(f"Extensions length: {parsed['extensions_len']}")
        print(f"Padding length: {parsed['padding_len']}")
        print(f"Total payload: 1 + {parsed['ec_point_len']} + {parsed['extensions_len']} + {parsed['padding_len']} = {1 + parsed['ec_point_len'] + parsed['extensions_len'] + parsed['padding_len']}")
    if 'parse_error' in parsed:
        print(f"Parse error: {parsed['parse_error']}")
    print()
    
    # Check padding
    total = 1 + parsed.get('ec_point_len', 0) + parsed.get('extensions_len', 0) + parsed.get('padding_len', 0)
    print(f"Padding check:")
    print(f"  payload = {total}")
    print(f"  pktLen + payload = 4 + {total} = {4 + total}")
    print(f"  aligned to 16? {(4 + total) % 16 == 0}")
