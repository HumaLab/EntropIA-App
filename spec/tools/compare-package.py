#!/usr/bin/env python3
"""Normalized comparison of two EntropIA App v1 packages (stdlib only).

Usage:
    python3 -I spec/tools/compare-package.py <a.zip> <b.zip>

Exit status: 0 when the packages are equivalent, 1 when they differ,
2 on usage or read errors.

Method (spec, "Como comparar paquetes"):

1. Unpack both in memory. Compare the relative-path sets, excluding
   ``bag-info.txt`` (it carries dates) and directory entries, after
   normalizing the ``items/<id>/`` segments to positional markers; then
   compare the bytes of every ``data/`` file. ``bagit.txt`` is compared
   byte for byte. ``manifest-sha256.txt`` and ``tagmanifest-sha256.txt``
   are NOT byte-compared: they embed ids, hashes and line order, which
   legitimately change (that is what the fingerprint covers).
2. Normalize the manifest: sort ``items`` by ``id`` (``pages`` keep their
   order because it is data; ``markers`` sort by ``ms``); replace
   ``batch.id``, ``item.id``, ``page_id``, ``sha256``, ``app.version``,
   ``captured_at`` and ``created_at`` with positional markers; rewrite
   ``files[].path`` through the same id mapping. Zip metadata (dates,
   permissions, entry order) is ignored by reading entries into a map.
3. Recursively compare the normalized manifests and report every
   difference as ``<location>: <a> != <b>``. The replaced values are
   verified separately: each ``files[].sha256`` must equal the real sha256
   of that file inside its own package.
4. Equivalent means: same normalized tree, same bytes, same normalized
   manifest, checksums verify. The fingerprint (first 8 hex of
   ``manifest-sha256.txt``) only matches the exact package and is
   deliberately not compared.
"""

import argparse
import copy
import hashlib
import json
import os
import sys
import zipfile

MANIFEST_PATH = "data/entropia-package.json"
MAX_DIFF_LINES = 50


def read_package(path):
    try:
        handle = zipfile.ZipFile(path, "r")
    except zipfile.BadZipFile:
        return None, "not a zip file: %s" % path
    except OSError as exc:
        return None, "cannot read %s: %s" % (path, exc)
    with handle:
        blobs = {}
        for info in handle.infolist():
            if info.filename.endswith("/"):
                continue
            try:
                blobs[info.filename] = handle.read(info.filename)
            except (zipfile.BadZipFile, RuntimeError, OSError) as exc:
                return None, "cannot read entry %r: %s" % (info.filename, exc)
    return blobs, None


def normalize_manifest(manifest):
    """Return (normalized, id_map). Raises ValueError when unusable."""
    if not isinstance(manifest, dict) or not isinstance(manifest.get("items"), list):
        raise ValueError("manifest has no items list")
    norm = copy.deepcopy(manifest)
    items = sorted(norm["items"],
                   key=lambda it: it.get("id") if isinstance(it, dict) else "")
    id_map = {}
    for pos, item in enumerate(items):
        if isinstance(item, dict) and isinstance(item.get("id"), str):
            id_map[item["id"]] = "ITEM%d" % pos
    sha_map = {}
    page_map = {}

    def sha_marker(digest):
        if digest not in sha_map:
            sha_map[digest] = "SHA%d" % len(sha_map)
        return sha_map[digest]

    def norm_path(path):
        for old, new in id_map.items():
            path = path.replace("items/%s/" % old, "items/%s/" % new)
        return path

    for item in items:
        if not isinstance(item, dict):
            continue
        if isinstance(item.get("id"), str):
            item["id"] = id_map[item["id"]]
        item["captured_at"] = "TIMESTAMP"
        for page in item.get("pages", []) if isinstance(item.get("pages"), list) else []:
            if not isinstance(page, dict):
                continue
            pid = page.get("page_id")
            if isinstance(pid, str) and pid not in page_map:
                page_map[pid] = "PAGE%d" % len(page_map)
            if isinstance(pid, str):
                page["page_id"] = page_map[pid]
            for entry in page.get("files", []) if isinstance(page.get("files"), list) else []:
                if not isinstance(entry, dict):
                    continue
                if isinstance(entry.get("sha256"), str):
                    entry["sha256"] = sha_marker(entry["sha256"])
                if isinstance(entry.get("path"), str):
                    entry["path"] = norm_path(entry["path"])
        for entry in item.get("files", []) if isinstance(item.get("files"), list) else []:
            if not isinstance(entry, dict):
                continue
            if isinstance(entry.get("sha256"), str):
                entry["sha256"] = sha_marker(entry["sha256"])
            if isinstance(entry.get("path"), str):
                entry["path"] = norm_path(entry["path"])
        markers = item.get("markers")
        if isinstance(markers, list):
            item["markers"] = sorted(
                markers,
                key=lambda m: (m.get("ms", 0), m.get("text", "")) if isinstance(m, dict) else (0, ""))
    norm["items"] = items
    if isinstance(norm.get("batch"), dict):
        norm["batch"]["id"] = "BATCH"
        norm["batch"]["created_at"] = "TIMESTAMP"
    if isinstance(norm.get("app"), dict):
        norm["app"]["version"] = "APPVERSION"
    return norm, id_map


