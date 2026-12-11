#!/usr/bin/env python3
"""Relocate a Termux bootstrap zip from the official prefix to CC Terminal's.

The official bootstrap hardcodes /data/data/com.termux/files/usr in ELF RUNPATHs,
script shebangs and a few plain-text defaults.  The replacement prefix and
package name are exactly the same length, so every occurrence can be patched in
place without moving any ELF section or string-table offset.
"""
import argparse
import os
import shutil
import sys
import tempfile
import zipfile

OLD_PREFIX = b"/data/data/com.termux/files/usr"
NEW_PREFIX = b"/data/data/com.zzh.cc/files/usr"
OLD_PKG = b"com.termux"
NEW_PKG = b"com.zzh.cc"

assert len(OLD_PREFIX) == len(NEW_PREFIX), "prefix lengths must match"
assert len(OLD_PKG) == len(NEW_PKG), "package name lengths must match"


def extract(zip_path, dest):
    with zipfile.ZipFile(zip_path) as zf:
        zf.extractall(dest)


def relocate_tree(root):
    changed = 0
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            path = os.path.join(dirpath, name)
            if os.path.islink(path):
                continue
            with open(path, "rb") as fh:
                data = fh.read()
            new = data.replace(OLD_PREFIX, NEW_PREFIX).replace(OLD_PKG, NEW_PKG)
            if new != data:
                with open(path, "wb") as fh:
                    fh.write(new)
                changed += 1
    return changed


def verify_tree(root):
    stale = []
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            path = os.path.join(dirpath, name)
            if os.path.islink(path):
                continue
            with open(path, "rb") as fh:
                data = fh.read()
            if OLD_PREFIX in data or OLD_PKG in data:
                stale.append(os.path.relpath(path, root))
    return stale


def pack(root, out):
    names = []
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            path = os.path.join(dirpath, name)
            rel = os.path.relpath(path, root).replace(os.sep, "/")
            names.append(rel)
    names.sort()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for rel in names:
            path = os.path.join(root, rel)
            zf.write(path, rel)


def relocate_zip(src_zip, out_zip):
    work = tempfile.mkdtemp(prefix="bootstrap-")
    try:
        extract(src_zip, work)
        changed = relocate_tree(work)
        stale = verify_tree(work)
        if stale:
            raise SystemExit("relocation left stale prefixes: " + ", ".join(stale[:10]))
        pack(work, out_zip)
        print(f"relocated {changed} files -> {out_zip}")
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src", help="official bootstrap zip")
    ap.add_argument("out", help="relocated bootstrap zip")
    args = ap.parse_args()
    relocate_zip(args.src, args.out)


if __name__ == "__main__":
    main()
