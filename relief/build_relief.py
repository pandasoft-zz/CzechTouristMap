"""Build relief.pmtiles: elevation tiles (Terrarium encoding) for MapLibre hillshading.

Source (--source):
- dmr5g: ČÚZK DMR 5G in data/dmr5g/ (fetch_dmr5g.py), the LiDAR terrain model of
  Czechia on a grid of about 12 m. Outside Czechia Sonny's DTM fills the tiles.
  Default when data/dmr5g/ has files. Max zoom 13.
- sonny: Sonny's LiDAR DTM of Europe, 1" HGT files in terrain/sonny/ (Git LFS) and
  data/sonny/ (https://sonny.4lima.de, CC BY 4.0). A terrain model without trees and
  buildings. Default when there is no DMR 5G. Max zoom 12.
- copernicus: Copernicus DEM GLO-30 (public AWS bucket, about 30 m), downloaded by
  this script. A surface model: forest edges and buildings show in the shading.
Copernicus also fills the margin where Sonny has no tiles.

Steps:
1. Find or download the DEM files for the area.
2. Keep the max zoom tiles near the area polygon (the OSM extract border).
3. Split the max zoom grid into blocks: one block is one tile at --block-zoom. Per
   block, in parallel: read the heights (dem_sources.read_heights), build the zooms
   down to the block zoom by 2 x 2 averaging, encode the tiles.
4. Build the zooms below the block zoom from the block results.
5. Write all tiles as lossless WebP (Terrarium RGB) into PMTiles.

Heights are rounded to --step metres. A coarse step makes tiles much smaller,
because the low bits of the height are noise for hillshading.
"""

import argparse
import io
import math
import os
import sys
import time
import urllib.request
import warnings
from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
from pathlib import Path

import numpy as np
from PIL import Image
from pmtiles.tile import Compression, TileType, tileid_to_zxy, zxy_to_tileid
from pmtiles.writer import Writer
from rasterio.features import rasterize
from rasterio.transform import from_origin
from scipy import ndimage

from dem_sources import (
    GRID_ZOOM,
    TILE_SIZE,
    WORLD,
    dmr_dir,
    find_sonny,
    lonlat_to_merc,
    read_heights,
    tile_key,
)

DEM_URL = (
    "https://copernicus-dem-30m.s3.eu-central-1.amazonaws.com/" "{name}/{name}.tif"
)

ATTRIBUTION = {
    "dmr5g": "© ČÚZK, © Sonny's LiDAR DTM",
    "sonny": "© Sonny's LiDAR DTM, © ČÚZK",
    "copernicus": "© Copernicus DEM GLO-30, ESA",
}


def log(message):
    print(f"[relief] {message}", flush=True)


def download(url, path, attempts=4):
    if path.exists():
        return True
    tmp = path.with_suffix(path.suffix + ".part")
    for attempt in range(1, attempts + 1):
        try:
            with (
                urllib.request.urlopen(url, timeout=120) as resp,
                open(tmp, "wb") as out,
            ):
                while chunk := resp.read(1 << 20):
                    out.write(chunk)
            break
        except urllib.error.HTTPError as err:
            if err.code in (403, 404):
                return False
            raise
        except (urllib.error.URLError, OSError) as err:
            # Connection resets and timeouts: wait and try again.
            if attempt == attempts:
                raise
            log(f"download failed ({err}), retry {attempt}/{attempts - 1}")
            time.sleep(5 * attempt)
    tmp.rename(path)
    return True


def download_dem(dem_dir, cells):
    """Copernicus files of (lat, lon) cells; downloads the missing ones."""
    dem_dir.mkdir(parents=True, exist_ok=True)

    def fetch(cell):
        lat, lon = cell
        ns = "N" if lat >= 0 else "S"
        ew = "E" if lon >= 0 else "W"
        name = f"Copernicus_DSM_COG_10_{ns}{abs(lat):02d}_00_{ew}{abs(lon):03d}_00_DEM"
        path = dem_dir / f"{name}.tif"
        if download(DEM_URL.format(name=name), path):
            return path
        log(f"missing DEM tile {name} (sea or no data)")
        return None

    with ThreadPoolExecutor(4) as pool:
        files = [path for path in pool.map(fetch, sorted(cells)) if path]
    log(f"{len(files)} DEM tiles ready in {dem_dir}")
    return files


def read_poly(path):
    """Read an Osmosis .poly file. Returns a list of rings (lon, lat)."""
    rings, ring = [], None
    for line in path.read_text().splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        if line == "END":
            if ring is not None:
                rings.append(ring)
                ring = None
            continue
        if ring is None:
            ring = []
            continue
        lon, lat = map(float, line.split()[:2])
        ring.append((lon, lat))
    return rings


