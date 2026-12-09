#!/usr/bin/env python3
"""Deterministic generator of the fase-1 example packages (stdlib only).

Usage:
    python3 -I spec/tools/make-examples.py [--out DIR]

Writes small ``.entropia.zip`` files under ``<DIR>/valid/`` and
``<DIR>/invalid/`` plus ``<DIR>/expected.json``. Defaults to the committed
``spec/examples/`` directory. Every byte is deterministic: fixed ids,
timestamps, zip entry dates/permissions/order, canonical JSON
(``sort_keys``, fixed indent).

Tiny real media, built in pure Python:

* JPEG: minimal 8x8 gray baseline image with the standard luminance tables
  (SOI, APP0, DQT, SOF0, DHT, SOS, one scan, EOI). Decodable structure;
  ``SOF`` dimensions are parameters so the ``> 100 MP`` case stays tiny.
* Audio: AAC-LC ADTS frames (48 kHz, mono) with the header layout of
  ``scripts/adts-info.py`` (silent raw-data blocks), so frame-count duration
  works for real.

Large-limit cases (``> 100 MP``, ``> 1 GiB``, too many entries,
``> 10 MiB`` manifests/tags) never materialize huge files: ``> 100 MP`` is a
crafted ``SOF`` header, and the size/count caps are exercised through the
validator's ``--max-*`` overrides, recorded per file in ``expected.json``.
"""

import argparse
import hashlib
import json
import os
import struct
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OUT = os.path.normpath(os.path.join(HERE, "..", "examples"))


def _load_item_digest():
    # Loaded by path: `python3 -I` keeps the script directory off sys.path.
    import importlib.util
    spec = importlib.util.spec_from_file_location(
        "item_digest", os.path.join(HERE, "item-digest.py"))
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


item_digest = _load_item_digest()

FIXED_DT = (2026, 11, 23, 10, 15, 0)
BATCH_CREATED = "2026-11-23T10:15:00-03:00"
CAPTURED_1 = "2026-11-23T10:20:00-03:00"
CAPTURED_2 = "2026-11-23T11:05:00-03:00"
APP_VERSION = "0.1.0"

RECOGNIZED_TEXT = {
    "text": "Carta de 1923: puerto y comercio.",
    "model_id": "ocr",
    "model_version": "1",
    "model_sha256": "0123456789abcdef" * 4,
    "updated_at": "2026-11-23T10:25:00-03:00",
}

# T4 S5: example transcripts (package v1 `transcript` on interviews).
TRANSCRIPT_PLAIN = {
    "segments": [
        {"start_ms": 0, "end_ms": 100, "text": "hola mundo"},
        {"start_ms": 100, "end_ms": 200, "text": "segundo tramo"},
    ],
    "models": [
        {"model_id": "moonshine-tiny-es", "model_version": "2026.01",
         "model_sha256": "a" * 64},
    ],
    "diarized": False,
    "created_at": "2026-11-23T12:00:00-03:00",
    "updated_at": "2026-11-23T12:01:00-03:00",
}

TRANSCRIPT_DIARIZED = {
    "segments": [
        {"start_ms": 0, "end_ms": 100, "text": "pregunta", "speaker": "1"},
        {"start_ms": 100, "end_ms": 200, "text": "respuesta", "speaker": "2"},
    ],
    "models": [
        {"model_id": "moonshine-tiny-es", "model_version": "2026.01",
         "model_sha256": "+".join(["b" * 64, "c" * 64, "d" * 64,
                                        "e" * 64, "f" * 64, "0" * 64])},
        {"model_id": "silero-vad", "model_version": "5",
         "model_sha256": "c" * 64},
    ],
    "diarized": True,
    "created_at": "2026-11-23T12:00:00-03:00",
    "updated_at": "2026-11-23T12:01:00-03:00",
}

DQT_LUMA = (
    16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55,
    14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62,
    18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92,
    49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99,
)


def sha_hex(data):
    return hashlib.sha256(data).hexdigest()


def jpeg_bytes(width=8, height=8, seed=0x0F, scan_pad=b""):
    """Minimal baseline gray JPEG (single component, standard tables)."""
    if seed == 0xFF:
        seed = 0x0E
    out = bytearray()
    out += b"\xff\xd8"  # SOI
    out += bytes([0xFF, 0xE0, 0x00, 0x10]) + b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
    out += bytes([0xFF, 0xDB, 0x00, 0x43, 0x00]) + bytes(DQT_LUMA)
    out += bytes([0xFF, 0xC0, 0x00, 0x0B, 0x08,
                  (height >> 8) & 0xFF, height & 0xFF,
                  (width >> 8) & 0xFF, width & 0xFF,
                  0x01, 0x01, 0x11, 0x00])
    li = bytes([0, 1] + [0] * 14)
    out += bytes([0xFF, 0xC4, 0x00, 0x14, 0x00]) + li + b"\x00"  # DC table 0
    out += bytes([0xFF, 0xC4, 0x00, 0x14, 0x10]) + li + b"\x00"  # AC table 0
    out += bytes([0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00])
    out += scan_pad + bytes([seed])
    out += b"\xff\xd9"  # EOI
    return bytes(out)


def adts_frame(payload_len=100, rate_index=3, channels=1, profile=1, blocks=0,
               protection_absent=1):
    """One synthetic ADTS frame (layout from scripts/adts-info.py)."""
    header_len = 7 if protection_absent else 9
    frame_length = header_len + payload_len
    header = bytearray(header_len)
    header[0] = 0xFF
    header[1] = 0xF0 | (protection_absent & 0x01)
    header[2] = ((profile & 0x03) << 6) | ((rate_index & 0x0F) << 2) | ((channels >> 2) & 0x01)
    header[3] = ((channels & 0x03) << 6) | ((frame_length >> 11) & 0x03)
    header[4] = (frame_length >> 3) & 0xFF
    header[5] = ((frame_length & 0x07) << 5) | 0x1F
    header[6] = 0xFC | (blocks & 0x03)
    return bytes(header) + bytes(payload_len)


def adts_bytes(frames, payload_len=100):
    return b"".join(adts_frame(payload_len=payload_len) for _ in range(frames))


def adts_duration_ms(frames):
    return int(frames * 1024 * 1000 / 48000 + 0.5)


BAGIT_TXT = b"BagIt-Version: 1.0\nTag-File-Character-Encoding: UTF-8\n"


