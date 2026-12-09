#!/usr/bin/env python3
"""Reference validator for the EntropIA App v1 package contract.

Usage:
    python3 -I spec/tools/validate-package.py <package.zip> [--json]
        [--max-file-bytes N] [--max-manifest-bytes N]
        [--max-tag-file-bytes N] [--max-entries N] [--max-total-bytes N]

Exit status: 0 when the package is valid (skipped pending/denied interviews
are not errors), 1 when the package or any item is rejected, 2 on CLI errors.

Output uses exactly the stable snake_case error codes of
``spec/package-v1.md`` ("Codigos de error"). Skipped interviews
(``pending``/``denied`` consent) are reported as skipped, never as errors.

What is checked (every rule of the spec that a single package can show):

* Zip safety: absolute paths / backslashes (``absolute_path``), ``..``
  segments (``path_traversal``), symlinks (``symlink_entry``), encrypted
  entries (``encrypted_entry``), exact duplicate names (``duplicate_entry``),
  case/Unicode collisions on NFC + casefold (``case_collision``), entry-count
  cap read from the end-of-central-directory record before the index is
  opened (``too_many_entries``), per-entry decompressed size cap counted on
  the bytes actually produced by the decompressor (``file_too_large``),
  total decompressed size cap (``package_too_large``),
  manifest/tag-file caps enforced before parsing
  (``manifest_too_large``, ``tag_file_too_large``).
* BagIt: required tag files (``missing_tag_file``), ``bagit.txt``
  declaration lines (``invalid_bagit_declaration``), no ``fetch.txt``
  (``fetch_txt_present``), ``manifest-sha256.txt`` cross-check against the
  real bytes (``checksum_mismatch``: package scope, the whole package is
  rejected per L2), ``Payload-Oxum`` (``payload_oxum_mismatch``),
  ``tagmanifest-sha256.txt`` (``tagmanifest_mismatch``).
* Manifest: must be valid JSON (``invalid_manifest``), ``schema_version``
  above 1 is rejected (``future_schema_version``), and the structural rules
  of ``package-v1.schema.json`` are re-implemented in plain Python below
  (``schema_violation``), including the optional ``recognized_text`` shape
  (``text``, ``model_id``, ``model_version``, ``model_sha256``,
  ``updated_at`` with RFC 3339 zone, item-level only on ``photo``). Covered schema keywords: ``type``, ``required``,
  ``enum``, ``const``/``false`` (prohibitions such as ``duration_ms`` outside
  ``audio`` or ``files`` on a ``document``), ``pattern``, ``minLength`` /
  ``maxLength``, ``minimum`` / ``maximum``, ``minItems`` / ``maxItems``,
  ``format: date-time`` (RFC 3339 with zone, via ``datetime.fromisoformat``),
  ``properties`` / ``allOf`` / ``if`` / ``then`` / ``else``. Not a full JSON
  Schema engine: ``additionalProperties`` is always ignored (unknown fields
  are allowed, as the contract requires), and no other keywords apply.
* Cross-checks ``files[]`` vs BagIt: unknown path in the zip
  (``missing_file``), stray file entry outside ``data/`` that is not a tag
  file (``unexpected_entry``), ``data/`` file referenced nowhere
  (``unreferenced_file``), one path in two ``files[]``
  (``duplicate_file_reference``), ``files[].sha256`` vs the manifest line
  (``manifest_sha_mismatch``, item), ``files[].bytes`` vs the real bytes
  (``byte_count_mismatch``, item).
* Structure: ``item.id`` / ``page_id`` unique in the package
  (``duplicate_item_id`` / ``duplicate_page_id``: every involved item is
  rejected), exactly one ``original`` per page (``page_two_originals``),
  ``edited`` requires its ``original`` (``edited_without_original``),
  interviews carry exactly one ``audio`` file and documents/photos carry no
  ``audio`` (reported as ``extension_role_mismatch``; see Precedence above).
* Formats: JPEG signature ``FF D8`` (``content_extension_mismatch``),
  SOF dimensions with a 100 MP cap (``image_too_large``), missing EOI or a
  cut segment (``jpeg_truncated``), invalid/reserved markers in the header or
  in the entropy segment (``jpeg_corrupt``); ADTS frame scan with the same
  rules as ``scripts/adts-info.py`` (syncword, zero layer bits, LC profile,
  consistent stream) requiring 48 kHz mono (``not_aac_lc``); ``duration_ms``
  against the counted frames with ``|declared - computed| <= 22 ms``
  (``duration_mismatch``); ``granted`` consent windows and marker positions
  against the counted duration (``consent_out_of_bounds``,
  ``marker_out_of_bounds``).

JPEG "danado en el medio" limit (stdlib only, no decoder): the validator
checks the signature, the full marker sequence, the SOF dimensions, the
presence of EOI as the last two bytes, and that every ``FF`` byte inside the
entropy segment is a legal escape (``FF 00``), a restart marker, or EOI.
Damage that only flips DCT coefficients without breaking the marker
structure can only be seen by fully decoding the image, so it is NOT claimed
as detected. Files that fail the signature check report
``content_extension_mismatch``; files with SOI but a broken middle report
``jpeg_corrupt``; files without a terminal EOI report ``jpeg_truncated``.

Single-package limits (documented, not bugs): ``revision_content_conflict``,
``original_changed`` and ``audio_changed`` compare revisions across imports,
so a lone package cannot exhibit them and this validator never emits them.
Precedence: every applicable package error is listed; each item reports all
of its errors with the first one as its primary code. Where the schema
``path`` pattern and the role/extension rule overlap, the more specific
``extension_role_mismatch`` wins over ``schema_violation``. Two examples
cascade by design (see ``spec/package-v1.md`` "Precedencia de códigos"):
``encrypted`` is unreadable so ``checksum_mismatch`` and
``payload_oxum_mismatch`` follow, and ``unicode-collision`` names cannot be
schema-valid references so the extra files are also ``unreferenced_file``.

Every content stream is read with a 1 MiB buffer; per-entry hashes and byte
counts come from those streamed bytes, never from zip metadata. The
``--max-*`` overrides exist only so the tiny committed examples can trigger
the large-limit rules; ``make-examples`` records their use in
``expected.json``.
"""

import argparse
import hashlib
import json
import os
import re
import struct
import sys
import unicodedata
import zipfile
from datetime import datetime

BUF_SIZE = 1024 * 1024
MAX_FILE_BYTES = 1073741824
MAX_MANIFEST_BYTES = 10 * 1024 * 1024
MAX_TAG_FILE_BYTES = 10 * 1024 * 1024
MAX_ENTRIES = 100000
MAX_TOTAL_BYTES = 100 * 1024 * 1024 * 1024
IMAGE_MAX_PIXELS = 100 * 1000 * 1000
KNOWN_SCHEMA_VERSION = 1
# One ADTS frame at 48 kHz lasts 1024/48000 s = 21.333... ms. The rule is
# |declared - computed| <= 22 ms: one frame plus rounding to the millisecond.
DURATION_TOLERANCE_MS = 22
AUDIO_SAMPLE_RATE = 48000
AUDIO_CHANNELS = 1
ADTS_SAMPLE_RATES = (
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
    16000, 12000, 11025, 8000, 7350,
)

TAG_FILES = ("bagit.txt", "bag-info.txt", "manifest-sha256.txt", "tagmanifest-sha256.txt")
MANIFEST_ZIP_PATH = "data/entropia-package.json"

ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")
MODEL_SHA_RE = re.compile(r"^[0-9a-f]{64}(\+[0-9a-f]{64})*$")
TRANSCRIPT_SHA_RE = re.compile(r"^[0-9a-f]{64}(\+[0-9a-f]{64})*$")
# T4 S5: wall-clock vs frame-count tolerance for transcript segments,
# same 1 500 ms the phone applies when saving (MARKER_OVERRUN). Segments
# past duration + this tolerance are transcript_out_of_bounds.
TRANSCRIPT_OVERRUN_TOLERANCE_MS = 1500
PATH_RE = re.compile(
    r"^items/[A-Za-z0-9][A-Za-z0-9_.-]{0,99}(/[A-Za-z0-9][A-Za-z0-9_.-]{0,99})+\.(jpg|aac)$"
)
APP_VERSION_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(-[A-Za-z0-9.-]+)?$")
LANGUAGE_RE = re.compile(r"^[a-z]{2,3}(-[A-Za-z0-9]{2,8})?$")
DRIVE_RE = re.compile(r"^[A-Za-z]:")