def tile_range(bounds, zoom):
    """Tile x/y range covering (west, south, east, north) at zoom."""
    n = 2**zoom

    def tile(lon, lat):
        x = int((lon + 180) / 360 * n)
        lat_r = math.radians(lat)
        y = int((1 - math.asinh(math.tan(lat_r)) / math.pi) / 2 * n)
        return x, y

    west, south, east, north = bounds
    x0, y0 = tile(west, north)
    x1, y1 = tile(east, south)
    return x0, y0, x1, y1


def encode_terrarium(height, step):
    """Height array (metres) -> RGB uint8 array in Terrarium encoding."""
    h = np.round(height / step) * step + 32768.0
    r = np.floor(h / 256)
    g = np.floor(h - r * 256)
    b = np.floor((h - np.floor(h)) * 256)
    rgb = np.stack([r, g, b], axis=-1)
    return np.clip(rgb, 0, 255).astype(np.uint8)


def encode_tile(height, step, fmt):
    img = Image.fromarray(encode_terrarium(height, step), "RGB")
    buf = io.BytesIO()
    if fmt == "webp":
        # Effort 50 / method 4: about 50x faster than max effort, files ~15 % larger.
        img.save(buf, "WEBP", lossless=True, quality=50, method=4)
    else:
        img.save(buf, "PNG", optimize=True)
    return buf.getvalue()


def fill_nan(array):
    """Fill NaN cells with the nearest valid value."""
    mask = np.isnan(array)
    if not mask.any():
        return array
    if mask.all():
        return np.zeros_like(array)
    idx = ndimage.distance_transform_edt(
        mask, return_distances=False, return_indices=True
    )
    return array[tuple(idx)]


def halve(array):
    """2 x 2 average (NaN where all four cells are NaN)."""
    h, w = array.shape
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", RuntimeWarning)  # "Mean of empty slice"
        mean = np.nanmean(array.reshape(h // 2, 2, w // 2, 2), axis=(1, 3))
    return mean.astype(np.float32)


def tiles_of_level(level, keep, z, ox, oy, step, fmt):
    """Encode the kept tiles of one zoom level; (ox, oy) is the tile of level[0, 0]."""
    tiles = []
    for ty, tx in zip(*np.nonzero(keep)):
        tile = level[
            ty * TILE_SIZE : (ty + 1) * TILE_SIZE,
            tx * TILE_SIZE : (tx + 1) * TILE_SIZE,
        ]
        tile_id = zxy_to_tileid(z, int(ox + tx), int(oy + ty))
        tiles.append((tile_id, encode_tile(tile, step, fmt)))
    return tiles


def build_block(job):
    """Tiles of one block from max zoom down to the block zoom.

    Returns (block x, block y, [(tile_id, data)], heights at the block zoom).
    """
    bx, by, keep, base, dmr, maxz, bz, step, fmt = job
    n = 2 ** (maxz - bz)  # max zoom tiles per block side
    size = n * TILE_SIZE
    level = read_heights(bx * size, by * size, size, size, base, dmr, zoom=maxz)
    level = fill_nan(level)
    tiles = []
    for z in range(maxz, bz - 1, -1):
        if z < maxz:
            level = halve(level)
            kh, kw = keep.shape
            keep = keep.reshape(kh // 2, 2, kw // 2, 2).any(axis=(1, 3))
        scale = 2 ** (z - bz)
        tiles += tiles_of_level(level, keep, z, bx * scale, by * scale, step, fmt)
    return bx, by, tiles, level


def coarse_block(job):
    """Heights of a block without tiles of its own, for the zooms below the block zoom.

    Read at 4 times the resolution of the block zoom and averaged down.
    """
    bx, by, base, bz = job
    size = TILE_SIZE * 4
    heights = read_heights(bx * size, by * size, size, size, base, zoom=bz + 2)
    return bx, by, halve(halve(heights))


def tiles_bbox(area_bounds, minzoom):
    """Whole-degree box of the tiles at minzoom that touch the area.

    A tile of a low zoom is much larger than the area. Without heights in all of it the
    gaps are filled with smeared edge values (streaks), which show where a neighbour
    part uses the tile.
    """
    x0, y0, x1, y1 = tile_range(area_bounds, minzoom)
    n = 2**minzoom

    def lon(x):
        return x / n * 360 - 180

    def lat(y):
        return math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / n))))

    return (
        math.floor(lon(x0)),
        math.floor(lat(y1 + 1)),
        math.floor(lon(x1 + 1)),
        math.floor(lat(y0)),
    )


