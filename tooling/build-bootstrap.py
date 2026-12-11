#!/usr/bin/env python3
"""Build the CC Terminal bootstrap zip from the official Termux bootstrap.

Adds the glibc loader + runtime subset used by the Claude Code binary and the
first-run launcher, then relocates every path/package string in place.
"""
import argparse
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.request

import importlib.util

# Load the sibling relocation module by path; its filename is not a valid module
# name because of the dash.
spec = importlib.util.spec_from_file_location(
    "relocate_bootstrap",
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "relocate-bootstrap.py"),
)
relocate_bootstrap = importlib.util.module_from_spec(spec)
spec.loader.exec_module(relocate_bootstrap)

GLIBC_LIBS = [
    "libc.so.6",
    "libm.so.6",
    "libpthread.so.0",
    "libdl.so.2",
    "librt.so.1",
    "libgcc_s.so.1",
]
LOADER = "ld-linux-aarch64.so.1"

CC_CLAUDE = """#!/system/bin/sh
# Launch the bundled Claude Code binary through the bundled glibc loader.
SELF=$(cd "$(dirname "$0")" && pwd)
PREFIX=$(dirname "$SELF")
export SSL_CERT_FILE="$PREFIX/etc/tls/cert.pem"
export CURL_CA_BUNDLE="$PREFIX/etc/tls/cert.pem"
export NODE_EXTRA_CA_CERTS="$PREFIX/etc/tls/cert.pem"
exec "$PREFIX/bin/ld-linux-aarch64.so.1" \\
  --library-path "$PREFIX/glibc/lib" \\
  "$PREFIX/bin/claude" "$@"
"""

CC_API = """#!/system/bin/sh
# Thin client for the app's loopback Android capability bridge.
SELF=$(cd "$(dirname "$0")" && pwd)
PREFIX=$(dirname "$SELF")
TOKEN_FILE="$PREFIX/../cc-api.token"
if [ "$#" -eq 0 ]; then
  echo "usage: cc-api '/path?query'"
  echo "endpoints: /ping /device /open /notify /clipboard /toast /share /apps /volume /vibrate /help"
  exit 1
fi
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)
[ -n "$TOKEN" ] || { echo "cc-api: token missing; launch the app first" >&2; exit 1; }
exec "$PREFIX/bin/curl" -sS -m 240 -H "X-CC-Token: $TOKEN" "http://127.0.0.1:28765$*"
"""

DEFAULT_RESOLV = """nameserver 114.114.114.114
nameserver 223.5.5.5
options timeout:2 attempts:2
"""

NSSWITCH = """hosts: files dns
"""


def download(url, dest):
    print("download", url)
    with urllib.request.urlopen(url, timeout=120) as r, open(dest, "wb") as f:
        shutil.copyfileobj(r, f)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--official-zip", required=True, help="path or URL of the official bootstrap zip")
    ap.add_argument("--glibc-dir", required=True, help="directory holding the glibc runtime libraries")
    ap.add_argument("--launcher", required=True, help="path to tooling/launcher.sh")
    ap.add_argument("--mcp-bin", required=False, help="statically linked cc-mcp binary to bundle")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    work = tempfile.mkdtemp(prefix="cc-bootstrap-")
    try:
        src = args.official_zip
        if src.startswith("http://") or src.startswith("https://"):
            local = os.path.join(work, "official.zip")
            download(src, local)
            src = local
        root = os.path.join(work, "root")
        os.makedirs(root, exist_ok=True)
        relocate_bootstrap.extract(src, root)

        glibc_out = os.path.join(root, "glibc", "lib")
        os.makedirs(glibc_out, exist_ok=True)
        for name in GLIBC_LIBS:
            shutil.copy2(os.path.join(args.glibc_dir, name), os.path.join(glibc_out, name))
        shutil.copy2(os.path.join(args.glibc_dir, LOADER), os.path.join(root, "bin", LOADER))
        os.chmod(os.path.join(root, "bin", LOADER), 0o700)

        tls_dir = os.path.join(root, "etc", "tls")
        os.makedirs(tls_dir, exist_ok=True)
        shutil.copy2(
            os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "runtime", "ca-certificates.crt"),
            os.path.join(tls_dir, "cert.pem"),
        )

        glibc_etc = os.path.join(root, "glibc", "etc")
        os.makedirs(glibc_etc, exist_ok=True)
        with open(os.path.join(glibc_etc, "resolv.conf"), "w") as f:
            f.write(DEFAULT_RESOLV)
        with open(os.path.join(glibc_etc, "nsswitch.conf"), "w") as f:
            f.write(NSSWITCH)

        cc = os.path.join(root, "bin", "cc-claude")
        with open(cc, "w") as f:
            f.write(CC_CLAUDE)
        os.chmod(cc, 0o700)

        api = os.path.join(root, "bin", "cc-api")
        with open(api, "w") as f:
            f.write(CC_API)
        os.chmod(api, 0o700)

        if args.mcp_bin:
            mcp = os.path.join(root, "bin", "cc-mcp")
            shutil.copy2(args.mcp_bin, mcp)
            os.chmod(mcp, 0o700)

        login = os.path.join(root, "bin", "login")
        shutil.copy2(args.launcher, login)
        os.chmod(login, 0o700)

        changed = relocate_bootstrap.relocate_tree(root)
        stale = relocate_bootstrap.verify_tree(root)
        if stale:
            raise SystemExit("stale prefixes after relocation: " + ", ".join(stale[:10]))
        print(f"relocated {changed} files")
        relocate_bootstrap.pack(root, args.out)
        print("wrote", args.out, os.path.getsize(args.out), "bytes")
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
