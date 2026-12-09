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


ITEM_DIGEST = os.path.join(TOOLS_DIR, "item-digest.py")

# Vectors from spec/package-v1.md («Digest del ítem») and the example table.
SPEC_VECTOR_ITEM = {
    "id": "v1", "revision": 1, "type": "photo",
    "captured_at": "2026-11-23T10:20:00-03:00",
    "metadata": {"title": "Ñandú", "subject": ["b", "a"]},
    "files": [{"path": "items/v1/photo.jpg", "role": "original",
               "sha256": "0" * 64, "bytes": 1, "extra": True}],
    "unknown": "ignored",
}
SPEC_VECTOR_CANONICAL = (
    '{"captured_at":"2026-11-23T10:20:00-03:00","files":[{"bytes":1,'
    '"role":"original","sha256":"' + "0" * 64 + '"}],"id":"v1",'
    '"metadata":{"subject":["b","a"],"title":"Ñandú"},'
    '"revision":1,"type":"photo"}'
)
SPEC_VECTOR_DIGEST = "a40ce8e0b58f8552d95dfdfe9e3ae5e011236587a142a784a06fdcf645da439d"
EXAMPLE_VECTORS = {
    "valid/doc-multipage.entropia.zip": (
        "98f9c345",
        {"doc01": "b764176487abc4a8f268a20604802ad03174b3270fb117b38b3c27a8495ba830"}),
    "valid/doc-revision2.entropia.zip": (
        "202bbe34",
        {"doc01": "6f2929edd6ebaa1860fb80f38275a731bfca98bff63fcb9538913a31ec651e05"}),
    "valid/interview-granted.entropia.zip": (
        "b748d4d3",
        {"ent01": "ba206e745c9a7785df84b08f1ac72d8cfd7cfdc81bac4c19b97cad52f7083f4d"}),
    "valid/mixed-pending.entropia.zip": (
        "8288ef11",
        {"doc10": "28704320dbf1c2e9e87843d432e50f87f4c972e1bb97a8cf5b471ef36644f471",
         "ent10": "e9e95e2f05b1d903d5a904b70f35a32414e3ef846e2c566185ddb251dd1578ba",
         "ent11": "0ba7ac6ce95ff36e7ae852602151b8e5b4639dbbd5bec588dbe69b03aa4ab72f"}),
    "valid/photo.entropia.zip": (
        "dff94b51",
        {"foto01": "01395ebb2ddf5b59a673242d7335d0763e4ba74a31ba3d824e057bb91dcc8011"}),
    "valid/interview-transcript-plain.entropia.zip": (
        "0b360e65",
        {"ent20": "376f3def0174ccbad61e9befece35a6d68bd2039a94162be86bb947bf9368d08"}),
    "valid/interview-transcript-diarized.entropia.zip": (
        "e7dea250",
        {"ent21": "bc831b2a9b8f73478d8bca60f235a3c77fb3f0e061324161dcb2bf3463300348"}),
}


