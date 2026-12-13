#!/usr/bin/env python3
"""Interop responder for test-noise.sh: the SDK Linux reference Noise
implementation acting as the VM side.

Protocol with the Kotlin test: 4-byte big-endian length-prefixed
messages over TCP. Handshake msg1/msg2/msg3, then encrypted frames:
a control-stream request gets a 200 response frame, a body chunk is
echoed back as a body chunk on the same stream.

Run with a Python that has `cryptography` installed and the SDK
linux/src on PYTHONPATH (test-noise.sh arranges both).
"""
import socket
import struct
import sys

from musegadget.noise import NoiseXXResponder
from musegadget.noise.envelope import (
    ApplicationResponse,
    BodyChunk,
    ServiceFrame,
)
from musegadget.noise.framing import NoiseFrameDecoder, encode_noise_frames
from musegadget.noise.transport import (
    decode_request_envelope,
    encode_response_envelope,
)

EMPTY_AD = b""


def recv_msg(conn):
    header = b""
    while len(header) < 4:
        chunk = conn.recv(4 - len(header))
        if not chunk:
            raise EOFError
        header += chunk
    (length,) = struct.unpack(">I", header)
    data = b""
    while len(data) < length:
        chunk = conn.recv(length - len(data))
        if not chunk:
            raise EOFError
        data += chunk
    return data


def send_msg(conn, data):
    conn.sendall(struct.pack(">I", len(data)) + data)


class StdioConn:
    """Length-prefixed messages over stdin/stdout (the VM sandbox blocks
    Java loopback TCP, so the Kotlin test talks over pipes)."""

    def __init__(self):
        self.rfile = sys.stdin.buffer
        self.wfile = sys.stdout.buffer

    def recv(self, n):
        return self.rfile.read(n)

    def sendall(self, data):
        self.wfile.write(data)
        self.wfile.flush()

    def settimeout(self, _):
        pass

    def close(self):
        pass


def log(*args):
    print(*args, file=sys.stderr, flush=True)


def main():
    if sys.argv[1] == "--stdio":
        conn = StdioConn()
        server = None
    else:
        port = int(sys.argv[1])
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", port))
        server.listen(1)
        log("responder listening")
        conn, _ = server.accept()
        conn.settimeout(15)

    responder = NoiseXXResponder()
    responder.initialize()
    msg2 = responder.read_message1_and_write_message2(recv_msg(conn))
    send_msg(conn, msg2)
    responder.read_message3(recv_msg(conn))
    send_cipher, recv_cipher = responder.split()
    log("responder: handshake OK")

    decoder = NoiseFrameDecoder()

    def send_frame(frame):
        envelope = encode_response_envelope(frame)
        for chunk in encode_noise_frames(envelope):
            send_msg(conn, send_cipher.encrypt_with_ad(EMPTY_AD, chunk))

    # Two client messages expected: stream request, then body chunk.
    handled = 0
    while handled < 2:
        ciphertext = recv_msg(conn)
        plain = recv_cipher.decrypt_with_ad(EMPTY_AD, ciphertext)
        reassembled = decoder.decode(plain)
        if reassembled is None:
            continue
        frame = decode_request_envelope(reassembled)
        log(f"responder: frame kind={frame.kind} stream={frame.stream_id}")
        if frame.kind == "request":
            assert frame.value.verb == "POST", frame.value.verb
            assert frame.value.path == "/api/gadget/control", frame.value.path
            send_frame(ServiceFrame.response(
                frame.stream_id,
                ApplicationResponse(status=200, body=b"", end_body=False),
            ))
            handled += 1
        elif frame.kind == "body_chunk":
            send_frame(ServiceFrame.body_chunk(
                frame.stream_id,
                BodyChunk(data=frame.value.data, end_body=False),
            ))
            handled += 1
    log("responder: done")
    conn.close()
    if server is not None:
        server.close()


if __name__ == "__main__":
    main()
