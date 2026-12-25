"""Build data/dmr-sk/ from ZBGIS DMR 3.5 (terrain model of Slovakia, 10 m).

DMR 3.5 (ÚGKK SR, CC BY 4.0) is a 10 m height grid of Slovakia in S-JTSK. The airborne laser
scanning DTM 5.0 (1 m) is one 156 GB file in a zip file, which cannot be read in parts, so
the project uses DMR 3.5: its 10 m cells are about the size of the 12 m grid of the relief.

The script downloads dmr3_5-10.zip (2.4 GB) into data/zbgis/ and unpacks the GeoTIFF. Then
it writes chunks of the project grid (same format as fetch_dmr5g.py). Files that exist are
skipped.
"""

import argparse
import subprocess
import sys
import time
import zipfile
from pathlib import Path

import numpy as np
import rasterio
from rasterio.transform import from_bounds
from rasterio.warp import Resampling, reproject

from build_relief import read_poly
from dem_sources import DMR_CHUNK, WORLD, dmr_path, pixel_size
from fetch_dmr5g import chunks_in_area, write_chunk

URL = "https://opendata.skgeodesy.sk/static/DMR3_5/dmr3_5-10.zip"


def log(message):
    print(f"[zbgis] {message}", flush=True)


def ensure_tif(folder):
    """Path of the unpacked GeoTIFF; downloads and unpacks it when needed."""
    folder.mkdir(parents=True, exist_ok=True)
    tif = folder / "dmr3_5_10.tif"
    if tif.exists():
        return tif
    archive = folder / "dmr3_5-10.zip"
    log(f"downloading {URL}")
    subprocess.run(
        ["curl", "-fSL", "--retry", "3", "-C", "-", "-o", str(archive), URL], check=True
    )
    log("unpacking")
    with zipfile.ZipFile(archive) as z:
        for name in ("dmr3_5_10.tif", "dmr3_5_10.tfw"):
            z.extract(name, folder)
    return tif


def chunk_heights(src, cx, cy):
    """Heights of one chunk (float32, NaN = no data), averaged from the 10 m grid."""
    size = DMR_CHUNK * pixel_size()
    x0, y1 = -WORLD + cx * size, WORLD - cy * size
    heights = np.full((DMR_CHUNK, DMR_CHUNK), np.nan, dtype=np.float32)
    reproject(
        source=rasterio.band(src, 1),
        destination=heights,
        dst_transform=from_bounds(x0, y1 - size, x0 + size, y1, DMR_CHUNK, DMR_CHUNK),
        dst_crs="EPSG:3857",
        dst_nodata=np.nan,
        init_dest_nodata=True,
        resampling=Resampling.average,
    )
    heights[heights < -1000] = np.nan
    return heights


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--poly", required=True, help="area polygon (.poly)")
    parser.add_argument("--data-dir", default="data")
    parser.add_argument("--force", action="store_true", help="build all again")
    args = parser.parse_args()

    data = Path(args.data_dir)
    folder = data / "dmr-sk"
    folder.mkdir(parents=True, exist_ok=True)
    tif = ensure_tif(data / "zbgis")
    chunks = chunks_in_area(read_poly(Path(args.poly)))
    todo = [c for c in chunks if args.force or not dmr_path(folder, *c).exists()]
    log(f"{len(chunks)} chunks touch the area, {len(todo)} to build")
    started = time.time()
    counts = {"ok": 0, "empty": 0}
    with rasterio.open(tif) as src:
        log(f"{src.crs}, {src.res}, nodata {src.nodata}, {src.dtypes[0]}")
        for i, (cx, cy) in enumerate(todo, 1):
            result = write_chunk(
                dmr_path(folder, cx, cy),
                cx,
                cy,
                chunk_heights(src, cx, cy),
                "ZBGIS DMR 3.5",
            )
            counts[result] += 1
            if i % 20 == 0:
                left = (time.time() - started) / i * (len(todo) - i)
                log(f"{i}/{len(todo)} done, about {left / 60:.0f} min left")
    log(
        f"done in {(time.time() - started) / 60:.0f} min: {counts['ok']} with data, "
        f"{counts['empty']} without data"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