def normalize_tree(blobs, id_map):
    """Map normalized relative path -> bytes for comparable entries."""
    tree = {}
    for name, data in blobs.items():
        if name == "bag-info.txt":
            continue
        if name in ("manifest-sha256.txt", "tagmanifest-sha256.txt",
                    MANIFEST_PATH):
            continue
        norm = name
        for old, new in id_map.items():
            norm = norm.replace("items/%s/" % old, "items/%s/" % new)
        tree[norm] = data
    return tree


def diff_values(a_value, b_value, location, out):
    if isinstance(a_value, dict) and isinstance(b_value, dict):
        for key in sorted(set(a_value) | set(b_value)):
            if len(out) >= MAX_DIFF_LINES:
                return
            if key not in a_value:
                out.append("%s.%s: missing in A, B=%r" % (location, key, b_value[key]))
            elif key not in b_value:
                out.append("%s.%s: A=%r, missing in B" % (location, key, a_value[key]))
            else:
                diff_values(a_value[key], b_value[key], "%s.%s" % (location, key), out)
    elif isinstance(a_value, list) and isinstance(b_value, list):
        if len(a_value) != len(b_value):
            out.append("%s: len %d != %d" % (location, len(a_value), len(b_value)))
        for pos, (a_item, b_item) in enumerate(zip(a_value, b_value)):
            if len(out) >= MAX_DIFF_LINES:
                return
            diff_values(a_item, b_item, "%s[%d]" % (location, pos), out)
    else:
        if a_value != b_value:
            out.append("%s: %r != %r" % (location, a_value, b_value))


def verify_checksums(blobs, manifest, label, out):
    """Every files[].sha256 must be the real sha of its own package file."""
    ok = True
    items = manifest.get("items", []) if isinstance(manifest, dict) else []
    for item in items if isinstance(items, list) else []:
        if not isinstance(item, dict):
            continue
        declared = []
        for page in item.get("pages", []) if isinstance(item.get("pages"), list) else []:
            if isinstance(page, dict) and isinstance(page.get("files"), list):
                declared.extend(page["files"])
        if isinstance(item.get("files"), list):
            declared.extend(item["files"])
        for entry in declared:
            if not isinstance(entry, dict) or not isinstance(entry.get("path"), str):
                continue
            zip_path = "data/" + entry["path"]
            actual = blobs.get(zip_path)
            if actual is None:
                out.append("%s: %s missing in zip" % (label, zip_path))
                ok = False
            elif hashlib.sha256(actual).hexdigest() != entry.get("sha256"):
                out.append("%s: %s sha256 mismatch" % (label, zip_path))
                ok = False
    return ok


def compare(a_path, b_path):
    differences = []
    a_blobs, error = read_package(a_path)
    if error is not None:
        return None, [error]
    b_blobs, error = read_package(b_path)
    if error is not None:
        return None, [error]
    try:
        a_manifest = json.loads(a_blobs[MANIFEST_PATH].decode("utf-8"))
        b_manifest = json.loads(b_blobs[MANIFEST_PATH].decode("utf-8"))
    except (KeyError, UnicodeDecodeError, ValueError) as exc:
        return None, ["cannot parse manifest: %s" % exc]
    try:
        a_norm, a_ids = normalize_manifest(a_manifest)
        b_norm, b_ids = normalize_manifest(b_manifest)
    except ValueError as exc:
        return None, ["cannot normalize manifest: %s" % exc]
    if not verify_checksums(a_blobs, a_manifest, "A", differences):
        pass
    if not verify_checksums(b_blobs, b_manifest, "B", differences):
        pass
    a_tree = normalize_tree(a_blobs, a_ids)
    b_tree = normalize_tree(b_blobs, b_ids)
    for name in sorted(set(a_tree) | set(b_tree)):
        if name not in a_tree:
            differences.append("tree %s: missing in A" % name)
        elif name not in b_tree:
            differences.append("tree %s: missing in B" % name)
        elif a_tree[name] != b_tree[name]:
            differences.append("tree %s: %d bytes differ"
                               % (name, len(a_tree[name])))
    for tag in ("bagit.txt",):
        if a_blobs.get(tag) != b_blobs.get(tag):
            differences.append("tag %s differs" % tag)
    diff_values(a_norm, b_norm, "manifest", differences)
    return not differences, differences


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Compare two EntropIA App v1 packages after normalization.")
    parser.add_argument("a_zip")
    parser.add_argument("b_zip")
    args = parser.parse_args(argv)
    for path in (args.a_zip, args.b_zip):
        if not os.path.isfile(path):
            print("error: file not found: %s" % path, file=sys.stderr)
            return 2
    equivalent, differences = compare(args.a_zip, args.b_zip)
    if equivalent is None:
        for line in differences:
            print(line)
        return 2
    if equivalent:
        print("EQUIVALENT: same tree, same normalized manifest, checksums verify")
        return 0
    for line in differences[:MAX_DIFF_LINES]:
        print(line)
    if len(differences) > MAX_DIFF_LINES:
        print("... and %d more" % (len(differences) - MAX_DIFF_LINES))
    return 1


if __name__ == "__main__":
    sys.exit(main())
