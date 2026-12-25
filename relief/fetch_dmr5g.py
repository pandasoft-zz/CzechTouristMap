"""Download ČÚZK DMR 5G into data/dmr5g/: heights for the relief and the contours.

DMR 5G is the terrain model of Czechia from airborne laser scanning (ČÚZK, CC BY 4.0).
The ČÚZK image service resamples it to the height grid of this project (Web Mercator,
zoom 13, about 12 m; see dem_sources.py). One file has DMR_CHUNK x DMR_CHUNK pixels
(4 x 4 tiles).

Each chunk is requested at OVERSAMPLE times the grid resolution (2048 px, about 6 m) and
averaged down. At the grid resolution the service reads a coarser level of its image
pyramid: small landforms (castle walls, quarry benches) come out blurred. The service
refuses images much larger than 2048 px.

Only chunks that touch the area polygon are downloaded. Files are int16 decimetres
(DEFLATE); pixels outside Czechia are no data. Files that exist are skipped, so an
interrupted download goes on where it stopped. Use --force to download again.
"""

import argparse
import http.client
import sys
import time
import urllib.parse
import urllib.request
import warnings
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import rasterio
from rasterio.features import rasterize
from rasterio.transform import from_origin

from build_relief import read_poly
from dem_sources import (
    DMR_CHUNK,
    DMR_NODATA,
    DMR_SCALE,
    WORLD,
    dmr_path,
    lonlat_to_merc,
    pixel_size,
    window_transform,
)

SERVICE = "https://ags.cuzk.gov.cz/arcgis2/rest/services/dmr5g/ImageServer/exportImage"
OVERSAMPLE = 2


def log(message):
    print(f"[dmr5g] {message}", flush=True)


def chunks_in_area(rings):
    """(cx, cy) of every chunk that touches the area polygon."""
    size = DMR_CHUNK * pixel_size()
    merc = [np.column_stack(lonlat_to_merc(*np.array(r).T)) for r in rings]
    xs = np.concatenate([r[:, 0] for r in merc])
    ys = np.concatenate([r[:, 1] for r in merc])
    cx0, cx1 = int((xs.min() + WORLD) // size), int((xs.max() + WORLD) // size)
    cy0, cy1 = int((WORLD - ys.max()) // size), int((WORLD - ys.min()) // size)
    mask = rasterize(
        [{"type": "Polygon", "coordinates": [r.tolist()]} for r in merc],
        out_shape=(cy1 - cy0 + 1, cx1 - cx0 + 1),
        transform=from_origin(-WORLD + cx0 * size, WORLD - cy0 * size, size, size),
        all_touched=True,
        dtype=np.uint8,
    )
    return [(cx0 + int(x), cy0 + int(y)) for y, x in zip(*np.nonzero(mask))]


def downsample(heights, factor):
    """Average factor x factor cells; NaN only where all of them are NaN."""
    n = heights.shape[0] // factor
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", RuntimeWarning)  # "Mean of empty slice"
        return np.nanmean(heights.reshape(n, factor, n, factor), axis=(1, 3))


def request(cx, cy, attempts=5):
    """Heights of one chunk from the service (float32, NaN = no data)."""
    size = DMR_CHUNK * pixel_size()
    px = DMR_CHUNK * OVERSAMPLE
    x0, y1 = -WORLD + cx * size, WORLD - cy * size
    query = urllib.parse.urlencode(
        {
            "bbox": f"{x0},{y1 - size},{x0 + size},{y1}",
            "bboxSR": 3857,
            "imageSR": 3857,
            "size": f"{px},{px}",
            "format": "tiff",
            "pixelType": "F32",
            "interpolation": "RSP_BilinearInterpolation",
            "noData": -9999,
            "f": "image",
        }
    )
    req = urllib.request.Request(
        f"{SERVICE}?{query}", headers={"User-Agent": "czech-tourist-map relief build"}
    )
    for attempt in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(req, timeout=300) as resp:
                data = resp.read()
            # Errors come as JSON with status 200.
            if data[:4] not in (b"II*\x00", b"MM\x00*"):
                raise ValueError(f"not a TIFF: {data[:200]!r}")
            with rasterio.MemoryFile(data) as mem, mem.open() as src:
                heights = src.read(1).astype(np.float32)
            if heights.shape != (px, px):
                raise ValueError(f"unexpected image size {heights.shape}")
            heights[~np.isfinite(heights) | (heights < -1000)] = np.nan
            return downsample(heights, OVERSAMPLE)
        # HTTPException: the connection closed in the middle of the image.
        except (http.client.HTTPException, OSError, ValueError) as err:
            if attempt == attempts:
                raise
            log(f"chunk {cx}_{cy} failed ({err}), retry {attempt}/{attempts - 1}")
            time.sleep(10 * attempt)


def write_chunk(path, cx, cy, heights, label):
    """Write the heights (float32, NaN = no data) of a chunk. Returns 'ok' or 'empty'."""
    valid = ~np.isnan(heights)
    values = np.where(valid, np.round(heights / DMR_SCALE), DMR_NODATA).astype(np.int16)
    tmp = path.with_suffix(".part")
    with rasterio.open(
        tmp,
        "w",
        driver="GTiff",
        width=DMR_CHUNK,
        height=DMR_CHUNK,
        count=1,
        dtype="int16",
        crs="EPSG:3857",
        transform=window_transform(cx * DMR_CHUNK, cy * DMR_CHUNK),
        nodata=DMR_NODATA,
        compress="deflate",
        predictor=2,
        tiled=True,
        blockxsize=256,
        blockysize=256,
    ) as dst:
        dst.write(values, 1)
        dst.scales = (DMR_SCALE,)
        dst.update_tags(source=label, unit="decimetre")
    tmp.replace(path)
    return "ok" if valid.any() else "empty"


def fetch(job):
    """Download one chunk. Returns 'skip', 'empty' (only no data) or 'ok'."""
    folder, cx, cy, force = job
    path = dmr_path(folder, cx, cy)
    if path.exists() and not force:
        return "skip"
    return write_chunk(path, cx, cy, request(cx, cy), "ČÚZK DMR 5G")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--poly", required=True, help="area polygon (.poly), e.g. data/poly/cz.poly"
    )
    parser.add_argument("--data-dir", default="data")
    parser.add_argument(
        "--workers", type=int, default=2, help="parallel requests to the service"
    )
    parser.add_argument("--force", action="store_true", help="download all again")
    args = parser.parse_args()

    folder = Path(args.data_dir) / "dmr5g"
    folder.mkdir(parents=True, exist_ok=True)
    chunks = chunks_in_area(read_poly(Path(args.poly)))
    todo = sum(
        1 for cx, cy in chunks if args.force or not dmr_path(folder, cx, cy).exists()
    )
    log(f"{len(chunks)} chunks touch the area, {todo} to download")

    started = time.time()
    counts = {"ok": 0, "empty": 0, "skip": 0}
    jobs = [(folder, cx, cy, args.force) for cx, cy in chunks]
    with ThreadPoolExecutor(args.workers) as pool:
        for i, result in enumerate(pool.map(fetch, jobs), 1):
            counts[result] += 1
            done = counts["ok"] + counts["empty"]
            if result != "skip" and done % 20 == 0:
                left = (time.time() - started) / done * (todo - done)
                log(f"{done}/{todo} downloaded, about {left / 60:.0f} min left")
    log(
        f"done in {(time.time() - started) / 60:.0f} min: {counts['ok']} with data, "
        f"{counts['empty']} without data, {counts['skip']} already there"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
