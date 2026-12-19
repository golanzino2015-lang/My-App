"""Draws MyBrain.ico (a small network of nodes on a dark rounded square). Needs only numpy."""
import struct, sys, zlib
import numpy as np

NODES = [(0.30, 0.34), (0.50, 0.24), (0.70, 0.34), (0.26, 0.58), (0.50, 0.50),
         (0.74, 0.58), (0.38, 0.76), (0.62, 0.76)]
EDGES = [(0, 1), (1, 2), (0, 3), (0, 4), (1, 4), (2, 4), (2, 5), (3, 4), (4, 5),
         (3, 6), (4, 6), (4, 7), (5, 7), (6, 7)]


def draw(size: int) -> np.ndarray:
    ss = 4
    n = size * ss
    y, x = (np.mgrid[0:n, 0:n] + 0.5) / n
    rgba = np.zeros((n, n, 4))
    # rounded square
    r = 0.2
    dx = np.maximum(np.abs(x - 0.5) - (0.5 - r), 0)
    dy = np.maximum(np.abs(y - 0.5) - (0.5 - r), 0)
    inside = (dx ** 2 + dy ** 2) <= r ** 2
    top, bottom = np.array([79, 70, 229]), np.array([30, 27, 75])
    grad = top[None, None] * (1 - y[..., None]) + bottom[None, None] * y[..., None]
    rgba[..., :3] = grad
    rgba[..., 3] = inside * 255
    line_w = max(0.028, 1.2 / size)
    for a, b in EDGES:
        (x1, y1), (x2, y2) = NODES[a], NODES[b]
        vx, vy = x2 - x1, y2 - y1
        t = np.clip(((x - x1) * vx + (y - y1) * vy) / (vx * vx + vy * vy), 0, 1)
        d = np.hypot(x - (x1 + t * vx), y - (y1 + t * vy))
        on = (d < line_w / 2) & inside
        rgba[on, :3] = rgba[on, :3] * 0.3 + np.array([165, 243, 252]) * 0.7
    node_r = max(0.065, 1.6 / size)
    for cx, cy in NODES:
        on = (np.hypot(x - cx, y - cy) < node_r) & inside
        rgba[on, :3] = [255, 255, 255]
    small = rgba.reshape(size, ss, size, ss, 4).mean(axis=(1, 3))
    return np.clip(np.round(small), 0, 255).astype(np.uint8)


def png(img: np.ndarray) -> bytes:
    h, w, _ = img.shape
    raw = b"".join(b"\x00" + img[i].tobytes() for i in range(h))
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))


def main(out: str) -> None:
    sizes = [16, 24, 32, 48, 64, 128, 256]
    images = [png(draw(s)) for s in sizes]
    head = struct.pack("<HHH", 0, 1, len(sizes))
    offset = 6 + 16 * len(sizes)
    entries = b""
    for s, data in zip(sizes, images):
        entries += struct.pack("<BBBBHHII", s % 256, s % 256, 0, 0, 1, 32, len(data), offset)
        offset += len(data)
    with open(out, "wb") as f:
        f.write(head + entries + b"".join(images))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "MyBrain.ico")
