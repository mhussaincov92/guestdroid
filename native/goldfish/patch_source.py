#!/usr/bin/env python3
"""Apply the small GuestDroid transport changes to the pinned AOSP source."""
from pathlib import Path
import sys


def replace_once(text: str, old: str, new: str, label: str) -> str:
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected exactly one source match, found {count}")
    return text.replace(old, new, 1)


def patch_client(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, "#define USE_QEMU_PIPE 1", "#define USE_QEMU_PIPE 0",
                        "select the TCP transport")

    address_count = text.count('stream->connect("10.0.2.2", STREAM_PORT_NUM)')
    if address_count != 2:
        raise SystemExit(f"guest endpoint: expected two AOSP occurrences, found {address_count}")
    text = text.replace('stream->connect("10.0.2.2", STREAM_PORT_NUM)',
                        'stream->connect("127.0.0.1", STREAM_PORT_NUM)')

    lines = text.splitlines()
    allocation_lines = [i for i, line in enumerate(lines)
                        if "allocBuffer(sizeof(unsigned int))" in line]
    if len(allocation_lines) != 1:
        raise SystemExit(f"clientFlags allocation: expected one match, found {len(allocation_lines)}")
    allocation_line = allocation_lines[0]
    pointer_lines = [i for i, line in enumerate(lines[:allocation_line + 1])
                     if "unsigned int *pClientFlags" in line]
    if len(pointer_lines) != 1:
        raise SystemExit("clientFlags pointer declaration was not found exactly once")
    indent = lines[pointer_lines[0]][:len(lines[pointer_lines[0]]) -
                                      len(lines[pointer_lines[0]].lstrip())]
    lines[allocation_line + 1:allocation_line + 1] = [
        indent + "if (!pClientFlags) {",
        indent + "    delete con;",
        indent + "    return NULL;",
        indent + "}",
    ]

    commit_lines = [i for i, line in enumerate(lines)
                    if "con->m_stream->commitBuffer(sizeof(unsigned int))" in line]
    if len(commit_lines) != 1:
        raise SystemExit(f"clientFlags write: expected one commitBuffer call, found {len(commit_lines)}")
    i = commit_lines[0]
    lines[i] = indent + "if (con->m_stream->commitBuffer(sizeof(unsigned int)) < 0) {"
    lines[i + 1:i + 1] = [
        indent + "    delete con;",
        indent + "    return NULL;",
        indent + "}",
    ]
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def patch_server(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, "m_listenSock->listen(port)",
                        "m_listenSock->listen(port, true)",
                        "force loopback-only server bind")
    path.write_text(text, encoding="utf-8")


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("usage: patch_source.py <AOSP checkout root>")
    root = Path(sys.argv[1])
    patch_client(root / "tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp")
    patch_server(root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp")
    print("Applied GuestDroid TCP-loopback client and host patches to the pinned AOSP source.")


if __name__ == "__main__":
    main()