def base_files(source, root, bbox):
    """DEM files under the national models, in mosaic order: ((lat, lon), path).

    Copernicus is downloaded only for the cells of bbox that Sonny does not have.
    """
    lon0, lat0, lon1, lat1 = bbox
    cells = {(a, o) for a in range(lat0, lat1 + 1) for o in range(lon0, lon1 + 1)}
    sonny = {}
    if source != "copernicus":
        sonny = {key: path for key, path in find_sonny(root).items() if key in cells}
        if not sonny:
            sys.exit(
                "No HGT files in terrain/sonny/ or data/sonny/. Run git lfs pull, "
                "or use --source=copernicus."
            )
        log(f"{len(sonny)} DEM tiles from Sonny's LiDAR DTM")
    copernicus = [
        (tile_key(p.name), str(p))
        for p in download_dem(root / "dem", cells - sonny.keys())
    ]
    return copernicus + sorted(sonny.items())


def build(args):
    root = Path(args.data_dir)
    rings = read_poly(Path(args.poly))
    lons = [p[0] for r in rings for p in r]
    lats = [p[1] for r in rings for p in r]
    area_bounds = (min(lons), min(lats), max(lons), max(lats))
    bbox = args.dem_bbox or tiles_bbox(area_bounds, args.minzoom)
    log(f"DEM tiles {bbox[0]}..{bbox[2]} E, {bbox[1]}..{bbox[3]} N")
    source = args.source
    if source == "auto":
        if dmr_dir(root):
            source = "dmr5g"
        else:
            source = "sonny" if find_sonny(root) else "copernicus"
    dmr = None
    if source == "dmr5g":
        dmr = dmr_dir(root)
        if not dmr:
            sys.exit("No chunks in data/dmr*/. Run: node tools/czmap.mjs download-dmr")
    base = base_files(source, root, bbox)
    log(f"source: {source}")

    maxz = args.maxzoom or (GRID_ZOOM if source == "dmr5g" else 12)
    minz, bz = args.minzoom, args.block_zoom
    if not minz <= bz <= maxz:
        sys.exit(f"--block-zoom must be between {minz} and {maxz}")
    if dmr and maxz != GRID_ZOOM:
        sys.exit(f"DMR 5G needs --maxzoom {GRID_ZOOM} (its grid)")

    align = 2 ** (maxz - minz)
    x0, y0, x1, y1 = tile_range(area_bounds, maxz)
    # Align the grid to whole tiles at min zoom, so 2 x 2 averaging works.
    x0, y0 = x0 // align * align, y0 // align * align
    x1, y1 = (x1 // align + 1) * align - 1, (y1 // align + 1) * align - 1
    nx, ny = x1 - x0 + 1, y1 - y0 + 1
    tile_m = 2 * WORLD / 2**maxz

    # Mask of max zoom tiles that touch the area polygon, grown by --margin tiles.
    merc_rings = [np.column_stack(lonlat_to_merc(*np.array(r).T)) for r in rings]
    keep = rasterize(
        [{"type": "Polygon", "coordinates": [r.tolist()]} for r in merc_rings],
        out_shape=(ny, nx),
        transform=from_origin(
            -WORLD + x0 * tile_m, WORLD - y0 * tile_m, tile_m, tile_m
        ),
        all_touched=True,
        dtype=np.uint8,
    ).astype(bool)
    if args.margin > 0:
        keep = ndimage.binary_dilation(keep, iterations=args.margin)
    log(f"z{maxz}: {int(keep.sum())} tiles inside the area")

    n = 2 ** (maxz - bz)
    bnx, bny = nx // n, ny // n
    bx0, by0 = x0 // n, y0 // n
    jobs = []
    outside = []  # blocks that only the tiles of the low zooms show
    for j in range(bny):
        for i in range(bnx):
            k = keep[j * n : (j + 1) * n, i * n : (i + 1) * n]
            if k.any():
                jobs.append(
                    (bx0 + i, by0 + j, k, base, dmr, maxz, bz, args.step, args.format)
                )
            else:
                outside.append((bx0 + i, by0 + j, base, bz))
    log(f"{len(jobs)} blocks of {n} x {n} tiles (z{bz})")

    started = time.time()
    tiles = []
    level = np.full((bny * TILE_SIZE, bnx * TILE_SIZE), np.nan, dtype=np.float32)
    with ProcessPoolExecutor(args.workers) as pool:
        for done, (bx, by, block_tiles, heights) in enumerate(
            pool.map(build_block, jobs), 1
        ):
            tiles += block_tiles
            i, j = bx - bx0, by - by0
            level[
                j * TILE_SIZE : (j + 1) * TILE_SIZE, i * TILE_SIZE : (i + 1) * TILE_SIZE
            ] = heights
            log(
                f"block {done}/{len(jobs)}: {len(block_tiles)} tiles "
                f"({time.time() - started:.0f} s)"
            )
        for bx, by, heights in pool.map(coarse_block, outside):
            i, j = bx - bx0, by - by0
            level[
                j * TILE_SIZE : (j + 1) * TILE_SIZE, i * TILE_SIZE : (i + 1) * TILE_SIZE
            ] = heights
    log(f"{len(outside)} blocks around the area for z{minz}-z{bz - 1}")

    # Zooms below the block zoom, from the block results.
    level_keep = keep.reshape(bny, n, bnx, n).any(axis=(1, 3))
    for z in range(bz - 1, minz - 1, -1):
        level = fill_nan(halve(level))
        kh, kw = level_keep.shape
        level_keep = level_keep.reshape(kh // 2, 2, kw // 2, 2).any(axis=(1, 3))
        scale = 2 ** (bz - z)
        tiles += tiles_of_level(
            level, level_keep, z, bx0 // scale, by0 // scale, args.step, args.format
        )
    counts = {}
    for tile_id, _ in tiles:
        z = tileid_to_zxy(tile_id)[0]
        counts[z] = counts.get(z, 0) + 1
    log("tiles per zoom: " + ", ".join(f"z{z} {c}" for z, c in sorted(counts.items())))

    tiles.sort(key=lambda t: t[0])
    out = Path(args.output)
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix(".pmtiles.part")
    total = sum(len(data) for _, data in tiles)
    with open(tmp, "wb") as f:
        writer = Writer(f)
        for tile_id, data in tiles:
            writer.write_tile(tile_id, data)
        west, south, east, north = area_bounds
        writer.finalize(
            {
                "tile_type": TileType.WEBP if args.format == "webp" else TileType.PNG,
                "tile_compression": Compression.NONE,
                "min_lon_e7": int(west * 1e7),
                "min_lat_e7": int(south * 1e7),
                "max_lon_e7": int(east * 1e7),
                "max_lat_e7": int(north * 1e7),
                "center_zoom": 8,
                "center_lon_e7": int((west + east) / 2 * 1e7),
                "center_lat_e7": int((south + north) / 2 * 1e7),
            },
            {
                "name": "Czech Tourist Map - relief",
                "description": "Elevation in Terrarium encoding for hillshading",
                "attribution": args.attribution or ATTRIBUTION[source],
                "source": source,
                "encoding": "terrarium",
                "step": args.step,
            },
        )
    os.replace(tmp, out)
    log(
        f"wrote {out}: {len(tiles)} tiles, {out.stat().st_size / 1e6:.1f} MB "
        f"(avg {total / max(len(tiles), 1) / 1e3:.1f} kB/tile) "
        f"in {time.time() - started:.0f} s"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data-dir", default="data")
    parser.add_argument("--output", default="dist/relief.pmtiles")
    parser.add_argument(
        "--source",
        choices=["auto", "dmr5g", "sonny", "copernicus"],
        default="auto",
    )
    parser.add_argument(
        "--poly", required=True, help="area polygon (.poly), e.g. data/poly/cz.poly"
    )
    parser.add_argument(
        "--dem-bbox",
        type=lambda s: [int(v) for v in s.split(",")],
        default=None,
        help="whole-degree DEM tiles: lon0,lat0,lon1,lat1 (default: from --poly)",
    )
    parser.add_argument("--minzoom", type=int, default=6)
    parser.add_argument(
        "--attribution", default=None, help="attribution text (default: from source)"
    )
    parser.add_argument(
        "--maxzoom", type=int, default=None, help="default: 13 for dmr5g, else 12"
    )
    parser.add_argument(
        "--block-zoom", type=int, default=9, help="one block = one tile at this zoom"
    )
    parser.add_argument("--margin", type=int, default=2, help="extra tiles around area")
    parser.add_argument(
        "--step", type=float, default=0.25, help="height step in metres"
    )
    parser.add_argument("--format", choices=["webp", "png"], default="webp")
    parser.add_argument("--workers", type=int, default=os.cpu_count())
    build(parser.parse_args())


if __name__ == "__main__":
    main()