# --------------------------------------------------------------------------
# Small helpers


class Issue:
    def __init__(self, code, detail):
        self.code = code
        self.detail = detail

    def to_dict(self):
        return {"code": self.code, "detail": self.detail}


def is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def parse_rfc3339(value):
    """Return an aware datetime or None. Accepts a trailing Z (UTC)."""
    if not isinstance(value, str):
        return None
    text = value.strip()
    if text.endswith(("Z", "z")):
        text = text[:-1] + "+00:00"
    try:
        moment = datetime.fromisoformat(text)
    except ValueError:
        return None
    if moment.tzinfo is None:
        return None
    return moment


# --------------------------------------------------------------------------
# Zip pre-checks


def eocd_entry_count(path):
    """Entry count from the end-of-central-directory record (before index).

    Returns None when the record is absent or uses Zip64 markers, in which
    case the caller falls back to the central-directory length.
    """
    with open(path, "rb") as handle:
        handle.seek(0, os.SEEK_END)
        size = handle.tell()
        tail = min(size, 65535 + 22)
        handle.seek(size - tail)
        buf = handle.read()
    idx = buf.rfind(b"PK\x05\x06")
    if idx < 0 or len(buf) - idx < 22:
        return None
    total = struct.unpack("<H", buf[idx + 10:idx + 12])[0]
    if total == 0xFFFF:
        return None
    return total


def stream_entry(zip_file, info):
    """Yield 1 MiB chunks while returning (size, sha256) of real bytes."""
    digest = hashlib.sha256()
    size = 0
    with zip_file.open(info, "r") as handle:
        while True:
            chunk = handle.read(BUF_SIZE)
            if not chunk:
                break
            digest.update(chunk)
            size += len(chunk)
            yield chunk
    return size, digest.hexdigest()


def read_entry_capped(zip_file, info, cap):
    """Read an entry streaming; return (data_or_None, size, sha, over_cap)."""
    digest = hashlib.sha256()
    size = 0
    parts = []
    over_cap = False
    with zip_file.open(info, "r") as handle:
        while True:
            chunk = handle.read(BUF_SIZE)
            if not chunk:
                break
            digest.update(chunk)
            size += len(chunk)
            if size > cap:
                over_cap = True
            if not over_cap:
                parts.append(chunk)
    data = None if over_cap else b"".join(parts)
    return data, size, digest.hexdigest(), over_cap


# --------------------------------------------------------------------------
# ADTS scan (same rules as scripts/adts-info.py: syncword, zero layer bits,
# LC profile, consistent stream). Streaming variant for the validator.


class AdtsScanError(ValueError):
    pass


class AdtsStreamScanner:
    """Incremental ADTS frame walker over 1 MiB chunks."""

    def __init__(self):
        self.buf = bytearray()
        self.frames = 0
        self.samples = 0
        self.sample_rate = None
        self.channels = None
        self.error = None

    def feed(self, chunk):
        if self.error is not None:
            return
        self.buf += chunk
        try:
            self._drain(False)
        except AdtsScanError as exc:
            self.error = str(exc)

    def finish(self):
        if self.error is not None:
            raise AdtsScanError(self.error)
        try:
            self._drain(True)
        except AdtsScanError as exc:
            raise AdtsScanError(str(exc))
        if self.frames == 0:
            raise AdtsScanError("no complete ADTS frame found")
        duration_ms = int(self.samples * 1000 / self.sample_rate + 0.5)
        return {
            "frames": self.frames,
            "sample_rate": self.sample_rate,
            "channels": self.channels,
            "duration_ms": duration_ms,
            "trailing_bytes": len(self.buf),
        }

    def _drain(self, final):
        buf = self.buf
        while True:
            if len(buf) < 7:
                break
            if buf[0] != 0xFF or (buf[1] & 0xF0) != 0xF0:
                if self.frames == 0:
                    raise AdtsScanError("invalid syncword")
                break
            if (buf[1] & 0x06) != 0:
                raise AdtsScanError("invalid layer bits")
            protection_absent = buf[1] & 0x01
            header_len = 7 if protection_absent else 9
            if len(buf) < header_len:
                break
            profile = (buf[2] >> 6) & 0x03
            if profile != 1:
                raise AdtsScanError("profile is not LC")
            rate_index = (buf[2] >> 2) & 0x0F
            if rate_index >= len(ADTS_SAMPLE_RATES):
                raise AdtsScanError("invalid sample rate index")
            rate = ADTS_SAMPLE_RATES[rate_index]
            channels = ((buf[2] & 0x01) << 2) | (buf[3] >> 6)
            frame_length = ((buf[3] & 0x03) << 11) | (buf[4] << 3) | (buf[5] >> 5)
            if frame_length < header_len:
                raise AdtsScanError("frame too short")
            if len(buf) < frame_length:
                if final:
                    break
                # Wait for more chunks; keep a bounded tail only if the
                # declared frame is sane (<= 8 KiB); larger claims with
                # short buffers are treated as trailing garbage at finish.
                if frame_length > 8192 and len(buf) > 8192:
                    break
                break
            blocks = buf[6] & 0x03
            if self.sample_rate is None:
                self.sample_rate = rate
                self.channels = channels
            elif rate != self.sample_rate or channels != self.channels:
                raise AdtsScanError("inconsistent stream")
            self.frames += 1
            self.samples += (blocks + 1) * 1024
            del buf[:frame_length]


def scan_adts_stream(zip_file, info):
    scanner = AdtsStreamScanner()
    with zip_file.open(info, "r") as handle:
        while True:
            chunk = handle.read(BUF_SIZE)
            if not chunk:
                break
            scanner.feed(chunk)
            if scanner.error is not None:
                raise AdtsScanError(scanner.error)
    return scanner.finish()


# --------------------------------------------------------------------------
# JPEG scan (stdlib only, no decoder)


class JpegScanError(ValueError):
    def __init__(self, kind, detail):
        super().__init__(detail)
        self.kind = kind  # "truncated" | "corrupt" | "too_large" | "no_signature"
        self.detail = detail


_STANDALONE = {0x01} | set(range(0xD0, 0xD8))
_SOF = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}


