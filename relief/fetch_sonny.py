"""Download Sonny's LiDAR DTM of Europe (1", CC BY 4.0) into data/sonny/europe/.

Source: the public Google Drive folder linked from https://sonny.4lima.de. The folder
has one zip file per 1 x 1 degree tile. The script reads the file list from the web view
of the folder, so it needs no Google account and no API key.

Only the tiles in --bbox are downloaded: all countries of the map and the planned ones,
with the area of their zoom 6 tiles. Files that are already there are kept.
"""

import argparse
import http.client
import re
import sys
import time
import urllib.request
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

FOLDER = (
    "0BxphPoRgwhnoWkRoTFhMbTM3RDA"  # "Europe 1" v2", https://bit.ly/dtm-europe-1s-v2
)
FOLDER_KEY = "0-wRe5bWl96pwvQ9tAfI9cQg"
LIST_URL = (
    f"https://drive.google.com/embeddedfolderview?id={FOLDER}&resourcekey={FOLDER_KEY}"
)
FILE_URL = "https://drive.usercontent.google.com/download?export=download&confirm=t"
ENTRY = re.compile(
    r'file/d/([\w-]+)/view[^"]*?(?:resourcekey=([\w-]+))?"'
    r'.*?flip-entry-title">([^<]+)<'
)
TILE = re.compile(r"^N(\d{2})E(\d{3})\.zip$")
RETRIES = 5


def log(msg):
    print(f"[sonny] {msg}", flush=True)


def get(url):
    for attempt in range(1, RETRIES + 1):
        try:
            with urllib.request.urlopen(url, timeout=120) as response:
                return response.read()
        except (http.client.HTTPException, OSError) as err:
            if attempt == RETRIES:
                raise
            log(f"{err}, retry {attempt}")
            time.sleep(5 * 2**attempt)


def list_tiles(bbox):
    """{name: url} of the tiles in (west, south, east, north), whole degrees."""
    west, south, east, north = bbox
    tiles = {}
    for file_id, key, name in ENTRY.findall(get(LIST_URL).decode("utf-8")):
        m = TILE.match(name)
        if m and south <= int(m[1]) < north and west <= int(m[2]) < east:
            url = f"{FILE_URL}&id={file_id}"
            tiles[name] = f"{url}&resourcekey={key}" if key else url
    return tiles


def fetch(url, path):
    """Download one tile. Google sends a web page instead of the file when it refuses."""
    tmp = path.with_suffix(".part")
    for attempt in range(1, RETRIES + 1):
        tmp.write_bytes(get(url))
        if zipfile.is_zipfile(tmp):
            with zipfile.ZipFile(tmp) as z:
                if z.testzip() is None:
                    break
        log(f"{path.name}: not a valid zip file, attempt {attempt}")
        time.sleep(5 * 2**attempt)
    else:
        tmp.unlink()
        raise RuntimeError(f"{path.name}: download failed")
    tmp.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--output", default="data/sonny/europe")
    parser.add_argument(
        "--bbox",
        type=lambda s: [int(v) for v in s.split(",")],
        default=[5, 42, 25, 55],
        help="whole degrees: west,south,east,north",
    )
    parser.add_argument(
        "--min-tiles",
        type=int,
        default=200,
        help="fail when the folder lists fewer tiles (the page format changed)",
    )
    parser.add_argument("--workers", type=int, default=4)
    args = parser.parse_args()

    started = time.time()
    tiles = list_tiles(args.bbox)
    if len(tiles) < args.min_tiles:
        sys.exit(f"Only {len(tiles)} tiles in the Google Drive folder: {LIST_URL}")
    out = Path(args.output)
    out.mkdir(parents=True, exist_ok=True)
    todo = [
        (url, out / n) for n, url in sorted(tiles.items()) if not (out / n).exists()
    ]
    log(f"{len(tiles)} tiles in the area, {len(todo)} to download")
    with ThreadPoolExecutor(args.workers) as pool:
        for i, _ in enumerate(pool.map(lambda job: fetch(*job), todo), 1):
            if i % 20 == 0:
                log(f"{i}/{len(todo)}")
    size = sum((out / n).stat().st_size for n in tiles) / 1e6
    log(f"done: {len(tiles)} tiles, {size:.0f} MB in {time.time() - started:.0f} s")


if __name__ == "__main__":
    main()
