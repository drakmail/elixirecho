"""Check TURN over TLS: send a STUN binding request through port 443 and expect its answer."""

import os
import socket
import ssl
import sys

address, name, verify = sys.argv[1:]
context = ssl.create_default_context()
if verify != "verify":
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE

request = bytes.fromhex("000100002112a442") + os.urandom(12)
with socket.create_connection((address, 443), 5) as plain:
    with context.wrap_socket(plain, server_hostname=name) as tls:
        tls.sendall(request)
        answer = tls.recv(1024)
if answer[:2] != b"\x01\x01" or answer[4:20] != request[4:20]:
    sys.exit(f"Not a STUN answer: {answer[:20].hex() or 'connection closed'}")
