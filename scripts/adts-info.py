#!/usr/bin/env python3
"""Inspect an AAC-LC in ADTS (.aac) file by walking its frames.

Prints the frame count, profile (must be LC), sample rate, channel count,
duration in milliseconds (frames x 1024 x 1000 / sample rate, rounded) and
the trailing bytes that do not form a complete frame.

Exit status is 0 on success and non-zero when the file is not valid ADTS.
Only the Python standard library is used.
"""

import argparse
import os
import sys
import tempfile

SAMPLE_RATES = (
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
    16000, 12000, 11025, 8000, 7350,
)

PROFILE_NAMES = ("Main", "LC", "SSR")


class AdtsError(ValueError):
    """The file is not valid AAC-LC in ADTS."""


def parse_adts(data):
    """Walk ADTS frames in data, return a dict with the stream summary."""
    offset = 0
    frames = 0
    samples = 0
    sample_rate = None
    channels = None
    size = len(data)
    if size == 0:
        raise AdtsError("empty file")
    while True:
        remaining = size - offset
        if remaining < 7:
            break
        b0 = data[offset]
        b1 = data[offset + 1]
        if b0 != 0xFF or (b1 & 0xF0) != 0xF0:
            if frames == 0:
                raise AdtsError("invalid syncword at offset %d" % offset)
            break
        if (b1 & 0x06) != 0:
            raise AdtsError("invalid layer at offset %d" % offset)
        protection_absent = b1 & 0x01
        header_len = 7 if protection_absent else 9
        if remaining < header_len:
            break
        b2 = data[offset + 2]
        b3 = data[offset + 3]
        b4 = data[offset + 4]
        b5 = data[offset + 5]
        profile = (b2 >> 6) & 0x03
        if profile != 1:
            name = PROFILE_NAMES[profile] if profile < 3 else "reserved"
            raise AdtsError("profile is %s, must be LC" % name)
        rate_index = (b2 >> 2) & 0x0F
        if rate_index >= len(SAMPLE_RATES):
            raise AdtsError("invalid sample rate index at offset %d" % offset)
        rate = SAMPLE_RATES[rate_index]
        channel_config = ((b2 & 0x01) << 2) | (b3 >> 6)
        frame_length = ((b3 & 0x03) << 11) | (b4 << 3) | (b5 >> 5)
        if frame_length < header_len:
            raise AdtsError("frame too short at offset %d" % offset)
        if offset + frame_length > size:
            break
        blocks = data[offset + 6] & 0x03
        if sample_rate is None:
            sample_rate = rate
            channels = channel_config
        elif rate != sample_rate or channel_config != channels:
            raise AdtsError("inconsistent stream at offset %d" % offset)
        frames += 1
        samples += (blocks + 1) * 1024
        offset += frame_length
    if frames == 0:
        raise AdtsError("no complete ADTS frame found")
    duration_ms = int(samples * 1000 / sample_rate + 0.5)
    return {
        "frames": frames,
        "profile": "LC",
        "sample_rate": sample_rate,
        "channels": channels,
        "duration_ms": duration_ms,
        "trailing_bytes": size - offset,
    }


def make_frame(sample_rate_index=3, channels=1, payload_len=100, protection_absent=1,
               profile=1, blocks=0):
    """Build one synthetic ADTS frame (header + zero payload)."""
    header_len = 7 if protection_absent else 9
    frame_length = header_len + payload_len
    header = bytearray(header_len)
    header[0] = 0xFF
    header[1] = 0xF0 | (protection_absent & 0x01)
    header[2] = ((profile & 0x03) << 6) | ((sample_rate_index & 0x0F) << 2) | ((channels >> 2) & 0x01)
    header[3] = ((channels & 0x03) << 6) | ((frame_length >> 11) & 0x03)
    header[4] = (frame_length >> 3) & 0xFF
    header[5] = ((frame_length & 0x07) << 5) | 0x1F
    header[6] = 0xFC | (blocks & 0x03)
    if not protection_absent:
        header[7] = 0x00
        header[8] = 0x00
    return bytes(header) + bytes(payload_len)


def check(name, got, want):
    if got != want:
        raise AssertionError("%s: got %r, want %r" % (name, got, want))


