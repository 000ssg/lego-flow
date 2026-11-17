#!/usr/bin/env python3
"""
Parse and compare KEXINIT wire bytes from reference client and our implementation.
"""
import struct

def parse_name_list(buf, offset):
    """Parse a name-list from buffer. Returns (names, new_offset)."""
    if offset >= len(buf):
        return [], offset
    length = struct.unpack('>I', buf[offset:offset+4])[0]
    offset += 4
    if offset + length > len(buf):
        return [], offset
    names = buf[offset:offset+length].decode('ascii').split(',')
    return names, offset + length

def parse_kexinit(data):
    """Parse a KEXINIT message (without SSH packet header)."""
    result = {}
    offset = 0
    
    # Message type
    msg_type = data[offset]
    result['type'] = msg_type
    offset += 1
    
    # Cookie (16 bytes)
    cookie = data[offset:offset+16]
    result['cookie'] = cookie.hex()
    offset += 16
    
    # KEX algorithms
    kex_algs, offset = parse_name_list(data, offset)
    result['kex_algs'] = kex_algs
    
    # Host key algorithms
    host_key_algs, offset = parse_name_list(data, offset)
    result['host_key_algs'] = host_key_algs
    
    # Encryption C2S
    enc_c2s, offset = parse_name_list(data, offset)
    result['enc_c2s'] = enc_c2s
    
    # Encryption S2C
    enc_s2c, offset = parse_name_list(data, offset)
    result['enc_s2c'] = enc_s2c
    
    # MAC C2S
    mac_c2s, offset = parse_name_list(data, offset)
    result['mac_c2s'] = mac_c2s
    
    # MAC S2C
    mac_s2c, offset = parse_name_list(data, offset)
    result['mac_s2c'] = mac_s2c
    
    # Compression C2S
    comp_c2s, offset = parse_name_list(data, offset)
    result['comp_c2s'] = comp_c2s
    
    # Compression S2C
    comp_s2c, offset = parse_name_list(data, offset)
    result['comp_s2c'] = comp_s2c
    
    # Languages C2S
    lang_c2s, offset = parse_name_list(data, offset)
    result['lang_c2s'] = lang_c2s
    
    # Languages S2C
    lang_s2c, offset = parse_name_list(data, offset)
    result['lang_s2c'] = lang_s2c
    
    # First follows
    if offset < len(data):
        first_follows = data[offset] != 0
        result['first_follows'] = first_follows
        offset += 1
        
        # Reserved (4 bytes)
        offset += 4
    
    return result

# Reference client KEXINIT (from proxy capture)
ref_kexinit_hex = "0000055c0814ca967555101b65213e2cf3ae32a2575a00000039637572766532353531392d7368613235362c6578742d696e666f2d632c6b65782d7374726963742d632d763030406f70656e7373682e636f6d000002307373682d656432353531392d636572742d763031406f70656e7373682e636f6d2c65636473612d736861322d6e697374703235362d636572742d763031406f70656e7373682e636f6d2c65636473612d736861322d6e697374703338342d636572742d763031406f70656e7373682e636f6d2c65636473612d736861322d6e697374703532312d636572742d763031406f70656e7373682e636f6d2c736b2d7373682d656432353531392d636572742d763031406f70656e7373682e636f6d2c736b2d65636473612d736861322d6e697374703235362d636572742d763031406f70656e7373682e636f6d2c776562617574686e2d736b2d65636473612d736861322d6e697374703235362d636572742d763031406f70656e7373682e636f6d2c7273612d736861322d3531322d636572742d763031406f70656e7373682e636f6d2c7273612d736861322d3235362d636572742d763031406f70656e7373682e636f6d2c7373682d656432353531392c65636473612d736861322d6e697374703235362c65636473612d736861322d6e697374703338342c65636473612d736861322d6e697374703532312c736b2d7373682d65643235353139406f70656e7373682e636f6d2c736b2d65636473612d736861322d6e69737470323536406f70656e7373682e636f6d2c776562617574686e2d736b2d65636473612d736861322d6e69737470323536406f70656e7373682e636f6d2c7273612d736861322d3531322c7273612d736861322d3235360000006c6165733132382d67636d406f70656e7373682e636f6d2c6165733235362d67636d406f70656e7373682e636f6d2c63686163686132302d706f6c7931333035406f70656e7373682e636f6d2c6165733132382d6374722c6165733139322d6374722c6165733235362d6374720000006c6165733132382d67636d406f70656e7373682e636f6d2c6165733235362d67636d406f70656e7373682e636f6d2c63686163686132302d706f6c7931333035406f70656e7373682e636f6d2c6165733132382d6374722c6165733139322d6374722c6165733235362d637472000000d5686d61632d736861322d3235362d65746d406f70656e7373682e636f6d2c686d61632d736861322d3235362c756d61632d36342d65746d406f70656e7373682e636f6d2c756d61632d3132382d65746d406f70656e7373682e636f6d2c686d61632d736861322d3531322d65746d406f70656e7373682e636f6d2c686d61632d736861312d65746d406f70656e7373682e636f6d2c756d61632d3634406f70656e7373682e636f6d2c756d61632d313238406f70656e7373682e636f6d2c686d61632d736861322d3531322c686d61632d73686131000000d5686d61632d736861322d3235362d65746d406f70656e7373682e636f6d2c686d61632d736861322d3235362c756d61632d36342d65746d406f70656e7373682e636f6d2c756d61632d3132382d65746d406f70656e7373682e636f6d2c686d61632d736861322d3531322d65746d406f70656e7373682e636f6d2c686d61632d736861312d65746d406f70656e7373682e636f6d2c756d61632d3634406f70656e7373682e636f6d2c756d61632d313238406f70656e7373682e636f6d2c686d61632d736861322d3531322c686d61632d73686131000000156e6f6e652c7a6c6962406f70656e7373682e636f6d000000156e6f6e652c7a6c6962406f70656e7373682e636f6d000000000000000000000000000000000000000000"
ref_kexinit = bytes.fromhex(ref_kexinit_hex)