def manifest_bytes(manifest):
    return json.dumps(manifest, sort_keys=True, indent=2,
                      ensure_ascii=False).encode("utf-8")


def zip_info(name, is_dir=False, external_attr=None):
    info = zipfile.ZipInfo(name, date_time=FIXED_DT)
    info.compress_type = zipfile.ZIP_STORED
    info.create_system = 3
    if external_attr is not None:
        info.external_attr = external_attr
    elif is_dir:
        info.external_attr = (0o40755 << 16)
    else:
        info.external_attr = (0o644 << 16)
    return info


def write_zip(path, entries):
    """entries: list of (name, bytes, props). props: dir | symlink | dup ok."""
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as handle:
        for name, data, props in entries:
            props = props or {}
            if props.get("dir"):
                handle.writestr(zip_info(name, is_dir=True), b"")
            elif props.get("symlink"):
                info = zip_info(name, external_attr=(0o120777 << 16))
                handle.writestr(info, data)
            else:
                handle.writestr(zip_info(name), data)


def set_encrypted_bit(path, target_names):
    """Set the general-purpose encryption bit (bit 0) on stored entries.

    ``ZipFile.writestr`` clears ``flag_bits``, so the bit is patched on the
    raw file, in the local header (+6) and the central directory entry (+8).
    """
    with open(path, "r+b") as handle:
        data = bytearray(handle.read())
        with zipfile.ZipFile(path, "r") as reader:
            infos = {i.filename: i for i in reader.infolist()}
        local_offsets = {}
        for name in target_names:
            info = infos[name]
            at = info.header_offset + 6
            value = struct.unpack_from("<H", data, at)[0] | 0x1
            struct.pack_into("<H", data, at, value)
            local_offsets[name] = info.header_offset
        # Walk the central directory to patch the matching entries.
        eocd = data.rfind(b"PK\x05\x06")
        central_offset = struct.unpack_from("<I", data, eocd + 16)[0]
        at = central_offset
        while data[at:at + 4] == b"PK\x01\x02":
            name_len = struct.unpack_from("<H", data, at + 28)[0]
            extra_len = struct.unpack_from("<H", data, at + 30)[0]
            comment_len = struct.unpack_from("<H", data, at + 32)[0]
            name = bytes(data[at + 46:at + 46 + name_len]).decode("utf-8")
            if name in target_names:
                value = struct.unpack_from("<H", data, at + 8)[0] | 0x1
                struct.pack_into("<H", data, at + 8, value)
            at += 46 + name_len + extra_len + comment_len
        handle.seek(0)
        handle.write(data)
        handle.truncate()


def assemble(path, manifest=None, raw_manifest=None, files=None,
             hash_variant=None, extra=(), omit_tags=(),
             oxum_override=None, tagmanifest_override=None,
             manifest_lines_override=None, baginfo_override=None,
             bagit_override=None,
             encrypted_names=()):
    """Build one deterministic package.

    files: {zip_name: bytes} for data/* content (manifest JSON added
    automatically). hash_variant: {zip_name: bytes} whose digest is used in
    manifest-sha instead of the stored bytes (checksum-mismatch case).
    extra: [(name, bytes, props)] appended after the tag files (duplicates,
    stray dirs, fetch.txt, symlinks...). omit_tags: tag files to skip.
    bagit_override: raw text for bagit.txt (invalid-declaration case);
    the tagmanifest is computed over the overridden bytes so only the
    declaration rule fires.
    """
    files = dict(files or {})
    hash_variant = dict(hash_variant or {})
    if raw_manifest is not None:
        mbytes = raw_manifest
    else:
        mbytes = manifest_bytes(manifest)
    payload = {"data/entropia-package.json": mbytes}
    payload.update(files)
    if manifest_lines_override is not None:
        manifest_text = manifest_lines_override
    else:
        lines = []
        for name in sorted(payload):
            content = hash_variant.get(name, payload[name])
            lines.append("%s  %s" % (sha_hex(content), name))
        manifest_text = "".join(line + "\n" for line in lines)
    msha = manifest_text.encode("utf-8")
    oxum = oxum_override
    if oxum is None:
        oxum = "%d.%d" % (sum(len(b) for b in payload.values()), len(payload))
    if baginfo_override is not None:
        baginfo = baginfo_override.encode("utf-8")
    else:
        baginfo = ("Bag-Software-Agent: EntropIA-App %s\nPayload-Oxum: %s\n"
                   % (APP_VERSION, oxum)).encode("utf-8")
    bagit = BAGIT_TXT if bagit_override is None else bagit_override.encode("utf-8")
    tags = {"bagit.txt": bagit, "bag-info.txt": baginfo,
            "manifest-sha256.txt": msha}
    if tagmanifest_override is not None:
        tsha = tagmanifest_override.encode("utf-8")
    else:
        tsha = "".join(
            "%s  %s\n" % (sha_hex(tags[name]), name)
            for name in ("bagit.txt", "bag-info.txt", "manifest-sha256.txt")
            if name not in omit_tags
        ).encode("utf-8")
    entries = []
    if "bagit.txt" not in omit_tags:
        entries.append(("bagit.txt", tags["bagit.txt"], {}))
    if "bag-info.txt" not in omit_tags:
        entries.append(("bag-info.txt", tags["bag-info.txt"], {}))
    entries.append(("data/entropia-package.json", mbytes, {}))
    for name in sorted(files):
        entries.append((name, files[name], {}))
    if "manifest-sha256.txt" not in omit_tags:
        entries.append(("manifest-sha256.txt", msha, {}))
    if "tagmanifest-sha256.txt" not in omit_tags:
        entries.append(("tagmanifest-sha256.txt", tsha, {}))
    entries.extend(extra)
    write_zip(path, entries)
    if encrypted_names:
        set_encrypted_bit(path, encrypted_names)


def file_entry(path, role, content, duration_ms=None):
    entry = {"path": path, "role": role, "sha256": sha_hex(content),
             "bytes": len(content)}
    if duration_ms is not None:
        entry["duration_ms"] = duration_ms
    return entry


def doc_item(item_id, revision, pages, captured=CAPTURED_1, title="Carta de 1923"):
    return {
        "id": item_id,
        "revision": revision,
        "type": "document",
        "captured_at": captured,
        "metadata": {
            "title": title,
            "date": "1923?",
            "source": "AGN, caja 12, legajo 3",
            "subject": ["puerto", "comercio"],
        },
        "pages": pages,
    }


