#!/usr/bin/env python3
"""
Test OpenSSL-like AES-GCM IV generation behavior.
OpenSSH uses EVP_CTRL_GCM_IV_GEN which increments the FULL IV, not just the last 4 bytes.
"""
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import binascii

# Test data from actual interop test
key_hex = "ab329bd5c5e2adef35226f75ad9ad685"
key = bytes.fromhex(key_hex)

# IV from test run
iv_hex = "3b8695c6125468e55f4a68d9"
iv = bytes.fromhex(iv_hex)

print(f"Key: {binascii.hexlify(key).decode()}")
print(f"Key length: {len(key)} bytes")
print(f"IV: {binascii.hexlify(iv).decode()}")
print(f"IV length: {len(iv)} bytes")