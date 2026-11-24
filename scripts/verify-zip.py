#!/usr/bin/env python3
"""Verify a phase-0 Zip64 test zip (S8e).

Opens the zip, checks that Zip64 is used when the payload needs it
(total uncompressed size past 4 GiB), recomputes the sha256 of every
entry streaming (1 MiB chunks) and compares it with `manifest-sha256.txt`
(BagIt style: `<sha256>  data/<name>` per line).

Prints counts and OK/FAIL. Exit status is 0 when everything checks out,
non-zero otherwise. Only the standard library is used, so it also runs
under `python3 -I`.

Self-test (no > 4 GiB case needed there):

    python3 -I scripts/verify-zip.py --self-test
"""

import argparse
import hashlib
import os
import sys
import tempfile
import zipfile

CHUNK = 1024 * 1024
U32_MAX = 0xFFFFFFFF
ZIP64_EOCD_SIG = b"PK\x06\x06"
MANIFEST_NAME = "manifest-sha256.txt"


def uses_zip64(path):
    """True when the file contains a Zip64 end-of-central-directory record.

    The Zip64 EOCD record sits just before the central directory, so for
    any reasonable entry count it is within the last megabyte of the file.
    """
    size = os.path.getsize(path)
    with open(path, "rb") as handle:
        handle.seek(max(0, size - CHUNK))
        return ZIP64_EOCD_SIG in handle.read()


def needs_zip64(info_list):
    """True when sizes or counts overflow the classic 32-bit zip fields."""
    if len(info_list) > 0xFFFF:
        return True
    total = 0
    for info in info_list:
        if info.file_size > U32_MAX:
            return True
        total += info.file_size
    return total > U32_MAX


def read_manifest(zf):
    """Parse manifest-sha256.txt into {arcname: hexdigest}."""
    try:
        raw = zf.read(MANIFEST_NAME).decode("utf-8")
    except KeyError:
        raise ValueError("falta %s" % MANIFEST_NAME)
    entries = {}
    for lineno, line in enumerate(raw.splitlines(), 1):
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) != 2 or len(parts[0]) != 64:
            raise ValueError("%s línea %d: formato inválido" % (MANIFEST_NAME, lineno))
        digest, name = parts
        if name in entries:
            raise ValueError("%s línea %d: entrada duplicada %r" % (MANIFEST_NAME, lineno, name))
        try:
            bytes.fromhex(digest)
        except ValueError:
            raise ValueError("%s línea %d: sha256 inválido" % (MANIFEST_NAME, lineno))
        entries[name] = digest.lower()
    return entries


def verify(path):
    """Verify the zip at path. Returns True when everything checks out."""
    failures = []

    if not zipfile.is_zipfile(path):
        print("FAIL: no es un zip válido: %s" % path)
        return False

    with zipfile.ZipFile(path) as zf:
        infos = [i for i in zf.infolist() if not i.is_dir()]
        data_infos = [i for i in infos if i.filename != MANIFEST_NAME]

        try:
            manifest = read_manifest(zf)
        except ValueError as exc:
            print("FAIL: %s" % exc)
            return False

        names = sorted(i.filename for i in data_infos)
        if sorted(manifest) != names:
            missing = [n for n in names if n not in manifest]
            extra = [n for n in manifest if n not in names]
            if missing:
                failures.append("sin sha256 en el manifiesto: %s" % ", ".join(missing))
            if extra:
                failures.append("en el manifiesto pero no en el zip: %s" % ", ".join(extra))

        checked = 0
        for info in data_infos:
            if info.filename not in manifest:
                continue
            digest = hashlib.sha256()
            with zf.open(info, "r") as handle:
                while True:
                    block = handle.read(CHUNK)
                    if not block:
                        break
                    digest.update(block)
            checked += 1
            if digest.hexdigest() != manifest[info.filename]:
                failures.append("sha256 distinto: %s" % info.filename)

    total = sum(i.file_size for i in data_infos)
    zip64_used = uses_zip64(path)
    zip64_needed = needs_zip64(data_infos)

    print("entradas: %d (manifiesto %s)" % (len(data_infos), MANIFEST_NAME))
    print("verificadas: %d" % checked)
    print("tamaño sin comprimir: %.1f GiB" % (total / 1073741824.0))
    if zip64_needed and not zip64_used:
        failures.append("el payload supera 4 GiB pero el zip no usa Zip64")
    print(
        "Zip64: %s (%s)"
        % (
            "sí" if zip64_used else "no",
            "requerido" if zip64_needed else "no requerido",
        )
    )

    if failures:
        for failure in failures:
            print("FAIL: %s" % failure)
        return False
    print("OK")
    return True


def make_sample_zip(path, manifest_override=None):
    """Build a small STORED zip with a manifest for the self-test."""
    payloads = {
        "data/a.bin": b"a" * 1000,
        "data/b.bin": b"bc" * 500,
        "data/c.bin": b"def" * 333 + b"d",
    }
    lines = []
    for name, content in sorted(payloads.items()):
        lines.append("%s  %s" % (hashlib.sha256(content).hexdigest(), name))
    manifest = "\n".join(lines) + "\n"
    if manifest_override is not None:
        manifest = manifest_override(manifest)
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as zf:
        for name, content in sorted(payloads.items()):
            zf.writestr(name, content)
        zf.writestr(MANIFEST_NAME, manifest.encode("utf-8"))
    return payloads


def self_test():
    """Verify a small synthetic zip (good + tampered) and the Zip64 helpers."""
    with tempfile.TemporaryDirectory() as tmp:
        good = os.path.join(tmp, "good.zip")
        make_sample_zip(good)
        if not verify(good):
            print("SELF-TEST FAIL: el zip válido no pasó")
            return False

        bad = os.path.join(tmp, "bad.zip")

        def tamper(manifest):
            first, rest = manifest.split("\n", 1)
            return "0" * 64 + first[64:] + "\n" + rest

        make_sample_zip(bad, manifest_override=tamper)
        if verify(bad):
            print("SELF-TEST FAIL: el zip adulterado pasó")
            return False

        nodata = os.path.join(tmp, "nodata.zip")
        with zipfile.ZipFile(nodata, "w", zipfile.ZIP_STORED) as zf:
            zf.writestr("data/solo.bin", b"x")
        if verify(nodata):
            print("SELF-TEST FAIL: el zip sin manifiesto pasó")
            return False

    class FakeInfo:
        def __init__(self, file_size):
            self.file_size = file_size

    assert not needs_zip64([FakeInfo(10), FakeInfo(20)])
    assert needs_zip64([FakeInfo(U32_MAX + 1)])
    assert needs_zip64([FakeInfo(1)] * 1) is False
    print("SELF-TEST OK")
    return True


def main(argv=None):
    parser = argparse.ArgumentParser(description="Verifica el zip de prueba Zip64 (S8e).")
    parser.add_argument("zip", nargs="?", help="ruta al zip a verificar")
    parser.add_argument("--self-test", action="store_true", help="prueba con un zip sintético chico")
    args = parser.parse_args(argv)
    if args.self_test:
        return 0 if self_test() else 1
    if not args.zip:
        parser.error("falta la ruta del zip (o usá --self-test)")
    return 0 if verify(args.zip) else 1


if __name__ == "__main__":
    sys.exit(main())