def photo_item(item_id, revision, files, captured=CAPTURED_1, title="Foto del muelle"):
    return {
        "id": item_id,
        "revision": revision,
        "type": "photo",
        "captured_at": captured,
        "metadata": {"title": title, "coverage": "Montevideo",
                     "subject": ["puerto"]},
        "files": files,
    }


def interview_item(item_id, revision, audio_entry, consent, captured=CAPTURED_2,
                   title="Entrevista a J. G.", markers=(), participants=()):
    item = {
        "id": item_id,
        "revision": revision,
        "type": "interview",
        "captured_at": captured,
        "metadata": {"title": title, "language": "es",
                     "coverage": "Montevideo"},
        "files": [audio_entry],
        "consent": consent,
    }
    if participants:
        item["participants"] = list(participants)
    if markers:
        item["markers"] = list(markers)
    return item


def granted_consent(start_ms=0, end_ms=100):
    return {
        "status": "granted",
        "start_ms": start_ms,
        "end_ms": end_ms,
        "marked_later": False,
        "formula": "Soy Ana P\u00e9rez, del proyecto Puerto e inmigraci\u00f3n. "
                   "\u00bfAcept\u00e1s que grabe esta entrevista?",
        "formula_version": 2,
        "allow_transcription_service": False,
        "allow_cloud_storage": True,
    }


def pending_consent():
    consent = granted_consent()
    consent["status"] = "pending"
    del consent["end_ms"]
    return consent


def base_manifest(batch_id, batch_name, items):
    return {
        "schema_version": 1,
        "app": {"version": APP_VERSION},
        "batch": {"id": batch_id, "name": batch_name,
                  "created_at": BATCH_CREATED},
        "items": items,
    }


# --------------------------------------------------------------------------
# Example builders: each returns (relative_path, expected_entry) and writes
# the zip under out_dir. expected_entry follows the test contract:
# {"result": "valid", "ack": ..., "digests": {...}} plus optional "skipped" |
# {"result": "rejected", "code": ..., "scope": ...} plus optional
# "validator_flags".


def valid_entry(manifest, **extra):
    """Expected entry of a valid example: its acknowledgement and the digest
    of every item (skipped items carry a digest but stay out of the ack)."""
    entry = {"result": "valid"}
    entry.update(item_digest.package_report(manifest))
    entry.update(extra)
    return entry


def build_valid_doc_multipage(out_dir):
    p1o = jpeg_bytes(8, 8, seed=0x11)
    p1e = jpeg_bytes(8, 8, seed=0x22)
    p2o = jpeg_bytes(8, 8, seed=0x33)
    files = {
        "data/items/doc01/page-001.jpg": p1o,
        "data/items/doc01/page-001-edited.jpg": p1e,
        "data/items/doc01/page-002.jpg": p2o,
    }
    manifest = base_manifest("ej-doc-01", "Archivo General, caja 12", [
        doc_item("doc01", 1, [
            {"page_id": "doc01-p1", "recognized_text": dict(RECOGNIZED_TEXT),
             "files": [
                file_entry("items/doc01/page-001.jpg", "original", p1o),
                file_entry("items/doc01/page-001-edited.jpg", "edited", p1e)]},
            {"page_id": "doc01-p2", "files": [
                file_entry("items/doc01/page-002.jpg", "original", p2o)]},
        ]),
    ])
    rel = "valid/doc-multipage.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest)


def build_valid_photo(out_dir):
    content = jpeg_bytes(8, 8, seed=0x44)
    files = {"data/items/foto01/photo.jpg": content}
    item = photo_item("foto01", 1, [
        file_entry("items/foto01/photo.jpg", "original", content)])
    item["recognized_text"] = dict(RECOGNIZED_TEXT)
    manifest = base_manifest("ej-foto-01", "Fotos del puerto", [item])
    rel = "valid/photo.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest)


def build_valid_interview(out_dir):
    audio = adts_bytes(10)
    duration = adts_duration_ms(10)
    files = {"data/items/ent01/interview.aac": audio}
    manifest = base_manifest("ej-ent-01", "Entrevistas 2026", [
        interview_item(
            "ent01", 1,
            file_entry("items/ent01/interview.aac", "audio", audio, duration),
            granted_consent(0, 100),
            markers=[{"ms": 50, "text": "habla del puerto"},
                     {"ms": 150, "text": "corte"}],
            participants=[{"name": "Ana P\u00e9rez", "role": "interviewer"},
                          {"name": "J. G.", "role": "interviewee"}]),
    ])
    rel = "valid/interview-granted.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest)


def build_valid_interview_transcript_plain(out_dir):
    import copy
    audio = adts_bytes(10)
    duration = adts_duration_ms(10)
    files = {"data/items/ent20/interview.aac": audio}
    item = interview_item(
        "ent20", 1,
        file_entry("items/ent20/interview.aac", "audio", audio, duration),
        granted_consent(0, 100), title="Entrevista transcripta")
    item["transcript"] = copy.deepcopy(TRANSCRIPT_PLAIN)
    manifest = base_manifest("ej-ent-20", "Entrevistas 2026", [item])
    rel = "valid/interview-transcript-plain.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest)


def build_valid_interview_transcript_diarized(out_dir):
    import copy
    audio = adts_bytes(10)
    duration = adts_duration_ms(10)
    files = {"data/items/ent21/interview.aac": audio}
    item = interview_item(
        "ent21", 1,
        file_entry("items/ent21/interview.aac", "audio", audio, duration),
        granted_consent(0, 100), title="Entrevista con hablantes",
        participants=[{"name": "Ana", "role": "interviewer"}],
        markers=[{"ms": 50, "text": "inicio"}])
    item["transcript"] = copy.deepcopy(TRANSCRIPT_DIARIZED)
    manifest = base_manifest("ej-ent-21", "Entrevistas 2026", [item])
    rel = "valid/interview-transcript-diarized.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest)