class JpegStreamScanner:
    """Marker-structure walk over 1 MiB chunks (header then entropy)."""

    def __init__(self):
        self.buf = bytearray()
        self.pos = 0  # bytes consumed, informational (error messages)
        self.width = None
        self.height = None
        self.state = "header"  # header | entropy | done
        self.after_eoi = False
        self.pending_skip = 0  # body bytes of a huge segment still to drop
        self.carry_ff = False  # previous entropy chunk ended with 0xFF
        self.soi_done = False

    def feed(self, chunk, eof=False):
        self.buf += chunk
        if self.state == "header":
            self._drain_header(eof)
        elif self.state == "entropy":
            self._drain_entropy(eof)
        elif chunk:
            self.after_eoi = True
        if eof:
            self._check_tail()

    def _discard_skip(self, eof):
        if self.pending_skip > 0:
            drop = min(self.pending_skip, len(self.buf))
            del self.buf[:drop]
            self.pos += drop
            self.pending_skip -= drop
            if self.pending_skip > 0:
                if eof:
                    raise JpegScanError("truncated", "cut inside segment")
                return False
        return True

    def _drain_header(self, eof):
        if not self.soi_done:
            if len(self.buf) < 2:
                if eof:
                    raise JpegScanError("truncated", "file shorter than SOI")
                return
            if self.buf[0] != 0xFF or self.buf[1] != 0xD8:
                raise JpegScanError("no_signature", "missing JPEG SOI")
            del self.buf[:2]
            self.pos += 2
            self.soi_done = True
        while True:
            if not self._discard_skip(eof):
                return
            if len(self.buf) < 2:
                if eof:
                    raise JpegScanError("truncated", "cut inside marker header")
                return
            if self.buf[0] != 0xFF:
                raise JpegScanError(
                    "corrupt", "invalid marker sequence at offset %d" % self.pos)
            code = self.buf[1]
            if code == 0xFF:
                del self.buf[:1]
                self.pos += 1
                continue
            if code == 0x00:
                raise JpegScanError(
                    "corrupt", "stuffed zero outside scan at offset %d" % self.pos)
            if code == 0xD9:
                del self.buf[:2]
                self.pos += 2
                self.state = "done"
                if self.buf:
                    self.after_eoi = True
                    self.pos += len(self.buf)
                    del self.buf[:]
                return
            if code in _STANDALONE or code == 0xD8:
                if code == 0xD8:
                    raise JpegScanError(
                        "corrupt", "unexpected SOI at offset %d" % self.pos)
                if code == 0x01:
                    raise JpegScanError(
                        "corrupt", "reserved TEM marker at offset %d" % self.pos)
                del self.buf[:2]
                self.pos += 2
                continue
            if len(self.buf) < 4:
                if eof:
                    raise JpegScanError("truncated", "cut inside segment length")
                return
            seg_len = (self.buf[2] << 8) | self.buf[3]
            if seg_len < 2:
                raise JpegScanError(
                    "corrupt", "bad segment length at offset %d" % self.pos)
            total = 2 + seg_len
            if len(self.buf) >= total:
                if code in _SOF and self.width is None:
                    if seg_len < 8:
                        raise JpegScanError(
                            "corrupt", "bad SOF length at offset %d" % self.pos)
                    height = (self.buf[5] << 8) | self.buf[6]
                    width = (self.buf[7] << 8) | self.buf[8]
                    if width <= 0 or height <= 0:
                        raise JpegScanError("corrupt", "empty SOF dimensions")
                    self.width = width
                    self.height = height
                is_sos = code == 0xDA
                del self.buf[:total]
                self.pos += total
                if is_sos:
                    self.state = "entropy"
                    return
                continue
            if total > BUF_SIZE:
                # Huge segment: consume marker + length, skip the body as it
                # streams through (memory stays near one buffer).
                del self.buf[:4]
                self.pos += 4
                self.pending_skip += total - 4
                continue
            if eof:
                raise JpegScanError(
                    "truncated", "cut inside segment at offset %d" % self.pos)
            return

    def _escape(self, nxt):
        if nxt == 0x00 or 0xD0 <= nxt <= 0xD7:
            return False
        if nxt == 0xD9:
            return True
        raise JpegScanError(
            "corrupt", "invalid marker 0xFF%02X in entropy data" % nxt)

    def _drain_entropy(self, eof):
        data = bytes(self.buf)
        del self.buf[:]
        i = 0
        n = len(data)
        if self.carry_ff:
            self.carry_ff = False
            if n == 0:
                if eof:
                    raise JpegScanError("truncated", "cut after escape byte")
                return
            self.pos += 2  # carried 0xFF plus this byte
            if self._escape(data[0]):
                rest = data[1:]
                if rest:
                    self.after_eoi = True
                self.pos += len(rest)
                self.state = "done"
                return
            i = 1
        while i < n:
            at = data.find(0xFF, i)
            if at < 0:
                self.pos += n - i
                return
            self.pos += at - i
            if at + 1 >= n:
                self.carry_ff = True
                return
            nxt = data[at + 1]
            self.pos += 2
            if nxt == 0x00 or 0xD0 <= nxt <= 0xD7:
                i = at + 2
                continue
            if nxt == 0xD9:
                rest = data[at + 2:]
                if rest:
                    self.after_eoi = True
                self.pos += len(rest)
                self.state = "done"
                return
            raise JpegScanError(
                "corrupt", "invalid marker 0xFF%02X in entropy data" % nxt)

    def _check_tail(self):
        if self.state == "done":
            if self.after_eoi:
                raise JpegScanError("corrupt", "trailing bytes after EOI")
            return
        if self.state == "entropy" and self.carry_ff:
            raise JpegScanError("truncated", "cut after escape byte")
        raise JpegScanError("truncated", "missing EOI")

    def result(self):
        pixels = None
        if self.width is not None and self.height is not None:
            pixels = self.width * self.height
        return {"width": self.width, "height": self.height, "pixels": pixels}


def scan_jpeg_stream(zip_file, info):
    scanner = JpegStreamScanner()
    with zip_file.open(info, "r") as handle:
        while True:
            chunk = handle.read(BUF_SIZE)
            if not chunk:
                scanner.feed(b"", eof=True)
                break
            # Peek EOF: zipfile gives b"" next round; feed normally and let
            # the empty final feed trigger the tail check.
            scanner.feed(chunk, eof=False)
    return scanner.result()


# --------------------------------------------------------------------------
# Manifest schema checks (plain Python; see module docstring for coverage)