def load_item_digest():
    import importlib.util
    spec = importlib.util.spec_from_file_location("item_digest", ITEM_DIGEST)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class TestItemDigest(unittest.TestCase):
    def test_spec_vector_canonical_form_and_digest(self):
        mod = load_item_digest()
        self.assertEqual(mod.canonical_bytes(SPEC_VECTOR_ITEM),
                         SPEC_VECTOR_CANONICAL.encode("utf-8"))
        self.assertEqual(mod.item_digest(SPEC_VECTOR_ITEM), SPEC_VECTOR_DIGEST)

    def test_path_and_file_order_do_not_change_the_digest(self):
        mod = load_item_digest()
        item = json.loads(json.dumps(SPEC_VECTOR_ITEM))
        item["files"][0]["path"] = "items/v1/renamed.jpg"
        item["files"].insert(0, {"path": "items/v1/e.jpg", "role": "edited",
                                 "sha256": "1" * 64, "bytes": 2})
        reordered = json.loads(json.dumps(item))
        reordered["files"].reverse()
        self.assertEqual(mod.item_digest(item), mod.item_digest(reordered))

    def test_marker_order_and_missing_lists(self):
        mod = load_item_digest()
        base = {"id": "e", "revision": 1, "type": "interview",
                "captured_at": "2026-11-23T11:05:00-03:00", "metadata": {},
                "files": [{"role": "audio", "sha256": "2" * 64, "bytes": 3,
                           "duration_ms": 4}],
                "consent": {"status": "pending", "start_ms": 0}}
        explicit = dict(base, participants=[], markers=[])
        self.assertEqual(mod.item_digest(base), mod.item_digest(explicit))
        a = dict(base, markers=[{"ms": 5, "text": "b"}, {"ms": 5, "text": "a"},
                                {"ms": 1, "text": "z"}])
        b = dict(base, markers=[{"ms": 1, "text": "z"}, {"ms": 5, "text": "a"},
                                {"ms": 5, "text": "b"}])
        self.assertEqual(mod.item_digest(a), mod.item_digest(b))

    def test_ack_vector(self):
        mod = load_item_digest()
        self.assertEqual(mod.ack([("b", 2), ("a", 1)]), "6408fdc5")

    def test_expected_json_carries_example_vectors(self):
        files = load_expected()["files"]
        for rel, (ack, digests) in EXAMPLE_VECTORS.items():
            with self.subTest(package=rel):
                self.assertEqual(files[rel]["ack"], ack)
                self.assertEqual(files[rel]["digests"], digests)

    def test_cli_matches_expected_json(self):
        files = load_expected()["files"]
        for rel in sorted(EXAMPLE_VECTORS):
            with self.subTest(package=rel):
                path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
                proc = run([ITEM_DIGEST, path])
                self.assertEqual(proc.returncode, 0, proc.stderr.decode()[:2000])
                out = json.loads(proc.stdout.decode("utf-8"))
                self.assertEqual(out["ack"], files[rel]["ack"])
                self.assertEqual(out["digests"], files[rel]["digests"])