def build_valid_mixed_pending(out_dir):
    page = jpeg_bytes(8, 8, seed=0x55)
    granted_audio = adts_bytes(10)
    granted_duration = adts_duration_ms(10)
    pending_audio = adts_bytes(5)
    pending_duration = adts_duration_ms(5)
    files = {
        "data/items/doc10/page-001.jpg": page,
        "data/items/ent10/interview.aac": granted_audio,
        "data/items/ent11/interview.aac": pending_audio,
    }
    pending = interview_item(
        "ent11", 1,
        file_entry("items/ent11/interview.aac", "audio",
                   pending_audio, pending_duration),
        pending_consent(), title="Entrevista pendiente")
    pending["participants"] = []
    manifest = base_manifest("ej-mixto-01", "Lote mixto", [
        doc_item("doc10", 1, [
            {"page_id": "doc10-p1", "files": [
                file_entry("items/doc10/page-001.jpg", "original", page)]}],
            title="Acta 7"),
        interview_item(
            "ent10", 1,
            file_entry("items/ent10/interview.aac", "audio",
                       granted_audio, granted_duration),
            granted_consent(0, 100), title="Entrevista a M. L."),
        pending,
    ])
    rel = "valid/mixed-pending.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest,
                            skipped=[{"id": "ent11", "consent": "pending"}])


def build_valid_doc_revision2(out_dir):
    # Revision 2 of doc01: p1 gone, p2 first with a new edition, p3 new.
    # The surviving original keeps its exact bytes (originals never change).
    p2o = jpeg_bytes(8, 8, seed=0x33)
    p2e = jpeg_bytes(8, 8, seed=0x66)
    p3o = jpeg_bytes(8, 8, seed=0x77)
    files = {
        "data/items/doc01/page-002.jpg": p2o,
        "data/items/doc01/page-002-edited.jpg": p2e,
        "data/items/doc01/page-003.jpg": p3o,
    }
    manifest = base_manifest("ej-doc-01", "Archivo General, caja 12", [
        doc_item("doc01", 2, [
            {"page_id": "doc01-p2", "files": [
                file_entry("items/doc01/page-002.jpg", "original", p2o),
                file_entry("items/doc01/page-002-edited.jpg", "edited", p2e)]},
            {"page_id": "doc01-p3", "files": [
                file_entry("items/doc01/page-003.jpg", "original", p3o)]},
        ]),
    ])
    rel = "valid/doc-revision2.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files)
    return rel, valid_entry(manifest)


def photo_package(out_dir, rel, item_id="foto01", seed=0x44, mutate=None,
                  files_extra=None, manifest_mutate=None,
                  expected=None, **assemble_kw):
    content = jpeg_bytes(8, 8, seed=seed)
    files = {"data/items/%s/photo.jpg" % item_id: content}
    if files_extra:
        files.update(files_extra)
    item = photo_item(item_id, 1, [
        file_entry("items/%s/photo.jpg" % item_id, "original", content)])
    manifest = base_manifest("ej-%s" % item_id, "Lote %s" % item_id, [item])
    if manifest_mutate is not None:
        manifest = manifest_mutate(manifest, files)
    if mutate is not None:
        mutate(manifest, files)
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files,
             **assemble_kw)
    return rel, expected


def interview_package(out_dir, rel, item_id="ent01", frames=10, seed_media=None,
                      mutate=None, expected=None, **assemble_kw):
    audio = adts_bytes(frames)
    duration = adts_duration_ms(frames)
    files = {"data/items/%s/interview.aac" % item_id: audio}
    item = interview_item(
        item_id, 1,
        file_entry("items/%s/interview.aac" % item_id, "audio", audio, duration),
        granted_consent(0, 100),
        markers=[{"ms": 50, "text": "habla del puerto"}])
    manifest = base_manifest("ej-%s" % item_id, "Lote %s" % item_id, [item])
    if mutate is not None:
        mutate(manifest, files, audio, duration)
    assemble(os.path.join(out_dir, rel), manifest=manifest, files=files,
             **assemble_kw)
    return rel, expected