class SchemaChecker:
    def __init__(self):
        self.package_errors = []  # (pointer, message)
        self.item_errors = {}  # index -> [(pointer, message)]

    def _add(self, pointer, message, item_index=None):
        if item_index is None:
            self.package_errors.append((pointer, message))
        else:
            self.item_errors.setdefault(item_index, []).append((pointer, message))

    # -- primitives ------------------------------------------------------
    def _str(self, value, pointer, item, min_len, max_len, pattern=None, what="value"):
        if not isinstance(value, str):
            self._add(pointer, "expected string for %s" % what, item)
            return False
        if not (min_len <= len(value) <= max_len):
            self._add(pointer, "%s length out of range" % what, item)
            return False
        if pattern is not None and not pattern.fullmatch(value):
            self._add(pointer, "%s does not match pattern" % what, item)
            return False
        return True

    def _int(self, value, pointer, item, minimum=None, maximum=None, what="value"):
        if not is_int(value):
            self._add(pointer, "expected integer for %s" % what, item)
            return False
        if minimum is not None and value < minimum:
            self._add(pointer, "%s below minimum" % what, item)
            return False
        if maximum is not None and value > maximum:
            self._add(pointer, "%s above maximum" % what, item)
            return False
        return True

    def _bool(self, value, pointer, item, what="value"):
        if not isinstance(value, bool):
            self._add(pointer, "expected boolean for %s" % what, item)
            return False
        return True

    def _enum(self, value, pointer, item, allowed, what="value"):
        if value not in allowed:
            self._add(pointer, "%s not in %s" % (what, sorted(allowed)), item)
            return False
        return True

    # -- sections --------------------------------------------------------
    def check(self, manifest):
        if not isinstance(manifest, dict):
            self._add("", "manifest root must be an object")
            return
        for field in ("schema_version", "app", "batch", "items"):
            if field not in manifest:
                self._add("/%s" % field, "missing required field")
        if "schema_version" in manifest:
            self._int(manifest["schema_version"], "/schema_version", None, minimum=1)
        if isinstance(manifest.get("app"), dict):
            app = manifest["app"]
            if "version" not in app:
                self._add("/app/version", "missing required field")
            elif not self._str(app["version"], "/app/version", None, 1, 50,
                               APP_VERSION_RE, "app.version"):
                pass
        elif "app" in manifest:
            self._add("/app", "app must be an object")
        if isinstance(manifest.get("batch"), dict):
            batch = manifest["batch"]
            for field in ("id", "name", "created_at"):
                if field not in batch:
                    self._add("/batch/%s" % field, "missing required field")
            if "id" in batch:
                self._str(batch["id"], "/batch/id", None, 1, 64, ID_RE, "batch.id")
            if "name" in batch:
                self._str(batch["name"], "/batch/name", None, 1, 200)
            if "created_at" in batch:
                if not isinstance(batch["created_at"], str) or parse_rfc3339(batch["created_at"]) is None:
                    self._add("/batch/created_at", "expected RFC 3339 date-time with zone")
        elif "batch" in manifest:
            self._add("/batch", "batch must be an object")
        items = manifest.get("items")
        if isinstance(items, list):
            if not (1 <= len(items) <= 100000):
                self._add("/items", "items length out of range 1..100000")
            for index, item in enumerate(items):
                self.check_item(item, index)
        elif "items" in manifest:
            self._add("/items", "items must be an array")

    def check_metadata(self, metadata, pointer, item):
        if not isinstance(metadata, dict):
            self._add(pointer, "metadata must be an object", item)
            return
        if "title" not in metadata:
            self._add(pointer + "/title", "missing required field", item)
        else:
            self._str(metadata["title"], pointer + "/title", item, 1, 500, None, "title")
        for field, lo, hi in (("description", 1, 5000), ("date", 1, 200),
                              ("creator", 1, 500), ("coverage", 1, 500),
                              ("source", 1, 500), ("rights", 1, 2000)):
            if field in metadata:
                self._str(metadata[field], "%s/%s" % (pointer, field), item, lo, hi, None, field)
        if "language" in metadata:
            self._str(metadata["language"], pointer + "/language", item, 1, 20,
                      LANGUAGE_RE, "language")
        if "subject" in metadata:
            subject = metadata["subject"]
            if not isinstance(subject, list) or not (1 <= len(subject) <= 100):
                self._add(pointer + "/subject", "subject length out of range 1..100", item)
            else:
                for k, entry in enumerate(subject):
                    self._str(entry, "%s/subject/%d" % (pointer, k), item, 1, 200, None, "subject")

    def check_file(self, entry, pointer, item):
        if not isinstance(entry, dict):
            self._add(pointer, "file must be an object", item)
            return
        for field in ("path", "role", "sha256", "bytes"):
            if field not in entry:
                self._add("%s/%s" % (pointer, field), "missing required field", item)
        role = entry.get("role")
        if "role" in entry:
            self._enum(role, pointer + "/role", item, {"original", "edited", "audio"}, "role")
        if "path" in entry:
            if not isinstance(entry["path"], str) or not (1 <= len(entry["path"]) <= 500):
                self._add(pointer + "/path", "path length out of range", item)
            elif role == "audio":
                if not entry["path"].endswith(".aac") or not PATH_RE.fullmatch(entry["path"]):
                    self._add(pointer + "/path", "audio path must match items/<id>/<file>.aac", item)
            elif role in ("original", "edited"):
                if not entry["path"].endswith(".jpg") or not PATH_RE.fullmatch(entry["path"]):
                    self._add(pointer + "/path", "image path must match items/<id>/<file>.jpg", item)
            elif not PATH_RE.fullmatch(entry["path"]):
                self._add(pointer + "/path", "path does not match pattern", item)
        if "sha256" in entry and not (
                isinstance(entry["sha256"], str) and SHA_RE.fullmatch(entry["sha256"])):
            self._add(pointer + "/sha256", "sha256 does not match pattern", item)
        if "bytes" in entry:
            self._int(entry["bytes"], pointer + "/bytes", item, minimum=1,
                      maximum=MAX_FILE_BYTES, what="bytes")
        if role == "audio":
            if "duration_ms" not in entry:
                self._add(pointer + "/duration_ms", "missing required field", item)
            else:
                self._int(entry["duration_ms"], pointer + "/duration_ms", item,
                          minimum=1, maximum=86400000, what="duration_ms")
        elif "duration_ms" in entry:
            self._add(pointer + "/duration_ms", "duration_ms forbidden outside audio", item)

    def check_recognized_text(self, rec, pointer, item):
        if not isinstance(rec, dict):
            self._add(pointer, "recognized_text must be an object", item)
            return
        for field in ("text", "model_id", "model_version", "model_sha256",
                      "updated_at"):
            if field not in rec:
                self._add("%s/%s" % (pointer, field), "missing required field", item)
        if "text" in rec and not isinstance(rec["text"], str):
            self._add(pointer + "/text", "expected string for text", item)
        for field in ("model_id", "model_version"):
            if field in rec:
                self._str(rec[field], "%s/%s" % (pointer, field), item,
                          1, 200, None, field)
        if "model_sha256" in rec and not (
                isinstance(rec["model_sha256"], str)
                and MODEL_SHA_RE.fullmatch(rec["model_sha256"])):
            self._add(pointer + "/model_sha256",
                       "model_sha256 does not match pattern", item)
        if "updated_at" in rec:
            if not isinstance(rec["updated_at"], str) \
                    or parse_rfc3339(rec["updated_at"]) is None:
                self._add(pointer + "/updated_at",
                           "expected RFC 3339 date-time with zone", item)

    def check_transcript_model(self, model, pointer, item):
        if not isinstance(model, dict):
            self._add(pointer, "transcript model must be an object", item)
            return
        for field in ("model_id", "model_version", "model_sha256"):
            if field not in model:
                self._add("%s/%s" % (pointer, field), "missing required field", item)
        for field in ("model_id", "model_version"):
            if field in model:
                self._str(model[field], "%s/%s" % (pointer, field), item,
                          1, 200, None, field)
        if "model_sha256" in model and not (
                isinstance(model["model_sha256"], str)
                and TRANSCRIPT_SHA_RE.fullmatch(model["model_sha256"])):
            self._add(pointer + "/model_sha256",
                       "model_sha256 does not match pattern", item)

    def check_transcript(self, tr, pointer, item):
        if not isinstance(tr, dict):
            self._add(pointer, "transcript must be an object", item)
            return
        for field in ("segments", "models", "diarized",
                      "created_at", "updated_at"):
            if field not in tr:
                self._add("%s/%s" % (pointer, field), "missing required field", item)
        segments = tr.get("segments")
        if "segments" in tr:
            if not isinstance(segments, list) or not (1 <= len(segments) <= 10000):
                self._add(pointer + "/segments", "segments length out of range 1..10000", item)
            else:
                for k, seg in enumerate(segments):
                    sub = "%s/segments/%d" % (pointer, k)
                    if not isinstance(seg, dict):
                        self._add(sub, "segment must be an object", item)
                        continue
                    for field in ("start_ms", "end_ms", "text"):
                        if field not in seg:
                            self._add("%s/%s" % (sub, field), "missing required field", item)
                    if "start_ms" in seg:
                        self._int(seg["start_ms"], sub + "/start_ms", item, minimum=0, what="start_ms")
                    if "end_ms" in seg:
                        self._int(seg["end_ms"], sub + "/end_ms", item, minimum=1, what="end_ms")
                    if "text" in seg:
                        if not isinstance(seg["text"], str):
                            self._add(sub + "/text", "expected string for text", item)
                        elif len(seg["text"]) < 1:
                            # R3-002: shape only (schema minLength 1). The 1-5000
                            # bound counts after trimming border blanks and is
                            # enforced by the semantic check below.
                            self._add(sub + "/text", "text length out of range", item)
                    if "speaker" in seg:
                        self._str(seg["speaker"], sub + "/speaker", item, 1, 200, None, "speaker")
        models = tr.get("models")
        if "models" in tr:
            if not isinstance(models, list) or not (1 <= len(models) <= 10):
                self._add(pointer + "/models", "models length out of range 1..10", item)
            else:
                for k, model in enumerate(models):
                    self.check_transcript_model(model, "%s/models/%d" % (pointer, k), item)
        if "diarized" in tr:
            self._bool(tr["diarized"], pointer + "/diarized", item, "diarized")
        for field in ("created_at", "updated_at"):
            if field in tr:
                if not isinstance(tr[field], str) or parse_rfc3339(tr[field]) is None:
                    self._add(pointer + "/" + field, "expected RFC 3339 date-time with zone", item)

    def check_consent(self, consent, pointer, item):
        if not isinstance(consent, dict):
            self._add(pointer, "consent must be an object", item)
            return
        for field in ("status", "start_ms", "marked_later", "formula",
                      "formula_version", "allow_transcription_service",
                      "allow_cloud_storage"):
            if field not in consent:
                self._add("%s/%s" % (pointer, field), "missing required field", item)
        if "status" in consent:
            self._enum(consent["status"], pointer + "/status", item,
                       {"pending", "granted", "denied"}, "status")
        if "start_ms" in consent:
            self._int(consent["start_ms"], pointer + "/start_ms", item, minimum=0, what="start_ms")
        if "end_ms" in consent:
            self._int(consent["end_ms"], pointer + "/end_ms", item, minimum=1, what="end_ms")
        if consent.get("status") == "granted" and "end_ms" not in consent:
            self._add(pointer + "/end_ms", "missing required field", item)
        for field in ("marked_later", "allow_transcription_service", "allow_cloud_storage"):
            if field in consent:
                self._bool(consent[field], "%s/%s" % (pointer, field), item, field)
        if "formula" in consent:
            self._str(consent["formula"], pointer + "/formula", item, 1, 2000, None, "formula")
        if "formula_version" in consent:
            self._int(consent["formula_version"], pointer + "/formula_version", item,
                      minimum=1, what="formula_version")

    def check_item(self, item, index):
        base = "/items/%d" % index
        if not isinstance(item, dict):
            self._add(base, "item must be an object", index)
            return
        for field in ("id", "revision", "type", "captured_at", "metadata"):
            if field not in item:
                self._add("%s/%s" % (base, field), "missing required field", index)
        if "id" in item:
            self._str(item["id"], base + "/id", index, 1, 64, ID_RE, "id")
        if "revision" in item:
            self._int(item["revision"], base + "/revision", index, minimum=1, what="revision")
        kind = item.get("type")
        if "type" in item:
            self._enum(kind, base + "/type", index,
                       {"document", "photo", "interview"}, "type")
        if "captured_at" in item:
            if not isinstance(item["captured_at"], str) or parse_rfc3339(item["captured_at"]) is None:
                self._add(base + "/captured_at", "expected RFC 3339 date-time with zone", index)
        if "metadata" in item:
            self.check_metadata(item["metadata"], base + "/metadata", index)
        if kind == "document":
            if "pages" not in item:
                self._add(base + "/pages", "missing required field", index)
            for forbidden in ("files", "participants", "consent", "markers",
                              "recognized_text", "transcript"):
                if forbidden in item:
                    self._add("%s/%s" % (base, forbidden),
                              "%s forbidden on document" % forbidden, index)
            if isinstance(item.get("pages"), list):
                if len(item["pages"]) < 1:
                    self._add(base + "/pages", "pages must not be empty", index)
                for p, page in enumerate(item["pages"]):
                    self.check_page(page, "%s/pages/%d" % (base, p), index)
            elif "pages" in item:
                self._add(base + "/pages", "pages must be an array", index)
        elif kind == "photo":
            if "files" not in item:
                self._add(base + "/files", "missing required field", index)
            for forbidden in ("pages", "participants", "consent", "markers",
                              "transcript"):
                if forbidden in item:
                    self._add("%s/%s" % (base, forbidden),
                              "%s forbidden on photo" % forbidden, index)
            if "recognized_text" in item:
                self.check_recognized_text(item["recognized_text"],
                                            base + "/recognized_text", index)
            self.check_files_list(item.get("files"), base, index)
        elif kind == "interview":
            if "files" not in item:
                self._add(base + "/files", "missing required field", index)
            if "consent" not in item:
                self._add(base + "/consent", "missing required field", index)
            if "pages" in item:
                self._add(base + "/pages", "pages forbidden on interview", index)
            if "recognized_text" in item:
                self._add(base + "/recognized_text",
                           "recognized_text forbidden on interview", index)
            if "transcript" in item:
                self.check_transcript(item["transcript"], base + "/transcript", index)
            self.check_files_list(item.get("files"), base, index)
            if "consent" in item:
                self.check_consent(item["consent"], base + "/consent", index)
            if "participants" in item:
                participants = item["participants"]
                if not isinstance(participants, list):
                    self._add(base + "/participants", "participants must be an array", index)
                else:
                    for k, entry in enumerate(participants):
                        sub = "%s/participants/%d" % (base, k)
                        if not isinstance(entry, dict):
                            self._add(sub, "participant must be an object", index)
                            continue
                        for field in ("name", "role"):
                            if field not in entry:
                                self._add("%s/%s" % (sub, field), "missing required field", index)
                        if "name" in entry:
                            self._str(entry["name"], sub + "/name", index, 1, 200, None, "name")
                        if "role" in entry:
                            self._enum(entry["role"], sub + "/role", index,
                                       {"interviewer", "interviewee"}, "role")
            if "markers" in item:
                markers = item["markers"]
                if not isinstance(markers, list):
                    self._add(base + "/markers", "markers must be an array", index)
                else:
                    for k, marker in enumerate(markers):
                        sub = "%s/markers/%d" % (base, k)
                        if not isinstance(marker, dict):
                            self._add(sub, "marker must be an object", index)
                            continue
                        for field in ("ms", "text"):
                            if field not in marker:
                                self._add("%s/%s" % (sub, field), "missing required field", index)
                        if "ms" in marker:
                            self._int(marker["ms"], sub + "/ms", index, minimum=0, what="ms")
                        if "text" in marker:
                            self._str(marker["text"], sub + "/text", index, 1, 500, None, "text")
        else:
            if "recognized_text" in item:
                self.check_recognized_text(item["recognized_text"],
                                            base + "/recognized_text", index)

    def check_files_list(self, files, base, index):
        if files is None:
            return
        if not isinstance(files, list) or not (1 <= len(files) <= 2):
            self._add(base + "/files", "files length out of range 1..2", index)
            return
        for k, entry in enumerate(files):
            self.check_file(entry, "%s/files/%d" % (base, k), index)

    def check_page(self, page, pointer, index):
        if not isinstance(page, dict):
            self._add(pointer, "page must be an object", index)
            return
        for field in ("page_id", "files"):
            if field not in page:
                self._add("%s/%s" % (pointer, field), "missing required field", index)
        if "page_id" in page:
            self._str(page["page_id"], pointer + "/page_id", index, 1, 64, ID_RE, "page_id")
        if "recognized_text" in page:
            self.check_recognized_text(page["recognized_text"],
                                        pointer + "/recognized_text", index)
        files = page.get("files")
        if isinstance(files, list):
            if not (1 <= len(files) <= 2):
                self._add(pointer + "/files", "files length out of range 1..2", index)
            else:
                for k, entry in enumerate(files):
                    self.check_file(entry, "%s/files/%d" % (pointer, k), index)
        elif "files" in page:
            self._add(pointer + "/files", "files must be an array", index)


