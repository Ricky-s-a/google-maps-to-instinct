#!/usr/bin/env python3
"""Stdlib-only X11 screenshot capture and image comparison (issue #43).

The Connect IQ simulator runs on a local Xvfb display in the headless
test setup.  This module speaks just enough of the X11 protocol over
the local Unix socket to grab the root window with GetImage, so no
Pillow/ImageMagick/scrot installation is needed on the PC (and none
is needed in CI, where only the pure image functions are unit
tested).  It assumes a local, unauthenticated Xvfb display, which is
what ``run_simulator_ui_tests.py`` starts; it is not a general X11
client and must not be pointed at a display holding real user data.

Images are represented as ``(width, height, rgb_bytes)`` with three
bytes per pixel.  PNG writing/reading uses only zlib/struct and
supports the 8-bit RGB PNGs this module writes.
"""

import hashlib
import socket
import struct
import zlib

# A pixel counts as "changed" between two captures when any channel
# moves by more than this, so anti-aliasing jitter does not count.
CHANNEL_TOLERANCE = 24
# A pixel counts as background (Xvfb root) when every channel is
# below this; the simulator window and watch screen are far brighter.
BACKGROUND_MAX = 16


def _recv_exactly(sock, count):
    chunks = []
    remaining = count
    while remaining > 0:
        chunk = sock.recv(remaining)
        if not chunk:
            raise EOFError("X11 connection closed early")
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


def capture_root(display):
    """Return (width, height, rgb_bytes) for an X display like ':101'."""
    number = display.split(":")[-1].split(".")[0]
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(15)
    sock.connect("/tmp/.X11-unix/X" + number)
    try:
        # Setup request: little-endian, protocol 11.0, no auth.
        sock.sendall(struct.pack("<BBHHHHH", ord("l"), 0, 11, 0, 0, 0, 0))
        head = _recv_exactly(sock, 8)
        if head[0] != 1:
            raise RuntimeError("X11 setup refused: %r" % (head,))
        body = _recv_exactly(sock, struct.unpack("<H", head[6:8])[0] * 4)
        vendor_len = struct.unpack("<H", body[16:18])[0]
        num_formats = body[21]
        offset = 32 + ((vendor_len + 3) & ~3)
        formats = {}
        for i in range(num_formats):
            depth, bpp = body[offset + i * 8], body[offset + i * 8 + 1]
            formats[depth] = bpp
        screen = offset + num_formats * 8
        root = struct.unpack("<I", body[screen:screen + 4])[0]
        width, height = struct.unpack("<HH", body[screen + 20:screen + 24])
        root_depth = body[screen + 38]
        bpp = formats[root_depth]
        if bpp != 32:
            raise RuntimeError("expected 32bpp Xvfb, got %d" % bpp)
        # GetImage (opcode 73), format ZPixmap (2), all planes.
        sock.sendall(struct.pack("<BBHIhhHHI", 73, 2, 5, root, 0, 0,
                                 width, height, 0xFFFFFFFF))
        reply = _recv_exactly(sock, 32)
        if reply[0] != 1:
            raise RuntimeError("GetImage failed: %r" % (reply[:8],))
        data = _recv_exactly(sock, struct.unpack("<I", reply[4:8])[0] * 4)
    finally:
        sock.close()
    stride = len(data) // height
    rgb = bytearray(width * height * 3)
    # Xvfb ZPixmap is BGRX per pixel; convert rows, honouring stride.
    for y in range(height):
        row = data[y * stride:y * stride + width * 4]
        out = y * width * 3
        rgb[out:out + width * 3:3] = row[2::4]
        rgb[out + 1:out + width * 3:3] = row[1::4]
        rgb[out + 2:out + width * 3:3] = row[0::4]
    return width, height, bytes(rgb)


def content_bbox(width, height, rgb):
    """Bounding box of non-background pixels, or None when blank."""
    min_y = max_y = None
    for y in range(height):
        row = rgb[y * width * 3:(y + 1) * width * 3]
        if row and max(row) > BACKGROUND_MAX:
            if min_y is None:
                min_y = y
            max_y = y
    if min_y is None:
        return None
    min_x = max_x = None
    for x in range(width):
        column = rgb[x * 3::width * 3]
        if column and max(column) > BACKGROUND_MAX:
            if min_x is None:
                min_x = x
            max_x = x
    return (min_x, min_y, max_x + 1, max_y + 1)


def crop(width, height, rgb, box):
    x0, y0, x1, y1 = box
    out_w, out_h = x1 - x0, y1 - y0
    out = bytearray(out_w * out_h * 3)
    for y in range(out_h):
        src = ((y0 + y) * width + x0) * 3
        out[y * out_w * 3:(y + 1) * out_w * 3] = rgb[src:src + out_w * 3]
    return out_w, out_h, bytes(out)