def build_invalid(out_dir):
    results = []

    def mutate_files_entry(manifest, files, key, value):
        manifest["items"][0]["files"][0][key] = value

    # checksum_mismatch: stored bytes differ from manifest-sha (whole
    # package). hash_variant puts the original digest in the manifest line
    # while the zip stores (and CRC-covers) the altered bytes, so sizes
    # still match and only the checksum rule fires.
    content = jpeg_bytes(8, 8, seed=0x44)
    altered = bytes(b ^ 0xFF if i == 60 else b
                    for i, b in enumerate(bytearray(content)))
    ck_manifest = base_manifest("ej-ck", "Lote ck", [
        photo_item("foto01", 1, [
            file_entry("items/foto01/photo.jpg", "original", content)])])
    rel = "invalid/checksum-mismatch.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=ck_manifest,
             files={"data/items/foto01/photo.jpg": altered},
             hash_variant={"data/items/foto01/photo.jpg": content})
    results.append((rel, {"result": "rejected", "code": "checksum_mismatch",
                          "scope": "package"}))

    # manifest_sha_mismatch: files[].sha256 differs from manifest line.
    def wrong_sha(manifest, files):
        manifest["items"][0]["files"][0]["sha256"] = "0" * 64
    results.append(photo_package(
        out_dir, "invalid/manifest-sha-mismatch.entropia.zip",
        mutate=wrong_sha,
        expected={"result": "rejected", "code": "manifest_sha_mismatch",
                  "scope": "item", "item": "foto01"}))

    # byte_count_mismatch.
    def wrong_bytes(manifest, files):
        manifest["items"][0]["files"][0]["bytes"] += 1
    results.append(photo_package(
        out_dir, "invalid/byte-count-mismatch.entropia.zip",
        mutate=wrong_bytes,
        expected={"result": "rejected", "code": "byte_count_mismatch",
                  "scope": "item", "item": "foto01"}))

    # payload_oxum_mismatch.
    results.append(photo_package(
        out_dir, "invalid/payload-oxum-mismatch.entropia.zip",
        oxum_override="1.1",
        expected={"result": "rejected", "code": "payload_oxum_mismatch",
                  "scope": "package"}))

    # tagmanifest_mismatch.
    results.append(photo_package(
        out_dir, "invalid/tagmanifest-mismatch.entropia.zip",
        tagmanifest_override="0" * 64 + "  bagit.txt\n",
        expected={"result": "rejected", "code": "tagmanifest_mismatch",
                  "scope": "package"}))

    # missing_tag_file (bag-info.txt omitted).
    results.append(photo_package(
        out_dir, "invalid/missing-tag-file.entropia.zip",
        omit_tags=("bag-info.txt",),
        expected={"result": "rejected", "code": "missing_tag_file",
                  "scope": "package"}))

    # invalid_bagit_declaration (bagit.txt without its required lines;
    # the tagmanifest is computed over the same bytes so only the
    # declaration rule fires).
    results.append(photo_package(
        out_dir, "invalid/invalid-bagit-declaration.entropia.zip",
        bagit_override=("BagIt-Version: 0.97\n"
                        "Tag-File-Character-Encoding: UTF-8\n"),
        expected={"result": "rejected",
                  "code": "invalid_bagit_declaration",
                  "scope": "package"}))

    # fetch_txt_present.
    results.append(photo_package(
        out_dir, "invalid/fetch-txt.entropia.zip",
        extra=[("fetch.txt", b"data/items/foto01/photo.jpg\n", {})],
        expected={"result": "rejected", "code": "fetch_txt_present",
                  "scope": "package"}))

    # future_schema_version.
    def future(manifest, files):
        manifest["schema_version"] = 2
    results.append(photo_package(
        out_dir, "invalid/future-schema.entropia.zip",
        mutate=future,
        expected={"result": "rejected", "code": "future_schema_version",
                  "scope": "package"}))

    # invalid_manifest (not JSON).
    files = {"data/items/foto01/photo.jpg": jpeg_bytes(8, 8, seed=0x44)}
    rel = "invalid/invalid-manifest.entropia.zip"
    assemble(os.path.join(out_dir, rel), raw_manifest=b"{not json",
             files=files)
    results.append((rel, {"result": "rejected", "code": "invalid_manifest",
                          "scope": "package"}))

    # missing_file (files[] points at an absent path).
    def ghost(manifest, files):
        manifest["items"][0]["files"].append(
            {"path": "items/foto01/ghost.jpg", "role": "original",
             "sha256": "1" * 64, "bytes": 100})
    results.append(photo_package(
        out_dir, "invalid/missing-file.entropia.zip",
        mutate=ghost,
        expected={"result": "rejected", "code": "missing_file",
                  "scope": "package"}))

    # unreferenced_file (extra file inside data/ with no files[] owner).
    results.append(photo_package(
        out_dir, "invalid/unreferenced-file.entropia.zip",
        files_extra={"data/items/foto01/stray.jpg":
                     jpeg_bytes(8, 8, seed=0x51)},
        expected={"result": "rejected", "code": "unreferenced_file",
                  "scope": "package"}))

    # unexpected_entry (stray file outside data/ that is not a tag file).
    results.append(photo_package(
        out_dir, "invalid/unexpected-entry.entropia.zip",
        extra=[("notes.txt", b"stray file outside data/\n", {})],
        expected={"result": "rejected", "code": "unexpected_entry",
                  "scope": "package"}))

    # duplicate_file_reference.
    def dup_ref(manifest, files):
        manifest["items"].append(
            {"id": "foto02", "revision": 1, "type": "photo",
             "captured_at": CAPTURED_1,
             "metadata": {"title": "Otra foto"},
             "files": [dict(manifest["items"][0]["files"][0])]})
    results.append(photo_package(
        out_dir, "invalid/duplicate-file-reference.entropia.zip",
        mutate=dup_ref,
        expected={"result": "rejected", "code": "duplicate_file_reference",
                  "scope": "package"}))

    # path_traversal (directory entry keeps the code isolated: a file entry
    # would also need manifest/unreferenced handling).
    results.append(photo_package(
        out_dir, "invalid/path-traversal.entropia.zip",
        extra=[("data/../evil/", b"", {"dir": True})],
        expected={"result": "rejected", "code": "path_traversal",
                  "scope": "package"}))

    # absolute_path.
    results.append(photo_package(
        out_dir, "invalid/absolute-path.entropia.zip",
        extra=[("/absdir/", b"", {"dir": True})],
        expected={"result": "rejected", "code": "absolute_path",
                  "scope": "package"}))

    # symlink_entry (valid JPEG bytes, fully referenced: only the zip rule).
    link_content = jpeg_bytes(8, 8, seed=0x52)
    link_files = {
        "data/items/foto01/photo.jpg": jpeg_bytes(8, 8, seed=0x44),
        "data/items/foto01/link.jpg": link_content,
    }
    link_manifest = base_manifest("ej-symlink", "Lote symlink", [
        photo_item("foto01", 1, [
            file_entry("items/foto01/photo.jpg", "original",
                       link_files["data/items/foto01/photo.jpg"]),
            file_entry("items/foto01/link.jpg", "edited", link_content)])])
    rel = "invalid/symlink.entropia.zip"
    full = os.path.join(out_dir, rel)
    assemble(full, manifest=link_manifest,
             files={"data/items/foto01/photo.jpg":
                    link_files["data/items/foto01/photo.jpg"],
                    "data/items/foto01/link.jpg": link_content})
    _convert_to_symlink(full, "data/items/foto01/link.jpg")
    results.append((rel, {"result": "rejected", "code": "symlink_entry",
                          "scope": "package"}))

    # encrypted_entry.
    rel = "invalid/encrypted.entropia.zip"
    full = os.path.join(out_dir, rel)
    results.append(photo_package(
        out_dir, rel,
        expected={"result": "rejected", "code": "encrypted_entry",
                  "scope": "package",
                  "note": "entry is unreadable, so checksum and Payload-Oxum also fail as a consequence"}))
    set_encrypted_bit(full, ["data/items/foto01/photo.jpg"])

    # duplicate_entry.
    dup_content = jpeg_bytes(8, 8, seed=0x44)
    rel = "invalid/duplicate-entry.entropia.zip"
    dup_manifest = base_manifest("ej-dup", "Lote dup", [
        photo_item("foto01", 1, [
            file_entry("items/foto01/photo.jpg", "original", dup_content)])])
    assemble(os.path.join(out_dir, rel), manifest=dup_manifest,
             files={"data/items/foto01/photo.jpg": dup_content},
             extra=[("data/items/foto01/photo.jpg", dup_content, {})])
    results.append((rel, {"result": "rejected", "code": "duplicate_entry",
                          "scope": "package"}))

    # case_collision (original + edited differ only by case).
    upper = jpeg_bytes(8, 8, seed=0x53)
    lower = jpeg_bytes(8, 8, seed=0x54)
    case_files = {"data/items/foto01/File.jpg": upper,
                  "data/items/foto01/file.jpg": lower}
    case_manifest = base_manifest("ej-case", "Lote case", [
        photo_item("foto01", 1, [
            file_entry("items/foto01/File.jpg", "original", upper),
            file_entry("items/foto01/file.jpg", "edited", lower)])])
    rel = "invalid/case-collision.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=case_manifest,
             files=case_files)
    results.append((rel, {"result": "rejected", "code": "case_collision",
                          "scope": "package"}))

    # unicode_collision (NFC vs NFD cafe). Non-ASCII names cannot satisfy
    # the schema path pattern, so the pair rides as extra manifest-listed
    # files (flagged unreferenced as a consequence) while the zip-level
    # case_collision rule is what the example demonstrates.
    nfc = jpeg_bytes(8, 8, seed=0x55)
    nfd = jpeg_bytes(8, 8, seed=0x56)
    uni_base = jpeg_bytes(8, 8, seed=0x44)
    uni_files = {"data/items/foto01/photo.jpg": uni_base,
                 "data/items/foto01/caf\u00e9.jpg": nfc,
                 "data/items/foto01/cafe\u0301.jpg": nfd}
    uni_manifest = base_manifest("ej-uni", "Lote uni", [
        photo_item("foto01", 1, [
            file_entry("items/foto01/photo.jpg", "original", uni_base)])])
    rel = "invalid/unicode-collision.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=uni_manifest,
             files=uni_files)
    results.append((rel, {"result": "rejected", "code": "case_collision",
                          "scope": "package",
                          "note": "colliding names cannot be schema-valid references, so they ride as extra files and are also unreferenced"}))

    # Size/count caps via validator --max-* overrides (files stay tiny).
    results.append(photo_package(
        out_dir, "invalid/too-many-entries.entropia.zip",
        expected={"result": "rejected", "code": "too_many_entries",
                  "scope": "package",
                  "validator_flags": ["--max-entries=5"]}))
    results.append(photo_package(
        out_dir, "invalid/file-too-large.entropia.zip",
        expected={"result": "rejected", "code": "file_too_large",
                  "scope": "package",
                  "validator_flags": ["--max-file-bytes=10"]}))
    results.append(photo_package(
        out_dir, "invalid/manifest-too-large.entropia.zip",
        expected={"result": "rejected", "code": "manifest_too_large",
                  "scope": "package",
                  "validator_flags": ["--max-manifest-bytes=100"]}))
    results.append(photo_package(
        out_dir, "invalid/tag-file-too-large.entropia.zip",
        expected={"result": "rejected", "code": "tag_file_too_large",
                  "scope": "package",
                  "validator_flags": ["--max-tag-file-bytes=20"]}))
    # Total-decompressed ceiling hook (tiny files, capped validator).
    results.append(photo_package(
        out_dir, "invalid/total-too-large.entropia.zip",
        expected={"result": "rejected", "code": "package_too_large",
                  "scope": "package",
                  "note": "total-decompressed ceiling",
                  "validator_flags": ["--max-total-bytes=10"]}))

    # duplicate_item_id.
    dup_a = jpeg_bytes(8, 8, seed=0x44)
    dup_b = jpeg_bytes(8, 8, seed=0x61)
    dup_manifest = base_manifest("ej-dup-id", "Lote dup id", [
        photo_item("foto01", 1, [
            file_entry("items/foto01/a.jpg", "original", dup_a)],
            title="Foto A"),
        photo_item("foto01", 2, [
            file_entry("items/foto01/b.jpg", "original", dup_b)],
            title="Foto B"),
    ])
    rel = "invalid/duplicate-item-id.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=dup_manifest,
             files={"data/items/foto01/a.jpg": dup_a,
                    "data/items/foto01/b.jpg": dup_b})
    results.append((rel, {"result": "rejected",
                          "code": "duplicate_item_id", "scope": "item"}))

    # duplicate_page_id.
    page_jpeg = jpeg_bytes(8, 8, seed=0x44)
    page_files = {"data/items/docA/page-001.jpg": page_jpeg,
                  "data/items/docB/page-001.jpg": jpeg_bytes(8, 8, seed=0x57)}
    page_manifest = base_manifest("ej-dup-page", "Lote dup page", [
        doc_item("docA", 1, [{"page_id": "shared-p1", "files": [
            file_entry("items/docA/page-001.jpg", "original", page_jpeg)]}],
            title="Doc A"),
        doc_item("docB", 1, [{"page_id": "shared-p1", "files": [
            file_entry("items/docB/page-001.jpg", "original",
                       page_files["data/items/docB/page-001.jpg"])]}],
            title="Doc B"),
    ])
    rel = "invalid/duplicate-page-id.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=page_manifest,
             files=page_files)
    results.append((rel, {"result": "rejected", "code": "duplicate_page_id",
                          "scope": "item"}))

    # page_two_originals.
    two_a = jpeg_bytes(8, 8, seed=0x58)
    two_b = jpeg_bytes(8, 8, seed=0x59)
    two_files = {"data/items/docT/page-001.jpg": two_a,
                 "data/items/docT/page-001b.jpg": two_b}
    two_manifest = base_manifest("ej-two-orig", "Lote two orig", [
        doc_item("docT", 1, [{"page_id": "docT-p1", "files": [
            file_entry("items/docT/page-001.jpg", "original", two_a),
            file_entry("items/docT/page-001b.jpg", "original", two_b)]}],
            title="Doc T")])
    rel = "invalid/page-two-originals.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=two_manifest,
             files=two_files)
    results.append((rel, {"result": "rejected", "code": "page_two_originals",
                          "scope": "item", "item": "docT"}))

    # edited_without_original.
    ed = jpeg_bytes(8, 8, seed=0x5A)
    ed_files = {"data/items/docE/page-001-edited.jpg": ed}
    ed_manifest = base_manifest("ej-ed-no-orig", "Lote ed", [
        doc_item("docE", 1, [{"page_id": "docE-p1", "files": [
            file_entry("items/docE/page-001-edited.jpg", "edited", ed)]}],
            title="Doc E")])
    rel = "invalid/edited-without-original.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=ed_manifest, files=ed_files)
    results.append((rel, {"result": "rejected",
                          "code": "edited_without_original",
                          "scope": "item", "item": "docE"}))

    # extension_role_mismatch (role original, .aac path, real JPEG bytes:
    # content matches the role, so only the role/extension rule fires).
    mm_content = jpeg_bytes(8, 8, seed=0x44)
    mm_files = {"data/items/fotoM/sound.aac": mm_content}
    mm_manifest = base_manifest("ej-mm", "Lote mm", [
        photo_item("fotoM", 1, [
            file_entry("items/fotoM/sound.aac", "original", mm_content)],
            title="Foto M")])
    rel = "invalid/extension-role-mismatch.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=mm_manifest, files=mm_files)
    results.append((rel, {"result": "rejected",
                          "code": "extension_role_mismatch",
                          "scope": "item", "item": "fotoM"}))

    # content_extension_mismatch (.jpg holding text).
    fake = b"this is not a jpeg file, just text with a .jpg name"
    fake_files = {"data/items/fotoC/photo.jpg": fake}
    fake_manifest = base_manifest("ej-fake", "Lote fake", [
        photo_item("fotoC", 1, [
            file_entry("items/fotoC/photo.jpg", "original", fake)],
            title="Foto C")])
    rel = "invalid/content-extension-mismatch.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=fake_manifest,
             files=fake_files)
    results.append((rel, {"result": "rejected",
                          "code": "content_extension_mismatch",
                          "scope": "item", "item": "fotoC"}))

    # jpeg_truncated (valid header, EOI cut off).
    trunc = jpeg_bytes(8, 8, seed=0x44)[:-4]
    trunc_files = {"data/items/fotoT/photo.jpg": trunc}
    trunc_manifest = base_manifest("ej-trunc", "Lote trunc", [
        photo_item("fotoT", 1, [
            file_entry("items/fotoT/photo.jpg", "original", trunc)],
            title="Foto T")])
    rel = "invalid/jpeg-truncated.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=trunc_manifest,
             files=trunc_files)
    results.append((rel, {"result": "rejected", "code": "jpeg_truncated",
                          "scope": "item", "item": "fotoT"}))

    # jpeg_corrupt (SOI + SOF valid, EOI present, reserved marker in scan).
    good = jpeg_bytes(8, 8, seed=0x44)
    corrupt = good[:-3] + b"\x00\x00\x00\xff\x01" + b"\xff\xd9"
    corrupt_files = {"data/items/fotoX/photo.jpg": corrupt}
    corrupt_manifest = base_manifest("ej-corrupt", "Lote corrupt", [
        photo_item("fotoX", 1, [
            file_entry("items/fotoX/photo.jpg", "original", corrupt)],
            title="Foto X")])
    rel = "invalid/jpeg-corrupt.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=corrupt_manifest,
             files=corrupt_files)
    results.append((rel, {"result": "rejected", "code": "jpeg_corrupt",
                          "scope": "item", "item": "fotoX"}))

    # image_too_large (crafted SOF 20000x20000 = 400 MP, tiny file).
    huge = jpeg_bytes(20000, 20000, seed=0x44)
    huge_files = {"data/items/fotoH/photo.jpg": huge}
    huge_manifest = base_manifest("ej-huge", "Lote huge", [
        photo_item("fotoH", 1, [
            file_entry("items/fotoH/photo.jpg", "original", huge)],
            title="Foto H")])
    rel = "invalid/image-too-large.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=huge_manifest,
             files=huge_files)
    results.append((rel, {"result": "rejected", "code": "image_too_large",
                          "scope": "item", "item": "fotoH"}))

    # not_aac_lc.
    garbage = b"NOT-ADTS, just text with an .aac name..........."
    garbage_files = {"data/items/entB/interview.aac": garbage}
    garbage_manifest = base_manifest("ej-bad-audio", "Lote bad audio", [
        interview_item(
            "entB", 1,
            file_entry("items/entB/interview.aac", "audio", garbage, 213),
            granted_consent(0, 100), title="Entrevista B")])
    rel = "invalid/not-aac-lc.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=garbage_manifest,
             files=garbage_files)
    results.append((rel, {"result": "rejected", "code": "not_aac_lc",
                          "scope": "item", "item": "entB"}))

    # duration_mismatch.
    def bad_duration(manifest, files, audio, duration):
        manifest["items"][0]["files"][0]["duration_ms"] = duration + 5000
    results.append(interview_package(
        out_dir, "invalid/duration-mismatch.entropia.zip",
        mutate=bad_duration,
        expected={"result": "rejected", "code": "duration_mismatch",
                  "scope": "item", "item": "ent01"}))

    # consent_out_of_bounds (end beyond the counted audio).
    def bad_consent(manifest, files, audio, duration):
        manifest["items"][0]["consent"]["end_ms"] = duration + 1000
    results.append(interview_package(
        out_dir, "invalid/consent-out-of-bounds.entropia.zip",
        mutate=bad_consent,
        expected={"result": "rejected", "code": "consent_out_of_bounds",
                  "scope": "item", "item": "ent01"}))

    # marker_out_of_bounds.
    def bad_marker(manifest, files, audio, duration):
        manifest["items"][0]["markers"].append(
            {"ms": duration + 500, "text": "fuera"})
    results.append(interview_package(
        out_dir, "invalid/marker-out-of-bounds.entropia.zip",
        mutate=bad_marker,
        expected={"result": "rejected", "code": "marker_out_of_bounds",
                  "scope": "item", "item": "ent01"}))

    # schema_violation (photo missing metadata.title).
    def no_title(manifest, files):
        del manifest["items"][0]["metadata"]["title"]
    results.append(photo_package(
        out_dir, "invalid/schema-violation.entropia.zip",
        mutate=no_title,
        expected={"result": "rejected", "code": "schema_violation",
                  "scope": "item", "item": "foto01"}))

    # schema_violation (recognized_text missing its required model_id).
    def bad_recognized(manifest, files):
        rec = dict(RECOGNIZED_TEXT)
        del rec["model_id"]
        manifest["items"][0]["recognized_text"] = rec
    results.append(photo_package(
        out_dir, "invalid/recognized-text-malformed.entropia.zip",
        mutate=bad_recognized,
        expected={"result": "rejected", "code": "schema_violation",
                  "scope": "item", "item": "foto01"}))

    # schema_violation (item-level recognized_text on an interview; only
    # photo items carry it at item level, documents carry it per page).
    def interview_with_text(manifest, files, audio, duration):
        manifest["items"][0]["recognized_text"] = dict(RECOGNIZED_TEXT)
    results.append(interview_package(
        out_dir, "invalid/recognized-text-interview.entropia.zip",
        mutate=interview_with_text,
        expected={"result": "rejected", "code": "schema_violation",
                  "scope": "item", "item": "ent01"}))

    # schema_violation (item-level recognized_text on a document; documents
    # carry it per page, only photo items carry it at item level). The page
    # keeps valid page-level text so only the item-level rule fires.
    doc_text_content = jpeg_bytes(8, 8, seed=0x44)
    doc_text_files = {"data/items/doc01/page-001.jpg": doc_text_content}
    doc_text_manifest = base_manifest("ej-doc01", "Lote doc01", [
        doc_item("doc01", 1, [
            {"page_id": "doc01-p1",
             "recognized_text": dict(RECOGNIZED_TEXT),
             "files": [
                file_entry("items/doc01/page-001.jpg", "original",
                           doc_text_content)]}],
            title="Carta de 1923")])
    doc_text_manifest["items"][0]["recognized_text"] = dict(RECOGNIZED_TEXT)
    rel = "invalid/recognized-text-document.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=doc_text_manifest,
             files=doc_text_files)
    results.append((rel, {"result": "rejected", "code": "schema_violation",
                          "scope": "item", "item": "doc01"}))

    # T4 S5 transcript placement: transcript on a document (only interviews).
    import copy as _copy
    doc_tr_content = jpeg_bytes(8, 8, seed=0x44)
    doc_tr_files = {"data/items/doc01/page-001.jpg": doc_tr_content}
    doc_tr_manifest = base_manifest("ej-doc01", "Lote doc01", [
        doc_item("doc01", 1, [
            {"page_id": "doc01-p1",
             "files": [
                file_entry("items/doc01/page-001.jpg", "original",
                           doc_tr_content)]}],
            title="Carta de 1923")])
    doc_tr_manifest["items"][0]["transcript"] = _copy.deepcopy(TRANSCRIPT_PLAIN)
    rel = "invalid/transcript-document.entropia.zip"
    assemble(os.path.join(out_dir, rel), manifest=doc_tr_manifest,
             files=doc_tr_files)
    results.append((rel, {"result": "rejected", "code": "schema_violation",
                          "scope": "item", "item": "doc01"}))

    # T4 S5 transcript placement: transcript on a photo (only interviews).
    def photo_with_transcript(manifest, files):
        manifest["items"][0]["transcript"] = _copy.deepcopy(TRANSCRIPT_PLAIN)
    results.append(photo_package(
        out_dir, "invalid/transcript-photo.entropia.zip",
        mutate=photo_with_transcript,
        expected={"result": "rejected", "code": "schema_violation",
                  "scope": "item", "item": "foto01"}))

    # T4 S5 transcript_out_of_bounds: segment end before start.
    def transcript_end_before_start(manifest, files, audio, duration):
        bad = _copy.deepcopy(TRANSCRIPT_PLAIN)
        bad["segments"] = [{"start_ms": 200, "end_ms": 100, "text": "al revés"}]
        manifest["items"][0]["transcript"] = bad
    results.append(interview_package(
        out_dir, "invalid/transcript-end-before-start.entropia.zip",
        mutate=transcript_end_before_start,
        expected={"result": "rejected", "code": "transcript_out_of_bounds",
                  "scope": "item", "item": "ent01"}))

    # T4 S5 transcript_out_of_bounds: segment beyond duration + tolerance.
    def transcript_beyond_duration(manifest, files, audio, duration):
        bad = _copy.deepcopy(TRANSCRIPT_PLAIN)
        bad["segments"] = [{"start_ms": 0, "end_ms": duration + 5000, "text": "lejos"}]
        manifest["items"][0]["transcript"] = bad
    results.append(interview_package(
        out_dir, "invalid/transcript-beyond-duration.entropia.zip",
        mutate=transcript_beyond_duration,
        expected={"result": "rejected", "code": "transcript_out_of_bounds",
                  "scope": "item", "item": "ent01"}))

    return results


