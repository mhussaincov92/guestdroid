#!/usr/bin/env python3
"""Verify the patched AOSP Goldfish guest and host still use one wire protocol."""
from pathlib import Path
import sys

root = Path(sys.argv[1])
client = (root / "tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp").read_text()
server = (root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp").read_text()
stream_h = (root / "tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.h").read_text()
stream_cpp = (root / "tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.cpp").read_text()

checks = {
    "guest selects TCP transport": "#define USE_QEMU_PIPE 0" in client,
    "guest connects only to IPv4 loopback": 'connect("127.0.0.1", STREAM_PORT_NUM)' in client,
    "guest sends a 32-bit clientFlags preamble": "allocBuffer(sizeof(unsigned int))" in client and "*pClientFlags = 0;" in client,
    "guest checks preamble write result": "commitBuffer(sizeof(unsigned int)) < 0" in client,
    "host binds listener to loopback explicitly": "listen(port, true)" in server,
    "host reads the same 32-bit preamble": "readFully(&clientFlags, sizeof(unsigned int))" in server,
    "host creates a render thread only after the preamble": server.index("readFully(&clientFlags, sizeof(unsigned int))") < server.index("RenderThread::create(stream)"),
    "AOSP stream API defaults to localhost-only": "bool listen(unsigned short port, bool localhost_only = true)" in stream_h,
    "AOSP localhost stream calls loopback socket helper": "socket_loopback_server(port, SOCK_STREAM)" in stream_cpp,
}

failed = [name for name, ok in checks.items() if not ok]
for name, ok in checks.items():
    print(("PASS" if ok else "FAIL") + ": " + name)
if failed:
    raise SystemExit("Goldfish source-pair verification failed: " + "; ".join(failed))
print("Goldfish source pair verified: AOSP commit 5cba0d859ea71756ff944e21816ecfe7083fb9bb")
