#!/usr/bin/env python3
"""Reference item digest and acknowledgement for EntropIA App v1 (stdlib only).

Usage:
    python3 -I spec/tools/item-digest.py <package.entropia.zip>

Prints JSON ``{"ack": ..., "digests": {item_id: digest}}`` for the package:

* ``digests`` holds the digest of every item in the manifest (spec section
  «Digest del ítem»), skipped interviews included.
* ``ack`` is the acknowledgement Lite/Pro reaches after a clean import of the
  package on its own (spec section «Acuse de recibo»): interviews whose
  consent is not ``granted`` are skipped and stay out of it.

The script does not validate the package; run ``validate-package.py`` first.
"""

import hashlib
import json
import sys
import zipfile

MANIFEST_PATH = "data/entropia-package.json"

META = ("title", "description", "date", "creator", "coverage",
        "language", "source", "subject", "rights")
CONSENT = ("status", "start_ms", "end_ms", "marked_later", "formula",
           "formula_version", "allow_transcription_service",
           "allow_cloud_storage")


def pick(obj, keys):
    return {k: obj[k] for k in keys if k in obj}


def file_view(f):
    # path stays out: the app may renumber file names without changing content.
    return pick(f, ("role", "sha256", "bytes", "duration_ms"))


def by_role(files):
    return sorted((file_view(f) for f in files), key=lambda f: f["role"])


def project(item):
    """Keep only the fields this spec defines, in their canonical order."""
    out = pick(item, ("id", "revision", "type", "captured_at"))
    out["metadata"] = pick(item["metadata"], META)
    if item["type"] == "document":
        out["pages"] = [{"page_id": p["page_id"], "files": by_role(p["files"])}
                        for p in item["pages"]]
    else:
        out["files"] = by_role(item["files"])
    if item["type"] == "interview":
        out["participants"] = [pick(p, ("name", "role"))
                               for p in item.get("participants", [])]
        out["consent"] = pick(item["consent"], CONSENT)
        out["markers"] = sorted(
            (pick(m, ("ms", "text")) for m in item.get("markers", [])),
            key=lambda m: (m["ms"], m["text"].encode("utf-8")))
    return out


def canonical_bytes(item):
    """JCS (RFC 8785) form of the projection; equal to sorted compact JSON
    for this schema's types (text, integers, booleans, no decimals)."""
    return json.dumps(project(item), sort_keys=True, separators=(",", ":"),
                      ensure_ascii=False).encode("utf-8")


def item_digest(item):
    return hashlib.sha256(canonical_bytes(item)).hexdigest()


def ack(pairs):
    """First 8 hex chars of sha256 over sorted ``<id>:<revision>\\n`` lines."""
    ordered = sorted(pairs, key=lambda pair: pair[0].encode("utf-8"))
    lines = "".join("%s:%d\n" % (item_id, revision)
                    for item_id, revision in ordered)
    return hashlib.sha256(lines.encode("utf-8")).hexdigest()[:8]


def is_skipped(item):
    return (item.get("type") == "interview"
            and item.get("consent", {}).get("status") != "granted")


def package_report(manifest):
    items = manifest["items"]
    return {
        "ack": ack([(i["id"], i["revision"]) for i in items
                    if not is_skipped(i)]),
        "digests": {i["id"]: item_digest(i) for i in items},
    }


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        sys.stderr.write(__doc__ or "")
        return 2
    try:
        with zipfile.ZipFile(argv[0]) as archive:
            manifest = json.loads(archive.read(MANIFEST_PATH).decode("utf-8"))
    except (OSError, KeyError, ValueError, zipfile.BadZipFile) as exc:
        sys.stderr.write("cannot read manifest: %s\n" % exc)
        return 1
    try:
        report = package_report(manifest)
    except (KeyError, TypeError, AttributeError) as exc:
        # Structurally invalid manifest: run validate-package.py first.
        sys.stderr.write("invalid manifest (run validate-package.py): %r\n" % (exc,))
        return 1
    json.dump(report, sys.stdout, sort_keys=True, indent=2,
              ensure_ascii=False)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
