#!/usr/bin/env python3
"""
Verify AES-128-GCM decryption with actual OpenSSH interop test data.
"""
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import hashlib
import re

# Read test data from test run
with open('/tmp/test_run2.txt', 'r') as f:
    content = f.read()

# Extract exchange hash, shared secret, session ID
exh_match = re.search(r'exchange_hash=([0-9a-f ]+)', content)
ss_match = re.search(r'shared_secret=([0-9a-f ]+)', content)
sid_match = re.search(r'session_id=([0-9a-f ]+)', content)

exh = bytes.fromhex(exh_match.group(1).replace(' ', ''))
ss = bytes.fromhex(ss_match.group(1).replace(' ', ''))
sid = bytes.fromhex(sid_match.group(1).replace(' ', ''))

print(f'Exchange hash: {exh.hex()}')
print(f'Shared secret: {ss.hex()}')
print(f'Session ID: {sid.hex()}')

# Derive keys per OpenSSH kex.c
def derive_key(k, h, letter, weNeed, session_id):
    result = b''
    seq = 0
    while len(result) < weNeed:
        h_copy = hashlib.sha256(k + h + seq.to_bytes(4, 'big') + session_id).digest() if seq == 0 else hashlib.sha256(k + h_copy + seq.to_bytes(4, 'big') + session_id).digest()
        result += h_copy
        seq += 1
    return result[:weNeed]

# Correct OpenSSH key derivation per kex.c
def derive_key_correct(k, h, letter, weNeed, session_id):
    """Derive key material per OpenSSH kex.c derive_key()"""
    result = b''
    hash_func = hashlib.sha256()
    seq = 0
    while len(result) < weNeed:
        hash_func = hashlib.sha256()
        hash_func.update(k)
        hash_func.update(h)
        hash_func.update(seq.to_bytes(4, 'big'))
        hash_func.update(session_id)
        h_copy = hash_func.digest()
        result += h_copy
        seq += 1
    return result[:weNeed]

weNeed = 32
c2s_iv = derive_key_correct(ss, exh, 'A', weNeed, sid)[:12]
s2c_iv = derive_key_correct(ss, exh, 'B', weNeed, sid)[:12]
c2s_key = derive_key_correct(ss, exh, 'C', weNeed, sid)[:16]
s2c_key = derive_key_correct(ss, exh, 'D', weNeed, sid)[:16]

print(f'\nDerived keys:')
print(f'C2S Key: {c2s_key.hex()}')
print(f'C2S IV: {c2s_iv.hex()}')
print(f'S2C Key: {s2c_key.hex()}')
print(f'S2C IV: {s2c_iv.hex()}')

# Read the decryption test data
with open('/tmp/dec_key.txt', 'r') as f:
    dec_key_hex = f.read().strip()
with open('/tmp/dec_ct.txt', 'r') as f:
    dec_ct_hex = f.read().strip()

dec_nonce_hex = '0bf86284cf7be696788e5802'
aad_hex = '00000130'

dec_key = bytes.fromhex(dec_key_hex)
dec_ct = bytes.fromhex(dec_ct_hex)
dec_nonce = bytes.fromhex(dec_nonce_hex)
aad = bytes.fromhex(aad_hex)

print(f'\nDecryption test data:')
print(f'Key: {dec_key_hex}')
print(f'Nonce: {dec_nonce_hex}')
print(f'Ciphertext: {len(dec_ct)//2} bytes')
print(f'AAD: {aad_hex}')

# Try to decrypt with Python
aesgcm = AESGCM(dec_key)
try:
    pt = aesgcm.decrypt(dec_nonce, dec_ct, aad)
    print(f'\nSUCCESS! Decrypted {len(pt)} bytes')
    print(f'First 32 bytes: {pt[:32].hex()}')
except Exception as e:
    print(f'\nFAILED: {e}')

# Now try with the derived S2C key and a nonce based on the IV
print('\n--- Testing with derived keys ---')
for offset in [0, 1, 2]:
    # Construct nonce from IV (first 8 bytes fixed, last 4 bytes = initialCounter + offset)
    # Extract initial counter from IV
    initial_counter = int.from_bytes(s2c_iv[-4:], 'big')
    counter = initial_counter + offset
    nonce = s2c_iv[:8] + counter.to_bytes(4, 'big')
    print(f'Offset {offset}: nonce={nonce.hex()} (counter={counter})')
    try:
        pt = aesgcm.decrypt(nonce, dec_ct, aad)
        print(f'  SUCCESS!')
        break
    except Exception as e:
        print(f'  FAILED: {e}')