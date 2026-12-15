"""Deterministic SAF library and v2 backup for the dedicated history benchmark."""
import argparse
from hashlib import sha256
import io
import json
from pathlib import Path
import struct
from urllib.parse import quote
import zipfile
import zlib


def archive():
    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))

    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as z:
        for page in range(1, 9):
            png = (bytes.fromhex("89504e470d0a1a0a") +
                   chunk(b"IHDR", struct.pack(">IIBBBBB", 240, 320, 8, 2, 0, 0, 0)) +
                   chunk(b"IDAT", zlib.compress((b"\0" + bytes([page * 24, 140, 170]) * 240) * 320)) +
                   chunk(b"IEND", b""))
            z.writestr(zipfile.ZipInfo(f"{page}.png"), png)
    return out.getvalue()


def generate(out, folders, volumes):
    if folders < 1 or volumes < 2 or folders * volumes > 10_000:
        raise ValueError("Use 2–10,000 volumes across one or more folders")
    out.mkdir(parents=True, exist_ok=False)
    authority = "com.android.externalstorage.documents"
    root = "primary:Download/YeobaekHistory"
    tree = f"content://{authority}/tree/{quote(root, safe='')}/document/"
    payload = archive()
    digest = sha256(payload).hexdigest()
    books, positions, parents = [], [], {}
    for f in range(folders):
        title = f"Story{f:04}"
        directory = out / "Comics" / title
        directory.mkdir(parents=True)
        parent = f"{root}/Comics/{title}"
        for v in range(1, volumes + 1):
            name = f"{title} {v:04}권.cbz"
            (directory / name).write_bytes(payload)
            doc = f"{parent}/{name}"
            book = f"history-{f}-{v}"
            parents[book] = f"{authority}:{parent}"
            books.append(dict(id=book, sourceKey=f"{authority}:{doc}", uri=tree + quote(doc, safe=""),
                              name=name, folder=title, format="IMAGE_ARCHIVE", pageCount=8,
                              version=digest, openedAt=1700000000000 - len(books)))
            positions.append(dict(bookId=book, version=digest, pageKey="1.png", page=0,
                                  y=0.25, completed=v % 2 == 0))
    backup = dict(version=2, createdAt=1700000000000, library=dict(books=books, imagePositions=positions),
                  settings=dict(folders=parents), theme="SYSTEM")
    (out / "history.json").write_text(json.dumps(backup, ensure_ascii=False), encoding="utf-8")
    print(f"{len(books)} volumes in {folders} folders. Archive SHA-256 {digest}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", type=Path, default=Path(".tools/fixtures/YeobaekHistory"))
    parser.add_argument("--folders", type=int, default=100)
    parser.add_argument("--volumes", type=int, default=10)
    args = parser.parse_args()
    generate(args.output, args.folders, args.volumes)