# --------------------------------------------------------------------------
# Main validation


def validate(path, limits):
    max_file, max_manifest, max_tag, max_entries, max_total = limits
    package_errors = []
    items_out = []  # dicts id/status/code/errors

    def package_error(code, detail):
        package_errors.append(Issue(code, detail))

    # -- entry-count cap from the end-of-central-directory, before index ----
    try:
        eocd_count = eocd_entry_count(path)
    except OSError as exc:
        return {"valid": False,
                "package": {"status": "rejected",
                            "errors": [Issue("missing_tag_file",
                                             "cannot read package: %s" % exc).to_dict()]},
                "items": []}
    try:
        zip_file = zipfile.ZipFile(path, "r")
    except zipfile.BadZipFile:
        package_error("missing_tag_file", "not a zip file")
        return {"valid": False,
                "package": {"status": "rejected",
                            "errors": [e.to_dict() for e in package_errors]},
                "items": []}
    with zip_file:
        infos = zip_file.infolist()
        count = eocd_count if eocd_count is not None else len(infos)
        if count > max_entries:
            package_error("too_many_entries",
                          "%d entries exceed cap %d" % (count, max_entries))
        if len(infos) > max_entries and count <= max_entries:
            package_error("too_many_entries",
                          "%d entries exceed cap %d" % (len(infos), max_entries))

        seen_exact = set()
        seen_folded = {}
        # name -> ZipInfo for file entries (dirs skipped)
        entries = {}
        total_bytes = 0
        # Stream every file entry once: hashes + sizes from real bytes.
        real = {}  # name -> {"size": int, "sha": hex}
        for info in infos:
            name = info.filename
            is_dir = name.endswith("/")
            if name in seen_exact:
                package_error("duplicate_entry", "duplicate entry %r" % name)
                continue
            seen_exact.add(name)
            folded = unicodedata.normalize("NFC", name).casefold()
            if folded in seen_folded and seen_folded[folded] != name:
                package_error("case_collision",
                              "names collide after NFC+casefold: %r vs %r"
                              % (seen_folded[folded], name))
            else:
                seen_folded.setdefault(folded, name)
            if "\\" in name or name.startswith("/") or DRIVE_RE.match(name):
                package_error("absolute_path", "absolute or backslash path %r" % name)
            if ".." in name.split("/"):
                package_error("path_traversal", "dot-dot segment in %r" % name)
            if is_dir:
                continue
            mode = (info.external_attr >> 16) & 0o170000
            if mode == 0o120000:
                package_error("symlink_entry", "symlink entry %r" % name)
            if info.flag_bits & 0x1:
                package_error("encrypted_entry", "encrypted entry %r" % name)
            base = name.rsplit("/", 1)[-1]
            if base == "fetch.txt":
                package_error("fetch_txt_present", "fetch.txt present at %r" % name)
            elif not (name in TAG_FILES or name.startswith("data/")):
                package_error("unexpected_entry", "unexpected entry outside data/: %r" % name)
            entries[name] = info
            # Stream content with a 1 MiB buffer.
            digest = hashlib.sha256()
            size = 0
            too_big = False
            read_error = None
            try:
                with zip_file.open(info, "r") as handle:
                    while True:
                        chunk = handle.read(BUF_SIZE)
                        if not chunk:
                            break
                        digest.update(chunk)
                        size += len(chunk)
                        if size > max_file:
                            too_big = True
                            # Keep consuming to stay honest about total size
                            # without retaining anything.
            except (zipfile.BadZipFile, RuntimeError, OSError) as exc:
                read_error = "%s" % exc
                package_error("checksum_mismatch",
                              "cannot decompress %r: %s" % (name, read_error))
            if too_big:
                package_error("file_too_large",
                              "%r exceeds %d bytes decompressed" % (name, max_file))
            real[name] = {"size": size, "sha": digest.hexdigest(),
                          "error": read_error}
            total_bytes += size
        if total_bytes > max_total:
            package_error("package_too_large",
                          "total decompressed %d bytes exceed %d"
                          % (total_bytes, max_total))

        # -- tag files ----------------------------------------------------
        for tag in TAG_FILES:
            if tag not in entries:
                package_error("missing_tag_file", "missing %s" % tag)
        tag_data = {}
        for tag in TAG_FILES:
            if tag not in entries:
                continue
            data, size, _sha, over = read_entry_capped(zip_file, entries[tag], max_tag)
            if over:
                package_error("tag_file_too_large",
                              "%s exceeds %d bytes" % (tag, max_tag))
                continue
            tag_data[tag] = data
        if "bagit.txt" in tag_data:
            text = tag_data["bagit.txt"].decode("utf-8", errors="replace")
            if "BagIt-Version: 1.0" not in text or "Tag-File-Character-Encoding: UTF-8" not in text:
                package_error("invalid_bagit_declaration", "bagit.txt lacks required declaration lines")

        # -- manifest-sha256.txt ------------------------------------------
        manifest_map = {}  # data path -> sha
        if "manifest-sha256.txt" in tag_data:
            try:
                text = tag_data["manifest-sha256.txt"].decode("utf-8")
            except UnicodeDecodeError:
                package_error("checksum_mismatch", "manifest-sha256.txt is not UTF-8")
                text = None
            if text is not None:
                for lineno, line in enumerate(text.splitlines(), 1):
                    if not line.strip():
                        continue
                    if "  " in line:
                        digest, _, name = line.partition("  ")
                    else:
                        parts = line.split()
                        digest, name = (parts[0], parts[-1]) if len(parts) >= 2 else (line, "")
                    if not SHA_RE.fullmatch(digest) or not name.startswith("data/"):
                        package_error("checksum_mismatch",
                                      "manifest-sha256.txt line %d malformed" % lineno)
                        continue
                    manifest_map[name] = digest
                # Every data/ file needs a manifest line (checked below after
                # reading the entry set); extra lines pointing nowhere also fail.
                for name in entries:
                    if name.startswith("data/") and name not in manifest_map:
                        package_error("checksum_mismatch",
                                      "manifest-sha256.txt entry missing for %r" % name)
                for name in manifest_map:
                    if name not in entries:
                        package_error("checksum_mismatch",
                                      "manifest-sha256.txt lists absent %r" % name)
                for name, digest in manifest_map.items():
                    if name in real and real[name]["error"] is None \
                            and real[name]["sha"] != digest:
                        package_error("checksum_mismatch",
                                      "%r bytes differ from manifest-sha256.txt" % name)

        # -- tagmanifest-sha256.txt ---------------------------------------
        if "tagmanifest-sha256.txt" in tag_data:
            try:
                text = tag_data["tagmanifest-sha256.txt"].decode("utf-8")
            except UnicodeDecodeError:
                package_error("tagmanifest_mismatch", "tagmanifest-sha256.txt is not UTF-8")
                text = None
            if text is not None:
                seen_tags = {}
                malformed = False
                for line in text.splitlines():
                    if not line.strip():
                        continue
                    if "  " in line:
                        digest, _, name = line.partition("  ")
                    else:
                        parts = line.split()
                        if len(parts) < 2:
                            malformed = True
                            continue
                        digest, name = parts[0], parts[-1]
                    seen_tags[name] = digest
                if malformed:
                    package_error("tagmanifest_mismatch", "tagmanifest-sha256.txt malformed line")
                for tag in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt"):
                    if tag in tag_data:
                        actual = hashlib.sha256(tag_data[tag]).hexdigest()
                        if seen_tags.get(tag) != actual:
                            package_error("tagmanifest_mismatch",
                                          "tagmanifest entry wrong for %s" % tag)

        # -- Payload-Oxum ---------------------------------------------------
        if "bag-info.txt" in tag_data:
            oxum = None
            try:
                text = tag_data["bag-info.txt"].decode("utf-8")
            except UnicodeDecodeError:
                text = None
            if text is not None:
                for line in text.splitlines():
                    if line.startswith("Payload-Oxum:"):
                        oxum = line.split(":", 1)[1].strip()
            payload_names = [n for n in entries if n.startswith("data/")]
            actual = "%d.%d" % (sum(real[n]["size"] for n in payload_names), len(payload_names))
            if oxum != actual:
                package_error("payload_oxum_mismatch",
                              "Payload-Oxum %r, actual %s" % (oxum, actual))

        # -- entropia-package.json -----------------------------------------
        manifest = None
        if MANIFEST_ZIP_PATH in entries:
            data, _size, _sha, over = read_entry_capped(
                zip_file, entries[MANIFEST_ZIP_PATH], max_manifest)
            if over:
                package_error("manifest_too_large",
                              "entropia-package.json exceeds %d bytes" % max_manifest)
            else:
                try:
                    manifest = json.loads(data.decode("utf-8"))
                except (UnicodeDecodeError, ValueError):
                    package_error("invalid_manifest", "entropia-package.json is not valid JSON")
        else:
            package_error("missing_file", "missing %s" % MANIFEST_ZIP_PATH)

        if manifest is not None and not isinstance(manifest, dict):
            package_error("invalid_manifest", "manifest root must be an object")
            manifest = None

        if manifest is not None and manifest.get("schema_version") != 1:
            version = manifest.get("schema_version")
            if is_int(version) and version > KNOWN_SCHEMA_VERSION:
                package_error("future_schema_version",
                              "schema_version %d newer than %d" % (version, KNOWN_SCHEMA_VERSION))

        checker = SchemaChecker()
        if manifest is not None and not any(e.code == "future_schema_version"
                                            for e in package_errors):
            checker.check(manifest)
            for _pointer, _message in checker.package_errors:
                package_error("schema_violation", "%s: %s" % (_pointer or "/", _message))

        # -- per-item checks -------------------------------------------------
        if manifest is not None and isinstance(manifest.get("items"), list):
            items = manifest["items"]
            schema_bad = set(checker.item_errors)
            # Duplicate ids across the whole package (skipped items count).
            id_positions = {}
            page_positions = {}
            for index, item in enumerate(items):
                if isinstance(item, dict) and isinstance(item.get("id"), str):
                    id_positions.setdefault(item["id"], []).append(index)
                for page in item.get("pages", []) if isinstance(item, dict) else []:
                    if isinstance(page, dict) and isinstance(page.get("page_id"), str):
                        page_positions.setdefault(page["page_id"], []).append(index)
            dup_item_indexes = set()
            for positions in id_positions.values():
                if len(positions) > 1:
                    dup_item_indexes.update(positions)
            dup_page_indexes = set()
            for positions in page_positions.values():
                if len(positions) > 1:
                    dup_page_indexes.update(positions)

            # Path -> owner (index, role) for duplicate_file_reference.
            path_owner = {}

            def iter_declared_files(item):
                """Yield file dicts declared by an item, however invalid."""
                if not isinstance(item, dict):
                    return
                if isinstance(item.get("pages"), list):
                    for page in item["pages"]:
                        if isinstance(page, dict) and isinstance(
                                page.get("files"), list):
                            for entry in page["files"]:
                                if isinstance(entry, dict):
                                    yield entry
                if isinstance(item.get("files"), list):
                    for entry in item["files"]:
                        if isinstance(entry, dict):
                            yield entry

            for index, item in enumerate(items):
                item_id = item.get("id") if isinstance(item, dict) else None
                label = item_id if isinstance(item_id, str) else "#%d" % index
                errors = []
                skipped = None
                if index in checker.item_errors:
                    # Schema-invalid items are rejected as such, but their
                    # declared paths still count as references.
                    for entry in iter_declared_files(item):
                        rel = entry.get("path")
                        if isinstance(rel, str):
                            path_owner.setdefault("data/" + rel, index)
                    for pointer, message in checker.item_errors[index]:
                        # Extension/role overlap: report the specific code.
                        if pointer.endswith("/path") and isinstance(item, dict):
                            errors.append(Issue("extension_role_mismatch",
                                                "%s: %s" % (pointer, message)))
                        else:
                            errors.append(Issue("schema_violation",
                                                "%s: %s" % (pointer, message)))
                consent_status = None
                if isinstance(item, dict) and isinstance(item.get("consent"), dict):
                    consent_status = item["consent"].get("status")
                if consent_status in ("pending", "denied"):
                    skipped = consent_status
                if skipped is not None:
                    if index in dup_item_indexes:
                        errors.append(Issue("duplicate_item_id",
                                            "duplicate item id %r" % item_id))
                    if index in dup_page_indexes:
                        errors.append(Issue("duplicate_page_id",
                                            "duplicate page_id in item %r" % label))
                    # A skipped interview still owns its files: register the
                    # references so they are not flagged as unreferenced.
                    # No content checks run on skipped items.
                    for entry in iter_declared_files(item):
                        rel = entry.get("path")
                        if isinstance(rel, str):
                            path_owner.setdefault("data/" + rel, index)
                    items_out.append({
                        "id": label,
                        "status": "rejected" if errors else "skipped",
                        "code": errors[0].code if errors else None,
                        "consent": skipped,
                        "errors": [e.to_dict() for e in errors],
                    })
                    continue

                kind = item.get("type") if isinstance(item, dict) else None
                # Structure + file collection.
                file_entries = []  # (owner_desc, entry_dict)
                if isinstance(item, dict) and index not in schema_bad:
                    if index in dup_item_indexes:
                        errors.append(Issue("duplicate_item_id",
                                            "duplicate item id %r" % item_id))
                    if index in dup_page_indexes:
                        errors.append(Issue("duplicate_page_id",
                                            "duplicate page_id in item %r" % label))
                    pages = item.get("pages", []) if kind == "document" else []
                    if kind == "document":
                        for page in pages if isinstance(pages, list) else []:
                            if not isinstance(page, dict):
                                continue
                            roles = [f.get("role") for f in page.get("files", [])
                                     if isinstance(f, dict)]
                            if roles.count("original") > 1:
                                errors.append(Issue("page_two_originals",
                                                    "page %r has two originals"
                                                    % page.get("page_id")))
                            if "edited" in roles and "original" not in roles:
                                errors.append(Issue("edited_without_original",
                                                    "page %r edited without original"
                                                    % page.get("page_id")))
                            for entry in page.get("files", []):
                                if isinstance(entry, dict):
                                    file_entries.append(("page %r" % page.get("page_id"), entry))
                    elif kind in ("photo", "interview"):
                        for entry in item.get("files", []):
                            if isinstance(entry, dict):
                                file_entries.append(("item", entry))
                    # Interview shape beyond the schema: exactly one audio.
                    if kind == "interview" and isinstance(item.get("files"), list):
                        audios = [f for f in item["files"]
                                  if isinstance(f, dict) and f.get("role") == "audio"]
                        non_audio = [f for f in item["files"]
                                     if isinstance(f, dict) and f.get("role") != "audio"]
                        if len(audios) != 1 or non_audio or len(item["files"]) != 1:
                            errors.append(Issue("extension_role_mismatch",
                                                "interview must carry exactly one audio file"))
                    if kind in ("document", "photo"):
                        for _owner, entry in file_entries:
                            if entry.get("role") not in ("original", "edited"):
                                errors.append(Issue("extension_role_mismatch",
                                                    "%r role %r not original/edited"
                                                    % (entry.get("path"), entry.get("role"))))
                    # Extension vs role (specific code wins over schema pattern).
                    for _owner, entry in file_entries:
                        role, rel = entry.get("role"), entry.get("path")
                        if not isinstance(rel, str):
                            continue
                        lower = rel.lower()
                        if role in ("original", "edited") and not lower.endswith(".jpg"):
                            errors.append(Issue("extension_role_mismatch",
                                                "%r extension does not match role %r" % (rel, role)))
                        if role == "audio" and not lower.endswith(".aac"):
                            errors.append(Issue("extension_role_mismatch",
                                                "%r extension does not match role %r" % (rel, role)))

                # Cross-checks files[] <-> zip <-> manifest.
                counted_duration = None
                audio_ok = True
                for owner, entry in file_entries:
                    rel = entry.get("path")
                    if not isinstance(rel, str):
                        continue
                    zip_path = "data/" + rel
                    if zip_path in path_owner:
                        package_error("duplicate_file_reference",
                                      "%r referenced twice" % zip_path)
                    else:
                        path_owner[zip_path] = index
                    if zip_path not in real:
                        package_error("missing_file",
                                      "%r referenced but absent" % zip_path)
                        continue
                    unreadable = real[zip_path].get("error") is not None
                    if not unreadable and zip_path in manifest_map \
                            and entry.get("sha256") != manifest_map[zip_path]:
                        errors.append(Issue("manifest_sha_mismatch",
                                            "%r files[].sha256 differs from manifest-sha256.txt" % rel))
                    if not unreadable and is_int(entry.get("bytes")) \
                            and entry["bytes"] != real[zip_path]["size"]:
                        errors.append(Issue("byte_count_mismatch",
                                            "%r files[].bytes %s, real %d"
                                            % (rel, entry.get("bytes"), real[zip_path]["size"])))
                    # Formats (skipped when the entry itself was unreadable:
                    # the package error above already covers it).
                    role = entry.get("role")
                    if not unreadable and role in ("original", "edited") \
                            and zip_path in entries:
                        try:
                            info_jpeg = scan_jpeg_stream(zip_file, entries[zip_path])
                        except JpegScanError as exc:
                            if exc.kind == "no_signature":
                                errors.append(Issue("content_extension_mismatch",
                                                    "%r: %s" % (rel, exc.detail)))
                            elif exc.kind == "truncated":
                                errors.append(Issue("jpeg_truncated",
                                                    "%r: %s" % (rel, exc.detail)))
                            elif exc.kind == "corrupt":
                                errors.append(Issue("jpeg_corrupt",
                                                    "%r: %s" % (rel, exc.detail)))
                            info_jpeg = None
                        except (zipfile.BadZipFile, RuntimeError, OSError) as exc:
                            # Unreadable here too: covered by the package error.
                            info_jpeg = None
                        else:
                            if info_jpeg.get("pixels") is not None and \
                                    info_jpeg["pixels"] > IMAGE_MAX_PIXELS:
                                errors.append(Issue("image_too_large",
                                                    "%r is %dx%d (> 100 MP)"
                                                    % (rel, info_jpeg["width"], info_jpeg["height"])))
                    if not unreadable and role == "audio" and zip_path in entries:
                        try:
                            info_adts = scan_adts_stream(zip_file, entries[zip_path])
                        except AdtsScanError as exc:
                            errors.append(Issue("not_aac_lc", "%r: %s" % (rel, exc)))
                            audio_ok = False
                            continue
                        except (zipfile.BadZipFile, RuntimeError, OSError):
                            audio_ok = False
                            continue
                        if info_adts["trailing_bytes"]:
                            errors.append(Issue("not_aac_lc",
                                                "%r: %d trailing bytes after frames"
                                                % (rel, info_adts["trailing_bytes"])))
                            audio_ok = False
                            continue
                        if info_adts["sample_rate"] != AUDIO_SAMPLE_RATE or \
                                info_adts["channels"] != AUDIO_CHANNELS:
                            errors.append(Issue("not_aac_lc",
                                                "%r: %d Hz %dch, want 48000 Hz mono"
                                                % (rel, info_adts["sample_rate"],
                                                   info_adts["channels"])))
                            audio_ok = False
                            continue
                        counted_duration = info_adts["duration_ms"]
                        declared = entry.get("duration_ms")
                        if is_int(declared) and abs(declared - counted_duration) > DURATION_TOLERANCE_MS:
                            errors.append(Issue("duration_mismatch",
                                                "%r declared %d ms, counted %d ms"
                                                % (rel, declared, counted_duration)))
                # Times (granted only; skipped items returned earlier).
                if kind == "interview" and isinstance(item, dict) and index not in schema_bad:
                    consent = item.get("consent")
                    if isinstance(consent, dict) and consent.get("status") == "granted" \
                            and counted_duration is not None and audio_ok:
                        start, end = consent.get("start_ms"), consent.get("end_ms")
                        if not is_int(end) or not is_int(start) or \
                                not (0 <= start < end <= counted_duration):
                            errors.append(Issue("consent_out_of_bounds",
                                                "consent window [%r, %r] outside 0..%d"
                                                % (start, end, counted_duration)))
                        for marker in item.get("markers", []) or []:
                            if isinstance(marker, dict) and is_int(marker.get("ms")):
                                if not (0 <= marker["ms"] <= counted_duration):
                                    errors.append(Issue("marker_out_of_bounds",
                                                        "marker ms %d outside 0..%d"
                                                        % (marker["ms"], counted_duration)))
                    # T4 S5 transcript semantic checks (shape already covered
                    # by the schema; skipped interviews returned earlier).
                    tr = item.get("transcript")
                    if isinstance(tr, dict) and counted_duration is not None and audio_ok:
                        segments = tr.get("segments") if isinstance(tr.get("segments"), list) else []
                        models = tr.get("models") if isinstance(tr.get("models"), list) else []
                        diarized = tr.get("diarized")
                        if isinstance(diarized, bool) and isinstance(models, list) and models:
                            limit = counted_duration + TRANSCRIPT_OVERRUN_TOLERANCE_MS
                            prev_end = None
                            prev_start = None
                            for k, seg in enumerate(segments):
                                if not isinstance(seg, dict):
                                    continue
                                s, e = seg.get("start_ms"), seg.get("end_ms")
                                text = seg.get("text")
                                speaker = seg.get("speaker")
                                if not is_int(s) or not is_int(e):
                                    continue
                                if e <= s or s < 0 or s > limit or e > limit:
                                    errors.append(Issue("transcript_out_of_bounds",
                                                        "segment %d [%r, %r] outside 0..%d"
                                                        % (k, s, e, limit)))
                                    prev_start, prev_end = s, e
                                    continue
                                # R3-002: 1-5000 chars after trimming border blanks,
                                # like the phone store counts (package-v1.md).
                                if not isinstance(text, str) or not text.strip() or len(text.strip()) > 5000:
                                    errors.append(Issue("transcript_invalid",
                                                        "segment %d text must be 1..5000 chars" % k))
                                if diarized:
                                    if not isinstance(speaker, str) or not speaker.strip() or len(speaker) > 200:
                                        errors.append(Issue("transcript_invalid",
                                                            "segment %d speaker required when diarized" % k))
                                else:
                                    if "speaker" in seg and speaker is not None:
                                        errors.append(Issue("transcript_invalid",
                                                            "segment %d speaker needs diarized" % k))
                                if prev_start is not None:
                                    ordered = s > prev_start or (s == prev_start and e > prev_end)
                                    if not ordered:
                                        errors.append(Issue("transcript_invalid",
                                                            "segment %d not sorted" % k))
                                    elif s < prev_end:
                                        errors.append(Issue("transcript_invalid",
                                                            "segment %d overlaps previous" % k))
                                prev_start, prev_end = s, e

                status = "rejected" if errors else "ok"
                items_out.append({
                    "id": label,
                    "status": status,
                    "code": errors[0].code if errors else None,
                    "errors": [e.to_dict() for e in errors],
                })

            # unreferenced_file: data/ content with no files[] owner.
            referenced = set(path_owner)
            for name in entries:
                if name.startswith("data/") and name != MANIFEST_ZIP_PATH \
                        and name not in referenced:
                    package_error("unreferenced_file", "%r referenced by no files[]" % name)
        elif manifest is not None:
            # items missing/not a list: schema_violation already recorded.
            pass

    package_status = "rejected" if package_errors else None
    any_item_rejected = any(i["status"] == "rejected" for i in items_out)
    if package_status is None:
        package_status = "rejected" if any_item_rejected else "valid"
    valid = package_status == "valid" and not any_item_rejected
    return {"valid": valid,
            "package": {"status": package_status,
                        "errors": [e.to_dict() for e in package_errors]},
            "items": items_out}