def max_loss_ms(sample_rate):
    """Worst-case audio loss of a cut: at most one partial frame is lost."""
    return int(1024 * 1000 / sample_rate + 0.5)


def truncate_file(path):
    """Truncate PATH at the last complete ADTS frame (mirrors AdtsRecovery)."""
    with open(path, "rb") as handle:
        data = handle.read()
    info = parse_adts(data)
    kept = len(data) - info["trailing_bytes"]
    if info["trailing_bytes"] > 0:
        with open(path, "wb") as handle:
            handle.write(data[:kept])
    return kept, info


def self_test():
    failures = []

    def case(name, func):
        try:
            func()
        except Exception as exc:  # noqa: BLE001 - self-test reports everything
            failures.append("%s: %s" % (name, exc))

    def valid_frames():
        blob = b"".join(make_frame() for _ in range(10))
        with tempfile.NamedTemporaryFile(suffix=".aac", delete=False) as tmp:
            tmp.write(blob)
            tmp_path = tmp.name
        try:
            info = parse_adts(open(tmp_path, "rb").read())
        finally:
            os.unlink(tmp_path)
        check("frames", info["frames"], 10)
        check("profile", info["profile"], "LC")
        check("sample_rate", info["sample_rate"], 48000)
        check("channels", info["channels"], 1)
        check("duration_ms", info["duration_ms"], int(10 * 1024 * 1000 / 48000 + 0.5))
        check("trailing_bytes", info["trailing_bytes"], 0)

    def cut_last_frame():
        blob = b"".join(make_frame() for _ in range(4))
        blob += make_frame()[:20]
        info = parse_adts(blob)
        check("frames", info["frames"], 4)
        check("trailing_bytes", info["trailing_bytes"], 20)

    def bad_syncword():
        try:
            parse_adts(b"\x00\x00bad header!!!!!")
        except AdtsError:
            return
        raise AssertionError("invalid header accepted")

    def non_lc_profile():
        try:
            parse_adts(make_frame(profile=0))
        except AdtsError:
            return
        raise AssertionError("Main profile accepted")

    def inconsistent_rate():
        blob = make_frame(sample_rate_index=3) + make_frame(sample_rate_index=4)
        try:
            parse_adts(blob)
        except AdtsError:
            return
        raise AssertionError("mixed sample rates accepted")

    def frame_overrun_is_trailing():
        blob = make_frame(payload_len=50) + b"\xff\xf0"
        info = parse_adts(blob)
        check("frames", info["frames"], 1)
        check("trailing_bytes", info["trailing_bytes"], 2)

    def crc_header_parses():
        blob = b"".join(make_frame(protection_absent=0) for _ in range(3))
        info = parse_adts(blob)
        check("frames", info["frames"], 3)
        check("trailing_bytes", info["trailing_bytes"], 0)

    def empty_is_invalid():
        try:
            parse_adts(b"")
        except AdtsError:
            return
        raise AssertionError("empty file accepted")

    def truncate_whole_plus_cut():
        blob = b"".join(make_frame() for _ in range(4))
        blob += make_frame()[:20]
        with tempfile.NamedTemporaryFile(suffix=".aac", delete=False) as tmp:
            tmp.write(blob)
            tmp_path = tmp.name
        try:
            kept, info = truncate_file(tmp_path)
            check("frames", info["frames"], 4)
            check("discarded", info["trailing_bytes"], 20)
            check("kept", kept, len(blob) - 20)
            again = parse_adts(open(tmp_path, "rb").read())
            check("reparse-frames", again["frames"], 4)
            check("reparse-trailing", again["trailing_bytes"], 0)
        finally:
            os.unlink(tmp_path)

    def truncate_garbage_after_frames():
        blob = b"".join(make_frame() for _ in range(3)) + b"\x00\xffgarbage!"
        with tempfile.NamedTemporaryFile(suffix=".aac", delete=False) as tmp:
            tmp.write(blob)
            tmp_path = tmp.name
        try:
            kept, info = truncate_file(tmp_path)
            check("frames", info["frames"], 3)
            check("discarded", info["trailing_bytes"], len(blob) - kept)
            check("kept-frames", parse_adts(open(tmp_path, "rb").read())["frames"], 3)
        finally:
            os.unlink(tmp_path)

    def truncate_empty_is_invalid():
        with tempfile.NamedTemporaryFile(suffix=".aac", delete=False) as tmp:
            tmp_path = tmp.name
        try:
            try:
                truncate_file(tmp_path)
            except AdtsError:
                check("untouched", os.path.getsize(tmp_path), 0)
                return
            raise AssertionError("empty file truncated")
        finally:
            os.unlink(tmp_path)

    def truncate_concatenation_plays_whole():
        first = b"".join(make_frame() for _ in range(5))
        second = b"".join(make_frame() for _ in range(7))
        with tempfile.NamedTemporaryFile(suffix=".aac", delete=False) as tmp:
            tmp.write(first)
            tmp_path = tmp.name
        try:
            kept, first_info = truncate_file(tmp_path)
            check("first-frames", first_info["frames"], 5)
            with open(tmp_path, "ab") as handle:
                handle.write(second)
            joined = parse_adts(open(tmp_path, "rb").read())
            check("joined-frames", joined["frames"], 12)
            check("joined-trailing", joined["trailing_bytes"], 0)
            check("joined-duration", joined["duration_ms"],
                  int(12 * 1024 * 1000 / 48000 + 0.5))
            check("max-loss", max_loss_ms(joined["sample_rate"]), 21)
        finally:
            os.unlink(tmp_path)

    case("valid-frames", valid_frames)
    case("cut-last-frame", cut_last_frame)
    case("bad-syncword", bad_syncword)
    case("non-lc-profile", non_lc_profile)
    case("inconsistent-rate", inconsistent_rate)
    case("frame-overrun-is-trailing", frame_overrun_is_trailing)
    case("crc-header-parses", crc_header_parses)
    case("empty-is-invalid", empty_is_invalid)
    case("truncate-whole-plus-cut", truncate_whole_plus_cut)
    case("truncate-garbage-after-frames", truncate_garbage_after_frames)
    case("truncate-empty-is-invalid", truncate_empty_is_invalid)
    case("truncate-concatenation-plays-whole", truncate_concatenation_plays_whole)

    if failures:
        for failure in failures:
            print("FAIL %s" % failure, file=sys.stderr)
        return 1
    print("self-test: 12 cases passed")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description="Inspect an AAC-LC ADTS file.")
    parser.add_argument("path", nargs="?", help="path to the .aac file")
    parser.add_argument("--self-test", action="store_true",
                        help="run the built-in synthetic checks")
    parser.add_argument("--truncate", action="store_true",
                        help="cut the file at the last complete frame, in place")
    args = parser.parse_args(argv)
    if args.self_test:
        return self_test()
    if not args.path:
        parser.error("the following arguments are required: path")
    if args.truncate:
        try:
            kept, info = truncate_file(args.path)
        except AdtsError as exc:
            print("error: invalid ADTS: %s" % exc, file=sys.stderr)
            return 2
        except OSError as exc:
            print("error: %s" % exc, file=sys.stderr)
            return 1
        print("frames: %d" % info["frames"])
        print("duration_ms: %d" % info["duration_ms"])
        print("discarded_bytes: %d" % info["trailing_bytes"])
        print("kept_bytes: %d" % kept)
        print("max_loss_ms: %d" % max_loss_ms(info["sample_rate"] if info["frames"] else 48000))
        return 0
    try:
        with open(args.path, "rb") as handle:
            info = parse_adts(handle.read())
    except FileNotFoundError:
        print("error: file not found: %s" % args.path, file=sys.stderr)
        return 1
    except AdtsError as exc:
        print("error: invalid ADTS: %s" % exc, file=sys.stderr)
        return 2
    except OSError as exc:
        print("error: %s" % exc, file=sys.stderr)
        return 1
    print("frames: %d" % info["frames"])
    print("profile: %s" % info["profile"])
    print("sample_rate: %d" % info["sample_rate"])
    print("channels: %d" % info["channels"])
    print("duration_ms: %d" % info["duration_ms"])
    print("trailing_bytes: %d" % info["trailing_bytes"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
