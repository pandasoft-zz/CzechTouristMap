"""Build data/dmr-at/ from the BEV airborne laser scanning terrain model of Austria.

BEV ALS DTM (Bundesamt für Eich- und Vermessungswesen, CC BY 4.0) is a 1 m height grid in
50 km tiles (EPSG:3035, Cloud Optimized GeoTIFF with overviews). The files are read with
HTTP range requests: only the overview level that fits the project grid is downloaded.

The chunks have the format of fetch_dmr5g.py (same grid, int16 decimetres). Each chunk is
read at OVERSAMPLE times the grid resolution and averaged down. Files that exist are
skipped, so an interrupted run goes on where it stopped.
"""

import argparse
import math
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import rasterio
from rasterio.env import Env
from rasterio.transform import from_bounds
from rasterio.warp import Resampling, reproject, transform_bounds
from rasterio.windows import from_bounds as window_from_bounds

from build_relief import read_poly
from dem_sources import DMR_CHUNK, WORLD, dmr_path, pixel_size
from fetch_dmr5g import OVERSAMPLE, chunks_in_area, downsample, write_chunk

BASE_URL = "https://data.bev.gv.at/download/ALS/DTM/{date}/ALS_DTM_CRS3035RES50000mN{n}E{e}.tif"
DATE = "20250915"  # reference date of the nationwide mosaic
TILE_SIZE = 50_000  # m
NODATA = -9999.0


def log(message):
    print(f"[bev] {message}", flush=True)


def tile_url(e, n):
    return BASE_URL.format(date=DATE, e=e, n=n)


def tile_exists(url, cache={}):
    if url not in cache:
        req = urllib.request.Request(url, method="HEAD")
        try:
            with urllib.request.urlopen(req, timeout=60):
                cache[url] = True
        except urllib.error.HTTPError as err:
            if err.code not in (403, 404):
                raise
            cache[url] = False
    return cache[url]


def chunk_heights(cx, cy):
    """Heights of one chunk (float32, NaN = no data) at OVERSAMPLE x the grid."""
    size = DMR_CHUNK * pixel_size()
    px = DMR_CHUNK * OVERSAMPLE
    x0, y1 = -WORLD + cx * size, WORLD - cy * size
    dst_transform = from_bounds(x0, y1 - size, x0 + size, y1, px, px)
    heights = np.full((px, px), np.nan, dtype=np.float32)
    # The chunk in EPSG:3035 (with a margin for the reprojection).
    w, s, e, n = transform_bounds(
        "EPSG:3857", "EPSG:3035", x0, y1 - size, x0 + size, y1
    )
    w, s, e, n = w - 200, s - 200, e + 200, n + 200
    res = size / px * math.cos(math.radians(48))  # about the real size of a pixel
    for te in range(
        int(w // TILE_SIZE) * TILE_SIZE, int(e // TILE_SIZE) * TILE_SIZE + 1, TILE_SIZE
    ):
        for tn in range(
            int(s // TILE_SIZE) * TILE_SIZE,
            int(n // TILE_SIZE) * TILE_SIZE + 1,
            TILE_SIZE,
        ):
            url = tile_url(te, tn)
            if not tile_exists(url):
                continue
            with rasterio.open(f"/vsicurl/{url}") as src:
                left, bottom = max(w, src.bounds.left), max(s, src.bounds.bottom)
                right, top = min(e, src.bounds.right), min(n, src.bounds.top)
                if left >= right or bottom >= top:
                    continue
                window = (
                    window_from_bounds(left, bottom, right, top, src.transform)
                    .round_offsets()
                    .round_lengths()
                )
                out_shape = (
                    max(1, round((top - bottom) / res)),
                    max(1, round((right - left) / res)),
                )
                data = src.read(
                    1, window=window, out_shape=out_shape, resampling=Resampling.average
                )
                src_transform = from_bounds(
                    left, bottom, right, top, out_shape[1], out_shape[0]
                )
            data = data.astype(np.float32)
            data[data <= -1000] = np.nan
            reproject(
                source=data,
                destination=heights,
                src_transform=src_transform,
                src_crs="EPSG:3035",
                dst_transform=dst_transform,
                dst_crs="EPSG:3857",
                src_nodata=np.nan,
                dst_nodata=np.nan,
                init_dest_nodata=False,
                resampling=Resampling.bilinear,
            )
    return downsample(heights, OVERSAMPLE)


def fetch(job):
    folder, cx, cy, force, attempts = job
    path = dmr_path(folder, cx, cy)
    if path.exists() and not force:
        return "skip"
    for attempt in range(1, attempts + 1):
        try:
            with Env(
                GDAL_DISABLE_READDIR_ON_OPEN="EMPTY_DIR",
                CPL_VSIL_CURL_ALLOWED_EXTENSIONS=".tif",
                GDAL_HTTP_MAX_RETRY="5",
                GDAL_HTTP_RETRY_DELAY="5",
                CPL_VSIL_CURL_CACHE_SIZE="200000000",
            ):
                return write_chunk(path, cx, cy, chunk_heights(cx, cy), "BEV ALS DTM")
        except (urllib.error.URLError, OSError, rasterio.errors.RasterioError) as err:
            if attempt == attempts:
                raise
            log(f"chunk {cx}_{cy} failed ({err}), retry {attempt}/{attempts - 1}")
            time.sleep(10 * attempt)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--poly", required=True, help="area polygon (.poly)")
    parser.add_argument("--data-dir", default="data")
    parser.add_argument("--workers", type=int, default=3)
    parser.add_argument("--force", action="store_true", help="build all again")
    args = parser.parse_args()

    folder = Path(args.data_dir) / "dmr-at"
    folder.mkdir(parents=True, exist_ok=True)
    chunks = chunks_in_area(read_poly(Path(args.poly)))
    todo = sum(
        1 for cx, cy in chunks if args.force or not dmr_path(folder, cx, cy).exists()
    )
    log(f"{len(chunks)} chunks touch the area, {todo} to build")
    started = time.time()
    counts = {"ok": 0, "empty": 0, "skip": 0}
    jobs = [(folder, cx, cy, args.force, 5) for cx, cy in chunks]
    with ThreadPoolExecutor(args.workers) as pool:
        for result in pool.map(fetch, jobs):
            counts[result] += 1
            done = counts["ok"] + counts["empty"]
            if result != "skip" and done % 10 == 0:
                left = (time.time() - started) / done * (todo - done)
                log(f"{done}/{todo} done, about {left / 60:.0f} min left")
    log(
        f"done in {(time.time() - started) / 60:.0f} min: {counts['ok']} with data, "
        f"{counts['empty']} without data, {counts['skip']} already there"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