class TestRecognizedText(unittest.TestCase):
    RECOGNIZED = {
        "text": "Carta de 1923: puerto y comercio.",
        "model_id": "ocr",
        "model_version": "1",
        "model_sha256": "0" * 64,
        "updated_at": "2026-11-23T10:25:00-03:00",
    }

    def test_digest_ignores_recognized_text_on_page_and_photo(self):
        mod = load_item_digest()
        photo = dict(SPEC_VECTOR_ITEM)
        with_text = json.loads(json.dumps(photo))
        with_text["recognized_text"] = dict(self.RECOGNIZED)
        self.assertEqual(mod.item_digest(photo), mod.item_digest(with_text))
        doc = {"id": "d1", "revision": 1, "type": "document",
               "captured_at": "2026-11-23T10:20:00-03:00",
               "metadata": {"title": "Doc"},
               "pages": [{"page_id": "d1-p1",
                             "files": [{"path": "items/d1/p.jpg",
                                        "role": "original",
                                        "sha256": "0" * 64, "bytes": 1}]}]}
        doc_text = json.loads(json.dumps(doc))
        doc_text["pages"][0]["recognized_text"] = dict(self.RECOGNIZED)
        self.assertEqual(mod.item_digest(doc), mod.item_digest(doc_text))

    def test_valid_examples_carry_recognized_text(self):
        for rel, get in (
            ("valid/doc-multipage.entropia.zip",
             lambda m: m["items"][0]["pages"][0]["recognized_text"]),
            ("valid/photo.entropia.zip",
             lambda m: m["items"][0]["recognized_text"]),
        ):
            with self.subTest(package=rel):
                path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
                with zipfile.ZipFile(path) as zin:
                    manifest = json.loads(
                        zin.read("data/entropia-package.json").decode("utf-8"))
                rec = get(manifest)
                for key in ("text", "model_id", "model_version",
                            "model_sha256", "updated_at"):
                    self.assertIn(key, rec, "missing %s in %s" % (key, rel))
                self.assertIsInstance(rec["text"], str)

    def test_malformed_recognized_text_is_schema_violation(self):
        rel = "invalid/recognized-text-malformed.entropia.zip"
        path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
        self.assertTrue(os.path.isfile(path), "missing example file %s" % rel)
        proc = run([VALIDATE, path, "--json"])
        self.assertEqual(proc.returncode, 1, "expected exit 1")
        report = json.loads(proc.stdout.decode("utf-8"))
        self.assertFalse(report["valid"])
        codes = [e["code"] for e in report["package"]["errors"]]
        codes += [i.get("code") for i in report.get("items", []) if i.get("code")]
        self.assertIn("schema_violation", codes)

    def test_document_item_recognized_text_rejected(self):
        rel = "invalid/recognized-text-document.entropia.zip"
        path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
        self.assertTrue(os.path.isfile(path), "missing example file %s" % rel)
        proc = run([VALIDATE, path, "--json"])
        self.assertEqual(proc.returncode, 1, "expected exit 1")
        report = json.loads(proc.stdout.decode("utf-8"))
        self.assertFalse(report["valid"])
        item_errors = [i for i in report.get("items", []) if i.get("id") == "doc01"]
        self.assertEqual(len(item_errors), 1, "expected doc01 rejection: %s" % report)
        self.assertEqual(item_errors[0].get("code"), "schema_violation")
        details = [e["detail"] for e in item_errors[0].get("errors", [])]
        self.assertTrue(
            any(d.startswith("/items/0/recognized_text") for d in details),
            "expected /items/0/recognized_text pointer: %s" % details,
        )

    def _photo_package_with_model_sha(self, tmpdir, new_sha):
        """Copy valid/photo with recognized_text.model_sha256 replaced."""
        src = os.path.join(EXAMPLES_DIR, "valid", "photo.entropia.zip")
        with zipfile.ZipFile(src, "r") as zin:
            blobs = {info.filename: zin.read(info.filename)
                     for info in zin.infolist()}
        manifest = json.loads(blobs["data/entropia-package.json"].decode("utf-8"))
        manifest["items"][0]["recognized_text"]["model_sha256"] = new_sha
        blobs["data/entropia-package.json"] = json.dumps(
            manifest, sort_keys=True, indent=2, ensure_ascii=False).encode("utf-8")
        lines = []
        for name in sorted(n for n in blobs if n.startswith("data/")):
            lines.append("%s  %s\n" % (hashlib.sha256(blobs[name]).hexdigest(), name))
        blobs["manifest-sha256.txt"] = "".join(lines).encode("utf-8")
        payload_names = [n for n in blobs if n.startswith("data/")]
        oxum = "%d.%d" % (sum(len(blobs[n]) for n in payload_names), len(payload_names))
        info_lines = []
        for line in blobs["bag-info.txt"].decode("utf-8").splitlines():
            if line.startswith("Payload-Oxum:"):
                info_lines.append("Payload-Oxum: %s" % oxum)
            else:
                info_lines.append(line)
        blobs["bag-info.txt"] = ("\n".join(info_lines) + "\n").encode("utf-8")
        tag_lines = "".join(
            "%s  %s\n" % (hashlib.sha256(blobs[t]).hexdigest(), t)
            for t in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt")
        )
        blobs["tagmanifest-sha256.txt"] = tag_lines.encode("utf-8")
        dst = os.path.join(tmpdir, "mutated.entropia.zip")
        with zipfile.ZipFile(dst, "w", zipfile.ZIP_STORED) as zout:
            for name in sorted(blobs):
                info = zipfile.ZipInfo(name, date_time=(2020, 1, 2, 3, 4, 5))
                info.compress_type = zipfile.ZIP_STORED
                info.external_attr = 0o644 << 16
                zout.writestr(info, blobs[name])
        return dst

    def test_plus_joined_pair_validates(self):
        pair = "a" * 64 + "+" + "b" * 64
        with tempfile.TemporaryDirectory() as tmp:
            path = self._photo_package_with_model_sha(tmp, pair)
            proc = run([VALIDATE, path, "--json"])
            report = json.loads(proc.stdout.decode("utf-8"))
            self.assertEqual(proc.returncode, 0, "expected exit 0: %s" % report)
            self.assertTrue(report["valid"], "expected valid: %s" % report)

    def test_malformed_model_sha256_rejected(self):
        bad_values = [
            ("uppercase", "A" * 64),
            ("short", "a" * 63),
            ("trailing-plus", "a" * 64 + "+"),
            ("empty", ""),
        ]
        for label, bad in bad_values:
            with self.subTest(sha=label):
                with tempfile.TemporaryDirectory() as tmp:
                    path = self._photo_package_with_model_sha(tmp, bad)
                    proc = run([VALIDATE, path, "--json"])
                    self.assertEqual(proc.returncode, 1, "expected exit 1 for %s" % label)
                    report = json.loads(proc.stdout.decode("utf-8"))
                    self.assertFalse(report["valid"], "expected invalid for %s" % label)
                    codes = [e["code"] for e in report["package"]["errors"]]
                    codes += [i.get("code") for i in report.get("items", []) if i.get("code")]
                    self.assertIn("schema_violation", codes, "%s: %s" % (label, report))