# Our client KEXINIT (from test output)
our_kexinit_hex = "140f0dc40c318fa35e29e85c778841891c0000006a637572766532353531392d7368613235362c656364682d736861322d6e697374703235362c6469666669652d68656c6c6d616e2d67726f757031342d7368613235362c6578742d696e666f2d632c6b65782d7374726963742d632d763030406f70656e7373682e636f6d0000000b7373682d65643235353139000000346165733132382d67636d406f70656e7373682e636f6d2c63686163686132302d706f6c7931333035406f70656e7373682e636f6d000000346165733132382d67636d406f70656e7373682e636f6d2c63686163686132302d706f6c7931333035406f70656e7373682e636f6d0000002b686d61632d736861322d3235362d65746d406f70656e7373682e636f6d2c686d61632d736861322d3235360000002b686d61632d736861322d3235362d65746d406f70656e7373682e636f6d2c686d61632d736861322d323536000000046e6f6e65000000046e6f6e65000000000000000000000000000000000000000000"
our_kexinit = bytes.fromhex(our_kexinit_hex)

print("=== REFERENCE CLIENT KEXINIT ===")
print(f"Length: {len(ref_kexinit)} bytes")
ref_parsed = parse_kexinit(ref_kexinit)
for k, v in ref_parsed.items():
    if isinstance(v, list):
        print(f"{k}: {v}")
    else:
        print(f"{k}: {v}")

print("\n=== OUR CLIENT KEXINIT ===")
print(f"Length: {len(our_kexinit)} bytes")
our_parsed = parse_kexinit(our_kexinit)
for k, v in our_parsed.items():
    if isinstance(v, list):
        print(f"{k}: {v}")
    else:
        print(f"{k}: {v}")

print("\n=== COMPARISON ===")
print(f"KEX algos match: {ref_parsed['kex_algs'] == our_parsed['kex_algs']}")
print(f"Host key algos match: {ref_parsed['host_key_algs'] == our_parsed['host_key_algs']}")
print(f"Enc C2S match: {ref_parsed['enc_c2s'] == our_parsed['enc_c2s']}")
print(f"MAC C2S match: {ref_parsed['mac_c2s'] == our_parsed['mac_c2s']}")
print(f"Comp C2S match: {ref_parsed['comp_c2s'] == our_parsed['comp_c2s']}")
print(f"First follows match: {ref_parsed.get('first_follows') == our_parsed.get('first_follows')}")

print("\n=== DETAILED KEX ALGOS ===")
print(f"Reference: {ref_parsed['kex_algs']}")
print(f"Our:       {our_parsed['kex_algs']}")

print("\n=== DETAILED HOST KEY ALGOS ===")
print(f"Reference: {ref_parsed['host_key_algs']}")
print(f"Our:       {our_parsed['host_key_algs']}")