def image_stats(width, height, rgb):
    """Non-blank evidence: size, colour spread, region hashes.

    The 4x4 region hashes let a report show *where* a screen changed
    without committing reference screenshots to git or demanding a
    brittle whole-image exact match (elapsed timers, GPS jitter and
    simulator chrome all move a few pixels between runs).
    """
    total = width * height
    colours = set()
    bright = 0
    dark = 0
    # Sample every pixel for brightness, every 7th for colour count
    # (bounded work on a 1024x768 frame in pure Python).
    for i in range(0, len(rgb), 3):
        if max(rgb[i], rgb[i + 1], rgb[i + 2]) > BACKGROUND_MAX:
            bright += 1
        if max(rgb[i], rgb[i + 1], rgb[i + 2]) < 64:
            dark += 1
    for i in range(0, len(rgb), 21):
        colours.add(rgb[i:i + 3])
    regions = []
    for gy in range(4):
        for gx in range(4):
            x0, x1 = gx * width // 4, (gx + 1) * width // 4
            y0, y1 = gy * height // 4, (gy + 1) * height // 4
            digest = hashlib.sha256()
            for y in range(y0, y1):
                start = (y * width + x0) * 3
                digest.update(rgb[start:start + (x1 - x0) * 3])
            regions.append(digest.hexdigest()[:12])
    return {
        "width": width,
        "height": height,
        "non_background_fraction": round(bright / total, 6) if total else 0.0,
        # A running watch app paints a dark bezel and black route
        # lines; a simulator window with no app pushed is uniform
        # grey with only menu text dark.  The driver uses this to
        # tell "app visible" from "window exists".
        "dark_fraction": round(dark / total, 6) if total else 0.0,
        "sampled_unique_colours": len(colours),
        "sha256": hashlib.sha256(rgb).hexdigest()[:16],
        "region_hashes_4x4": regions,
    }


def compare(width_a, height_a, rgb_a, width_b, height_b, rgb_b):
    """Pixel-difference summary between two same-size captures."""
    if (width_a, height_a) != (width_b, height_b):
        return {"same_size": False, "changed_fraction": 1.0,
                "changed_pixels": None, "mean_abs_diff": None,
                "changed_regions_4x4": 16}
    changed = 0
    abs_sum = 0
    changed_regions = set()
    for pixel in range(width_a * height_a):
        i = pixel * 3
        d0 = abs(rgb_a[i] - rgb_b[i])
        d1 = abs(rgb_a[i + 1] - rgb_b[i + 1])
        d2 = abs(rgb_a[i + 2] - rgb_b[i + 2])
        abs_sum += d0 + d1 + d2
        if max(d0, d1, d2) > CHANNEL_TOLERANCE:
            changed += 1
            x = pixel % width_a
            y = pixel // width_a
            changed_regions.add((min(3, y * 4 // height_a),
                                 min(3, x * 4 // width_a)))
    total = width_a * height_a
    return {
        "same_size": True,
        "changed_fraction": round(changed / total, 6) if total else 0.0,
        "changed_pixels": changed,
        "mean_abs_diff": round(abs_sum / (total * 3), 4) if total else 0.0,
        "changed_regions_4x4": len(changed_regions),
    }


def write_png(path, width, height, rgb):
    def chunk(tag, payload):
        return (struct.pack(">I", len(payload)) + tag + payload
                + struct.pack(">I", zlib.crc32(tag + payload) & 0xFFFFFFFF))

    raw = bytearray()
    for y in range(height):
        raw.append(0)
        raw += rgb[y * width * 3:(y + 1) * width * 3]
    png = (b"\x89PNG\r\n\x1a\n"
           + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height,
                                        8, 2, 0, 0, 0))
           + chunk(b"IDAT", zlib.compress(bytes(raw), 6))
           + chunk(b"IEND", b""))
    with open(path, "wb") as handle:
        handle.write(png)


def read_png(path):
    """Read back an 8-bit RGB PNG (the kind write_png produces)."""
    with open(path, "rb") as handle:
        data = handle.read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG: %s" % path)
    pos = 8
    width = height = None
    idat = bytearray()
    while pos < len(data):
        length = struct.unpack(">I", data[pos:pos + 4])[0]
        tag = data[pos + 4:pos + 8]
        payload = data[pos + 8:pos + 8 + length]
        if tag == b"IHDR":
            width, height, depth, colour = struct.unpack(
                ">IIBB", payload[:10])
            if depth != 8 or colour != 2:
                raise ValueError("unsupported PNG depth/colour")
        elif tag == b"IDAT":
            idat += payload
        pos += 12 + length
    raw = zlib.decompress(bytes(idat))
    stride = width * 3
    rgb = bytearray(width * height * 3)
    prev = bytearray(stride)
    for y in range(height):
        start = y * (stride + 1)
        filter_type = raw[start]
        line = bytearray(raw[start + 1:start + 1 + stride])
        if filter_type == 1:
            for i in range(3, stride):
                line[i] = (line[i] + line[i - 3]) & 0xFF
        elif filter_type == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif filter_type == 3:
            for i in range(stride):
                left = line[i - 3] if i >= 3 else 0
                line[i] = (line[i] + (left + prev[i]) // 2) & 0xFF
        elif filter_type == 4:
            for i in range(stride):
                a = line[i - 3] if i >= 3 else 0
                b = prev[i]
                c = prev[i - 3] if i >= 3 else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                predictor = a if (pa <= pb and pa <= pc) else (
                    b if pb <= pc else c)
                line[i] = (line[i] + predictor) & 0xFF
        elif filter_type != 0:
            raise ValueError("unsupported PNG filter %d" % filter_type)
        rgb[y * stride:(y + 1) * stride] = line
        prev = line
    return width, height, bytes(rgb)