class TestTranscript(unittest.TestCase):
    TRANSCRIPT = {
        "segments": [
            {"start_ms": 0, "end_ms": 100, "text": "hola"},
        ],
        "models": [
            {"model_id": "moonshine-tiny-es", "model_version": "2026.01",
             "model_sha256": "0" * 64},
        ],
        "diarized": False,
        "created_at": "2026-11-23T12:00:00-03:00",
        "updated_at": "2026-11-23T12:01:00-03:00",
    }

    def test_digest_ignores_transcript(self):
        mod = load_item_digest()
        base = {"id": "e", "revision": 1, "type": "interview",
                "captured_at": "2026-11-23T11:05:00-03:00", "metadata": {},
                "files": [{"role": "audio", "sha256": "2" * 64, "bytes": 3,
                           "duration_ms": 4}],
                "consent": {"status": "pending", "start_ms": 0}}
        with_text = json.loads(json.dumps(base))
        with_text["transcript"] = json.loads(json.dumps(self.TRANSCRIPT))
        self.assertEqual(mod.item_digest(base), mod.item_digest(with_text))

    def test_valid_examples_carry_transcript(self):
        for rel, want_diarized in (
            ("valid/interview-transcript-plain.entropia.zip", False),
            ("valid/interview-transcript-diarized.entropia.zip", True),
        ):
            with self.subTest(package=rel):
                path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
                with zipfile.ZipFile(path) as zin:
                    manifest = json.loads(
                        zin.read("data/entropia-package.json").decode("utf-8"))
                tr = manifest["items"][0]["transcript"]
                for key in ("segments", "models", "diarized",
                            "created_at", "updated_at"):
                    self.assertIn(key, tr, "missing %s in %s" % (key, rel))
                self.assertEqual(tr["diarized"], want_diarized)
                self.assertTrue(tr["segments"], "segments empty in %s" % rel)
                for seg in tr["segments"]:
                    for key in ("start_ms", "end_ms", "text"):
                        self.assertIn(key, seg)
                if want_diarized:
                    self.assertTrue(all("speaker" in s for s in tr["segments"]))
                else:
                    self.assertTrue(all("speaker" not in s for s in tr["segments"]))

    def test_transcript_on_document_and_photo_rejected(self):
        for rel, item_id in (
            ("invalid/transcript-document.entropia.zip", "doc01"),
            ("invalid/transcript-photo.entropia.zip", "foto01"),
        ):
            with self.subTest(package=rel):
                path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
                self.assertTrue(os.path.isfile(path), "missing %s" % rel)
                proc = run([VALIDATE, path, "--json"])
                self.assertEqual(proc.returncode, 1, "expected exit 1: %s" % rel)
                report = json.loads(proc.stdout.decode("utf-8"))
                self.assertFalse(report["valid"])
                item_errors = [i for i in report.get("items", []) if i.get("id") == item_id]
                self.assertEqual(len(item_errors), 1, "expected %s rejection: %s" % (item_id, report))
                self.assertEqual(item_errors[0].get("code"), "schema_violation")
                details = [e["detail"] for e in item_errors[0].get("errors", [])]
                self.assertTrue(
                    any(d.startswith("/items/0/transcript") for d in details),
                    "expected /items/0/transcript pointer: %s" % details,
                )

    def test_transcript_time_violations_rejected(self):
        for rel in (
            "invalid/transcript-end-before-start.entropia.zip",
            "invalid/transcript-beyond-duration.entropia.zip",
        ):
            with self.subTest(package=rel):
                path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
                self.assertTrue(os.path.isfile(path), "missing %s" % rel)
                proc = run([VALIDATE, path, "--json"])
                self.assertEqual(proc.returncode, 1, "expected exit 1: %s" % rel)
                report = json.loads(proc.stdout.decode("utf-8"))
                self.assertFalse(report["valid"])
                item_errors = [i for i in report.get("items", []) if i.get("id") == "ent01"]
                self.assertEqual(len(item_errors), 1, "expected ent01 rejection: %s" % report)
                self.assertEqual(item_errors[0].get("code"), "transcript_out_of_bounds")

    def test_recognized_text_still_forbidden_on_interviews(self):
        rel = "invalid/recognized-text-interview.entropia.zip"
        path = os.path.join(EXAMPLES_DIR, rel.replace("/", os.sep))
        proc = run([VALIDATE, path, "--json"])
        self.assertEqual(proc.returncode, 1)
        report = json.loads(proc.stdout.decode("utf-8"))
        codes = [i.get("code") for i in report.get("items", []) if i.get("code")]
        self.assertIn("schema_violation", codes)

    def _diarized_package_with_mutation(self, tmpdir, mutate):
        """Copy valid/interview-transcript-diarized with a manifest mutation."""
        src = os.path.join(EXAMPLES_DIR, "valid",
                           "interview-transcript-diarized.entropia.zip")
        with zipfile.ZipFile(src, "r") as zin:
            blobs = {info.filename: zin.read(info.filename)
                     for info in zin.infolist()}
        manifest = json.loads(blobs["data/entropia-package.json"].decode("utf-8"))
        mutate(manifest)
        blobs["data/entropia-package.json"] = json.dumps(
            manifest, sort_keys=True, indent=2, ensure_ascii=False).encode("utf-8")
        lines = []
        for name in sorted(n for n in blobs if n.startswith("data/")):
            lines.append("%s  %s\n" % (hashlib.sha256(blobs[name]).hexdigest(), name))
        blobs["manifest-sha256.txt"] = "".join(lines).encode("utf-8")
        payload_names = [n for n in blobs if n.startswith("data/")]
        oxum = "%d.%d" % (sum(len(blobs[n]) for n in payload_names), len(payload_names))
        info_lines = []
        for line in blobs["bag-info.txt"].decode("utf-8").splitlines():
            if line.startswith("Payload-Oxum:"):
                info_lines.append("Payload-Oxum: %s" % oxum)
            else:
                info_lines.append(line)
        blobs["bag-info.txt"] = ("\n".join(info_lines) + "\n").encode("utf-8")
        tag_lines = "".join(
            "%s  %s\n" % (hashlib.sha256(blobs[t]).hexdigest(), t)
            for t in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt")
        )
        blobs["tagmanifest-sha256.txt"] = tag_lines.encode("utf-8")
        dst = os.path.join(tmpdir, "mutated.entropia.zip")
        with zipfile.ZipFile(dst, "w", zipfile.ZIP_STORED) as zout:
            for name in sorted(blobs):
                info = zipfile.ZipInfo(name, date_time=(2020, 1, 2, 3, 4, 5))
                info.compress_type = zipfile.ZIP_STORED
                info.external_attr = 0o644 << 16
                zout.writestr(info, blobs[name])
        return dst

    def _assert_item_code(self, path, item_id, code):
        proc = run([VALIDATE, path, "--json"])
        self.assertEqual(proc.returncode, 1, "expected exit 1: %s" % path)
        report = json.loads(proc.stdout.decode("utf-8"))
        self.assertFalse(report["valid"], "expected invalid: %s" % report)
        item_errors = [i for i in report.get("items", []) if i.get("id") == item_id]
        self.assertEqual(len(item_errors), 1, "expected %s rejection: %s" % (item_id, report))
        self.assertEqual(item_errors[0].get("code"), code,
                         "expected %s, got: %s" % (code, report))

    def test_swapped_segments_rejected_as_invalid(self):
        def mutate(manifest):
            segs = manifest["items"][0]["transcript"]["segments"]
            segs[0], segs[1] = segs[1], segs[0]
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "transcript_invalid")

    def test_overlapping_segments_rejected_as_invalid(self):
        def mutate(manifest):
            segs = manifest["items"][0]["transcript"]["segments"]
            segs[1]["start_ms"] = segs[0]["start_ms"] + 50
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "transcript_invalid")

    def test_missing_speaker_while_diarized_rejected(self):
        def mutate(manifest):
            del manifest["items"][0]["transcript"]["segments"][0]["speaker"]
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "transcript_invalid")

    def test_speakers_without_diarized_rejected(self):
        def mutate(manifest):
            manifest["items"][0]["transcript"]["diarized"] = False
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "transcript_invalid")

    def test_blank_text_rejected_as_invalid(self):
        def mutate(manifest):
            manifest["items"][0]["transcript"]["segments"][0]["text"] = "   "
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "transcript_invalid")

    def test_bordered_5000_char_text_accepted(self):
        # R3-002: the 1-5000 text bound counts after trimming border
        # blanks, like the phone store does; 5000 chars plus blanks fits.
        def mutate(manifest):
            manifest["items"][0]["transcript"]["segments"][0]["text"] = \
                "  " + "x" * 5000 + "  "
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            proc = run([VALIDATE, path, "--json"])
            report = json.loads(proc.stdout.decode("utf-8"))
            self.assertEqual(proc.returncode, 0, "expected exit 0: %s" % report)
            self.assertTrue(report["valid"], "expected valid: %s" % report)

    def test_bordered_5001_char_text_rejected(self):
        # R3-002: 5001 chars after trimming still exceeds the bound.
        def mutate(manifest):
            manifest["items"][0]["transcript"]["segments"][0]["text"] = \
                "  " + "x" * 5001 + "  "
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "transcript_invalid")

    def test_recognized_text_on_diarized_interview_rejected(self):
        def mutate(manifest):
            manifest["items"][0]["recognized_text"] = dict({
                "text": "x",
                "model_id": "ocr",
                "model_version": "1",
                "model_sha256": "0" * 64,
                "updated_at": "2026-11-23T10:25:00-03:00",
            })
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            self._assert_item_code(path, "ent21", "schema_violation")

    def test_transcript_joined_sha_validates(self):
        def mutate(manifest):
            manifest["items"][0]["transcript"]["models"][0]["model_sha256"] = \
                "a" * 64 + "+" + "b" * 64
        with tempfile.TemporaryDirectory() as tmp:
            path = self._diarized_package_with_mutation(tmp, mutate)
            proc = run([VALIDATE, path, "--json"])
            report = json.loads(proc.stdout.decode("utf-8"))
            self.assertEqual(proc.returncode, 0, "expected exit 0: %s" % report)
            self.assertTrue(report["valid"], "expected valid: %s" % report)

    def test_transcript_malformed_sha_rejected(self):
        bad_values = [
            ("short", "a" * 63),
            ("long", "a" * 65),
            ("uppercase", "A" * 64),
            ("trailing-plus", "a" * 64 + "+"),
            ("empty", ""),
        ]
        for label, bad in bad_values:
            with self.subTest(sha=label):
                def mutate(manifest, bad=bad):
                    manifest["items"][0]["transcript"]["models"][0]["model_sha256"] = bad
                with tempfile.TemporaryDirectory() as tmp:
                    path = self._diarized_package_with_mutation(tmp, mutate)
                    proc = run([VALIDATE, path, "--json"])
                    self.assertEqual(proc.returncode, 1, "expected exit 1 for %s" % label)
                    report = json.loads(proc.stdout.decode("utf-8"))
                    self.assertFalse(report["valid"], "expected invalid for %s" % label)
                    codes = [e["code"] for e in report["package"]["errors"]]
                    codes += [i.get("code") for i in report.get("items", []) if i.get("code")]
                    self.assertIn("schema_violation", codes, "%s: %s" % (label, report))


if __name__ == "__main__":
    unittest.main()
