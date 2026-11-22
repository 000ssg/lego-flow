#!/usr/bin/env python3
"""Check if standard SSH client advertises strict KEX."""
import subprocess
import re

result = subprocess.run(
    ['ssh', '-o', 'StrictHostKeyChecking=no', '-v', '-p', '2222', 'legoflow@localhost', 'echo', 'test'],
    capture_output=True,
    text=True,
    timeout=10
)

# Look for kex-strict in the output
output = result.stderr
if 'kex-strict' in output:
    print('FOUND: Standard SSH client advertises kex-strict')
    for line in output.split('\n'):
        if 'kex-strict' in line:
            print(f'  {line.strip()}')
else:
    print('NOT FOUND: Standard SSH client does NOT advertise kex-strict')

# Also check the KEXINIT exchange
print()
print('KEX algorithms negotiated:')
for line in output.split('\n'):
    if 'kex: algorithm' in line:
        print(f'  {line.strip()}')