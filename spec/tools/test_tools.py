#!/usr/bin/env python3
"""Tests for the fase-1 package tools (stdlib unittest only).

- Determinism: make-examples into a temp dir is byte-identical to spec/examples/.
- Validator: result over every example equals spec/examples/expected.json.
- Comparer: equivalent for re-zipped content with new ids/timestamps,
  different for a changed byte.

Run: python3 -I -m unittest discover -s spec/tools -v
"""

import hashlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
import zipfile

TOOLS_DIR = os.path.dirname(os.path.abspath(__file__))
SPEC_DIR = os.path.dirname(TOOLS_DIR)
EXAMPLES_DIR = os.path.join(SPEC_DIR, "examples")
EXPECTED_PATH = os.path.join(EXAMPLES_DIR, "expected.json")
VALIDATE = os.path.join(TOOLS_DIR, "validate-package.py")
MAKE_EXAMPLES = os.path.join(TOOLS_DIR, "make-examples.py")
COMPARE = os.path.join(TOOLS_DIR, "compare-package.py")


def run(argv, **kw):
    return subprocess.run(
        [sys.executable, "-I"] + argv,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        **kw,
    )


def read_tree(root):
    out = {}
    for dirpath, _dirnames, filenames in os.walk(root):
        for name in filenames:
            full = os.path.join(dirpath, name)
            rel = os.path.relpath(full, root)
            with open(full, "rb") as handle:
                out[rel.replace(os.sep, "/")] = handle.read()
    return out


def load_expected():
    with open(EXPECTED_PATH, "r", encoding="utf-8") as handle:
        return json.load(handle)