def _convert_to_symlink(zip_path, name):
    """Set the Unix symlink file-type bits on one central-directory entry."""
    with open(zip_path, "r+b") as handle:
        data = bytearray(handle.read())
        eocd = data.rfind(b"PK\x05\x06")
        central_offset = struct.unpack_from("<I", data, eocd + 16)[0]
        at = central_offset
        patched = False
        while data[at:at + 4] == b"PK\x01\x02":
            name_len = struct.unpack_from("<H", data, at + 28)[0]
            extra_len = struct.unpack_from("<H", data, at + 30)[0]
            comment_len = struct.unpack_from("<H", data, at + 32)[0]
            entry_name = bytes(data[at + 46:at + 46 + name_len]).decode("utf-8")
            if entry_name == name:
                struct.pack_into("<I", data, at + 38, (0o120777 << 16))
                patched = True
            at += 46 + name_len + extra_len + comment_len
        assert patched, "entry not found: %s" % name
        handle.seek(0)
        handle.write(data)
        handle.truncate()


# --------------------------------------------------------------------------


def build_all(out_dir):
    for sub in ("valid", "invalid"):
        os.makedirs(os.path.join(out_dir, sub), exist_ok=True)
    results = []
    results.append(build_valid_doc_multipage(out_dir))
    results.append(build_valid_photo(out_dir))
    results.append(build_valid_interview(out_dir))
    results.append(build_valid_interview_transcript_plain(out_dir))
    results.append(build_valid_interview_transcript_diarized(out_dir))
    results.append(build_valid_mixed_pending(out_dir))
    results.append(build_valid_doc_revision2(out_dir))
    results.extend(build_invalid(out_dir))
    expected = {"generated_by": "spec/tools/make-examples.py",
                "notes": ("validator_flags are test hooks documented in "
                          "validate-package.py; the capped files stay tiny "
                          "on purpose."),
                "files": {rel: entry for rel, entry in sorted(results)}}
    with open(os.path.join(out_dir, "expected.json"), "w",
              encoding="utf-8") as handle:
        json.dump(expected, handle, sort_keys=True, indent=2,
                  ensure_ascii=False)
        handle.write("\n")
    return expected


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Generate deterministic fase-1 example packages.")
    parser.add_argument("--out", default=DEFAULT_OUT,
                        help="output directory (default: spec/examples)")
    args = parser.parse_args(argv)
    expected = build_all(args.out)
    total = 0
    for dirpath, _dirnames, filenames in os.walk(args.out):
        for name in filenames:
            total += os.path.getsize(os.path.join(dirpath, name))
    print("wrote %d examples + expected.json (%d bytes total)"
          % (len(expected["files"]), total))


if __name__ == "__main__":
    main()