# --------------------------------------------------------------------------
# CLI


def main(argv=None):
    parser = argparse.ArgumentParser(description="Validate an EntropIA App v1 package.")
    parser.add_argument("package", help="path to the .entropia.zip file")
    parser.add_argument("--json", action="store_true", help="emit JSON report")
    parser.add_argument("--max-file-bytes", type=int, default=MAX_FILE_BYTES)
    parser.add_argument("--max-manifest-bytes", type=int, default=MAX_MANIFEST_BYTES)
    parser.add_argument("--max-tag-file-bytes", type=int, default=MAX_TAG_FILE_BYTES)
    parser.add_argument("--max-entries", type=int, default=MAX_ENTRIES)
    parser.add_argument("--max-total-bytes", type=int, default=MAX_TOTAL_BYTES)
    args = parser.parse_args(argv)
    if not os.path.isfile(args.package):
        print("error: file not found: %s" % args.package, file=sys.stderr)
        return 2
    limits = (args.max_file_bytes, args.max_manifest_bytes,
              args.max_tag_file_bytes, args.max_entries, args.max_total_bytes)
    report = validate(args.package, limits)
    if args.json:
        print(json.dumps(report, indent=2, sort_keys=True))
    else:
        if report["package"]["status"] == "valid" and report["valid"]:
            skipped = sum(1 for i in report["items"] if i["status"] == "skipped")
            print("PACKAGE: VALID (%d items, %d skipped)"
                  % (len(report["items"]), skipped))
        else:
            print("PACKAGE: REJECTED")
            for error in report["package"]["errors"]:
                print("PACKAGE [%s]: %s" % (error["code"], error["detail"]))
        for item in report["items"]:
            if item["status"] == "ok":
                print("ITEM %s: OK" % item["id"])
            elif item["status"] == "skipped":
                print("ITEM %s: SKIPPED (consent %s)" % (item["id"], item.get("consent")))
            else:
                for error in item["errors"]:
                    print("ITEM %s: REJECTED [%s]: %s"
                          % (item["id"], error["code"], error["detail"]))
    return 0 if report["valid"] else 1


if __name__ == "__main__":
    sys.exit(main())