class TestMakeExamplesDeterminism(unittest.TestCase):
    def test_generated_tree_is_byte_identical(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc = run([MAKE_EXAMPLES, "--out", tmp])
            self.assertEqual(
                proc.returncode, 0, "make-examples failed: %s" % proc.stderr.decode()[:2000]
            )
            fresh = read_tree(tmp)
            committed = read_tree(EXAMPLES_DIR)
            # expected.json itself must be deterministic too: compare parsed
            # form as well so key order never masks a real difference.
            self.assertEqual(
                json.loads(fresh.pop("expected.json").decode("utf-8")),
                json.loads(committed.pop("expected.json").decode("utf-8")),
                "expected.json differs between fresh generation and committed copy",
            )
            self.assertEqual(
                set(fresh), set(committed),
                "file sets differ: only-fresh=%s only-committed=%s"
                % (sorted(set(fresh) - set(committed)), sorted(set(committed) - set(fresh))),
            )
            for rel in sorted(fresh):
                self.assertEqual(
                    hashlib.sha256(fresh[rel]).hexdigest(),
                    hashlib.sha256(committed[rel]).hexdigest(),
                    "byte difference in %s" % rel,
                )

    def test_examples_under_size_budget(self):
        total = 0
        for _dirpath, _dirnames, filenames in os.walk(EXAMPLES_DIR):
            for name in filenames:
                total += os.path.getsize(os.path.join(_dirpath, name))
        self.assertLessEqual(total, 2 * 1024 * 1024, "spec/examples over ~2 MB: %d" % total)


class TestValidatorAgainstExpected(unittest.TestCase):
    def test_every_example_matches_expected_json(self):
        expected = load_expected()["files"]
        self.assertTrue(expected, "expected.json has no files")
        for rel in sorted(expected):
            with self.subTest(package=rel):
                entry = expected[rel]
                path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
                self.assertTrue(os.path.isfile(path), "missing example file %s" % rel)
                argv = [VALIDATE, path, "--json"] + list(entry.get("validator_flags", []))
                proc = run(argv)
                try:
                    report = json.loads(proc.stdout.decode("utf-8"))
                except ValueError:
                    self.fail(
                        "validator --json not JSON for %s (rc=%d): %s"
                        % (rel, proc.returncode, proc.stdout[:500])
                    )
                result = entry["result"]
                if result == "valid":
                    self.assertEqual(proc.returncode, 0, "expected exit 0: %s" % report)
                    self.assertTrue(report["valid"], "expected valid: %s" % report)
                    for skip in entry.get("skipped", []):
                        match = [i for i in report["items"] if i["id"] == skip["id"]]
                        self.assertEqual(len(match), 1, "skipped item %s missing" % skip["id"])
                        self.assertEqual(match[0]["status"], "skipped")
                elif result == "rejected":
                    self.assertEqual(proc.returncode, 1, "expected exit 1: %s" % report)
                    self.assertFalse(report["valid"], "expected invalid: %s" % report)
                    codes = [e["code"] for e in report["package"]["errors"]]
                    codes += [i.get("code") for i in report.get("items", []) if i.get("code")]
                    self.assertIn(
                        entry["code"], codes, "code %s not reported: %s" % (entry["code"], report)
                    )
                    if entry.get("scope") == "package":
                        self.assertIn(entry["code"], [e["code"] for e in report["package"]["errors"]])
                    if entry.get("scope") == "item":
                        self.assertIn(
                            entry["code"],
                            [i.get("code") for i in report.get("items", []) if i.get("code")],
                        )
                else:
                    self.fail("bad expected result %r for %s" % (result, rel))


def _rezip_with_new_ids(src_zip, dst_zip, new_batch, id_map, new_date):
    """Re-zip src content with different ids/timestamps (same bytes)."""
    with zipfile.ZipFile(src_zip, "r") as zin:
        blobs = {info.filename: zin.read(info.filename) for info in zin.infolist()}
    manifest = json.loads(blobs["data/entropia-package.json"].decode("utf-8"))
    manifest["batch"]["id"] = new_batch
    manifest["batch"]["created_at"] = new_date
    manifest["app"]["version"] = "9.9.9"
    for item in manifest["items"]:
        item["id"] = id_map.get(item["id"], item["id"])
        item["captured_at"] = new_date
        for page in item.get("pages", []):
            page["page_id"] = id_map.get(page["page_id"], page["page_id"])
            for f in page["files"]:
                for old, new in id_map.items():
                    f["path"] = f["path"].replace("items/%s/" % old, "items/%s/" % new)
        for f in item.get("files", []):
            for old, new in id_map.items():
                f["path"] = f["path"].replace("items/%s/" % old, "items/%s/" % new)
    new_blobs = {}
    for name, blob in blobs.items():
        new_name = name
        for old, new in id_map.items():
            new_name = new_name.replace("items/%s/" % old, "items/%s/" % new)
        if new_name == "data/entropia-package.json":
            blob = json.dumps(manifest, sort_keys=True, indent=2).encode("utf-8")
        new_blobs[new_name] = blob
    # manifest-sha256 follows renamed paths with same hashes.
    lines = []
    for name in sorted(n for n in new_blobs if n.startswith("data/")):
        lines.append(
            "%s  %s\n" % (hashlib.sha256(new_blobs[name]).hexdigest(), name)
        )
    new_blobs["manifest-sha256.txt"] = "".join(lines).encode("utf-8")
    for tag in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt"):
        digest = hashlib.sha256(new_blobs[tag]).hexdigest()
        # rebuild tagmanifest deterministically
    tag_lines = "".join(
        "%s  %s\n" % (hashlib.sha256(new_blobs[t]).hexdigest(), t)
        for t in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt")
    )
    new_blobs["tagmanifest-sha256.txt"] = tag_lines.encode("utf-8")
    # Payload-Oxum: bag-info keeps oxum but drops dates; recompute counts.
    payload_names = [n for n in new_blobs if n.startswith("data/")]
    oxum = "%d.%d" % (sum(len(new_blobs[n]) for n in payload_names), len(payload_names))
    info_lines = []
    for line in new_blobs["bag-info.txt"].decode("utf-8").splitlines():
        if line.startswith("Payload-Oxum:"):
            info_lines.append("Payload-Oxum: %s" % oxum)
        else:
            info_lines.append(line)
    new_blobs["bag-info.txt"] = ("\n".join(info_lines) + "\n").encode("utf-8")
    tag_lines = "".join(
        "%s  %s\n" % (hashlib.sha256(new_blobs[t]).hexdigest(), t)
        for t in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt")
    )
    new_blobs["tagmanifest-sha256.txt"] = tag_lines.encode("utf-8")
    with zipfile.ZipFile(dst_zip, "w", zipfile.ZIP_STORED) as zout:
        for name in sorted(new_blobs):
            info = zipfile.ZipInfo(name, date_time=(2020, 1, 2, 3, 4, 5))
            info.compress_type = zipfile.ZIP_STORED
            info.external_attr = 0o644 << 16
            zout.writestr(info, new_blobs[name])


class TestComparePackage(unittest.TestCase):
    def test_equivalent_after_id_and_timestamp_change(self):
        expected = load_expected()["files"]
        valid_rel = sorted(
            r for r, e in expected.items() if r.startswith("valid/") and e["result"] == "valid"
        )[0]
        src = os.path.join(EXAMPLES_DIR, valid_rel.replace("/", os.sep))
        with tempfile.TemporaryDirectory() as tmp:
            other = os.path.join(tmp, "renamed.entropia.zip")
            with zipfile.ZipFile(src, "r") as zin:
                manifest = json.loads(zin.read("data/entropia-package.json").decode("utf-8"))
            id_map = {}
            for item in manifest["items"]:
                id_map[item["id"]] = "zz-" + item["id"]
                for page in item.get("pages", []):
                    id_map[page["page_id"]] = "zz-" + page["page_id"]
            _rezip_with_new_ids(src, other, "zz-batch", id_map, "2001-01-01T00:00:00-03:00")
            proc = run([COMPARE, src, other])
            self.assertEqual(
                proc.returncode, 0, "expected equivalent: %s" % proc.stdout.decode()[:2000]
            )

    def test_different_after_one_changed_byte(self):
        expected = load_expected()["files"]
        valid_rel = sorted(
            r for r, e in expected.items() if r.startswith("valid/") and e["result"] == "valid"
        )[0]
        src = os.path.join(EXAMPLES_DIR, valid_rel.replace("/", os.sep))
        with tempfile.TemporaryDirectory() as tmp:
            other = os.path.join(tmp, "changed.entropia.zip")
            with zipfile.ZipFile(src, "r") as zin:
                names = zin.namelist()
                blobs = {n: zin.read(n) for n in names}
            target = sorted(n for n in names if n.endswith(".jpg"))[0]
            blob = bytearray(blobs[target])
            blob[-3] ^= 0xFF  # change one content byte, keep length
            blobs[target] = bytes(blob)
            # fix manifest hashes so the change reads as content drift, not corruption
            lines = []
            for line in blobs["manifest-sha256.txt"].decode("utf-8").splitlines():
                digest, _sep, name = line.partition("  ")
                if name == target:
                    digest = hashlib.sha256(blobs[target]).hexdigest()
                lines.append("%s  %s" % (digest, name))
            blobs["manifest-sha256.txt"] = ("\n".join(lines) + "\n").encode("utf-8")
            with zipfile.ZipFile(other, "w", zipfile.ZIP_STORED) as zout:
                for name in names:
                    info = zipfile.ZipInfo(name, date_time=(2026, 11, 23, 10, 15, 0))
                    info.compress_type = zipfile.ZIP_STORED
                    info.external_attr = 0o644 << 16
                    zout.writestr(info, blobs[name])
            proc = run([COMPARE, src, other])
            self.assertNotEqual(proc.returncode, 0, "expected different packages")
            self.assertTrue(proc.stdout.strip(), "comparer should print differences")


if __name__ == "__main__":
    unittest.main()
