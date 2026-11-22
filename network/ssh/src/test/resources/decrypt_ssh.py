#!/usr/bin/env python3
"""Decrypt SSH AES-GCM traffic from captured test."""
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import re

# Read from test output
with open('/tmp/test_run.txt', 'r') as f:
    lines = f.readlines()

# Find AES128GCM-INIT key
key_hex = None
for line in lines:
    if 'AES128GCM-INIT' in line and 'encrypt=false' in line and 'this=694452085' in line:
        key_match = re.search(r'key=\[([^\]]+)\]', line)
        if key_match:
            key_str = key_match.group(1)
            java_bytes = [int(x.strip()) for x in key_str.split(',')]
            key = bytes([b if b >= 0 else b + 256 for b in java_bytes])
            key_hex = key.hex()
        break

# Find nonce from AES128GCM-NONCE
nonce_hex = None
for line in lines:
    if 'AES128GCM-NONCE' in line and 'this=694452085' in line:
        nonce_match = re.search(r'nonce=\[([^\]]+)\]', line)
        if nonce_match:
            nonce_str = nonce_match.group(1)
            java_bytes = [int(x.strip()) for x in nonce_str.split(',')]
            nonce = bytes([b if b >= 0 else b + 256 for b in java_bytes])
            nonce_hex = nonce.hex()
        break

# Find ciphertext from AES128GCM-DEC ctWithTag hex
ct_hex = None
for line in lines:
    if 'AES128GCM-DEC' in line and 'ctWithTag hex=' in line and 'this=694452085' in line:
        ct_match = re.search(r'ctWithTag hex=([0-9a-f ]+)', line)
        if ct_match:
            ct_hex = ct_match.group(1).replace(' ', '')
        break

print('Key:', key_hex)
print('Nonce:', nonce_hex)
print('CT length:', len(ct_hex)//2 if ct_hex else 'N/A')

if key_hex and nonce_hex and ct_hex:
    aad = bytes.fromhex('00000130')
    print(f'AAD: {aad.hex()}')
    print(f'CT hex (first 32 bytes): {ct_hex[:64]}')
    
    # Decrypt
    aesgcm = AESGCM(bytes.fromhex(key_hex))
    try:
        plaintext = aesgcm.decrypt(bytes.fromhex(nonce_hex), bytes.fromhex(ct_hex), aad)
        print(f'DECRYPTION SUCCESS!')
        print(f'Plaintext length: {len(plaintext)}')
        print(f'First byte (msg type): {plaintext[0]}')
    except Exception as e:
        print(f'DECRYPTION FAILED: {e}')