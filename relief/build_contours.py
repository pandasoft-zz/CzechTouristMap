"""Build data/contours/<part>.gpkg: contour lines from a digital terrain model (DTM).

The vector tiles are made from this file by Planetiler (profile "contours").

Source (--source):
- dmr5g: ČÚZK DMR 5G in data/dmr5g/ (fetch_dmr5g.py), the LiDAR terrain model of
  Czechia on a grid of about 12 m. Sonny's DTM fills the margin outside Czechia.
  Default when data/dmr5g/ has files.
- sonny: Sonny's LiDAR DTM of Europe, 1" HGT files (https://sonny.4lima.de, CC BY 4.0).
  It is a terrain model (no trees, no buildings). The tiles of the map area are in
  terrain/sonny/ (Git LFS). More tiles: download *.zip into data/sonny/ (subfolders are
  fine); Google Drive does not allow script downloads.
- copernicus: the Copernicus DSM in data/dem/ (from build_relief.py). It is a surface
  model with trees and buildings, so contours bend around forest edges. Use it only
  for tests.

Steps per block (in parallel): a 1 x 1 degree DEM tile (sonny, copernicus), or
BLOCK x BLOCK pixels of the height grid of dem_sources.py (dmr5g):
1. Read the block with a small border from its neighbours, so lines meet at edges.
2. Smooth the heights (Gaussian filter): it removes noise and the 1 m steps of the
   HGT values.
3. Trace contours every --interval metres (contourpy).
4. Clip the lines to the block and to the area polygon (with --margin), simplify them
   and drop very short closed loops. Lines of the grid (Web Mercator) are converted
   to longitude and latitude.
"""

import argparse
import os
import sys
import time
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import contourpy
import numpy as np
import pyogrio.raw
import rasterio
import shapely
from rasterio.merge import merge
from scipy import ndimage

from build_relief import fill_nan, read_poly
from dem_sources import (
    WORLD,
    dmr_dir,
    find_copernicus,
    find_sonny,
    lonlat_to_merc,
    merc_to_lonlat,
    pixel_size,
    read_heights,
)

ARCSEC = 1 / 3600
BLOCK = 4096  # pixels per block side on the height grid (dmr5g)

# Defaults per source, in pixels of the source grid: --sigma, --simplify, --min-loop.
DEFAULTS = {
    "dmr5g": {"sigma": 2.0, "simplify": 0.5, "min_loop": 16},  # no source: tuned by eye
    "sonny": {"sigma": 1.5, "simplify": 0.25, "min_loop": 12},
    "copernicus": {"sigma": 1.5, "simplify": 0.25, "min_loop": 12},
}


def log(message):
    print(f"[contours] {message}", flush=True)


def read_tile(files, lat, lon, border):
    """Heights of one tile plus a border from the neighbours, on a 1" grid."""
    sources = []
    for dlat in (-1, 0, 1):
        for dlon in (-1, 0, 1):
            path = files.get((lat + dlat, lon + dlon))
            if path:
                sources.append(rasterio.open(path))
    b = border * ARCSEC
    bounds = (lon - b, lat - b, lon + 1 + b, lat + 1 + b)
    try:
        heights, transform = merge(
            sources,
            bounds=bounds,
            res=ARCSEC,
            nodata=-32768,
            dtype="float32",
            resampling=rasterio.enums.Resampling.bilinear,
        )
    finally:
        for src in sources:
            src.close()
    heights = heights[0]
    heights[heights <= -1000] = np.nan
    return heights, transform


def trace(heights, xs, ys, clip, unit, args):
    """Contour lines of a height grid with pixel centres xs, ys (in the units of clip).

    unit: pixel size, for --simplify and --min-loop. Returns (geometries, heights).
    """
    heights = fill_nan(heights)
    if args.sigma > 0:
        heights = ndimage.gaussian_filter(heights, args.sigma)
    gen = contourpy.contour_generator(x=xs, y=ys, z=heights, line_type="Separate")

    lo = np.floor(np.nanmin(heights) / args.interval) * args.interval
    hi = np.ceil(np.nanmax(heights) / args.interval) * args.interval
    geoms, eles = [], []
    for level in np.arange(lo, hi + args.interval, args.interval):
        lines = [shapely.LineString(c) for c in gen.lines(level) if len(c) > 1]
        if not lines:
            continue
        lines = shapely.simplify(np.array(lines), args.simplify * unit)
        for line in lines:
            # Small closed loops are noise (pits and bumps of a few pixels).
            if line.is_closed and line.length < args.min_loop * unit:
                continue
            if not clip.contains(line):
                line = shapely.intersection(line, clip)
            if line.is_empty:
                continue
            for part in getattr(line, "geoms", [line]):
                if part.geom_type == "LineString" and part.length > 0:
                    geoms.append(part)
                    eles.append(int(round(level)))
    return geoms, eles


def contour_tile(job):
    """Contour lines of one 1 x 1 degree tile as (WKB list, height list)."""
    files, lat, lon, area_wkb, args = job
    area = shapely.from_wkb(area_wkb)
    cell = shapely.box(lon, lat, lon + 1, lat + 1)
    if not area.intersects(cell):
        return [], []
    clip = shapely.intersection(area, cell)
    shapely.prepare(clip)

    heights, transform = read_tile(files, lat, lon, args.border)
    if np.isnan(heights).all():
        return [], []
    rows, cols = heights.shape
    xs = transform.c + (np.arange(cols) + 0.5) * transform.a
    ys = transform.f + (np.arange(rows) + 0.5) * transform.e
    geoms, eles = trace(heights, xs, ys, clip, ARCSEC, args)
    return [shapely.to_wkb(g) for g in geoms], eles


def to_lonlat(coords):
    return np.column_stack(merc_to_lonlat(coords[:, 0], coords[:, 1]))


def contour_block(job):
    """Contour lines of one block of the height grid as (WKB list, height list)."""
    bx, by, base, dmr, area_wkb, args = job
    res = pixel_size()
    px, py = bx * BLOCK, by * BLOCK
    west, north = -WORLD + px * res, WORLD - py * res
    cell = shapely.box(west, north - BLOCK * res, west + BLOCK * res, north)
    area = shapely.from_wkb(area_wkb)
    if not area.intersects(cell):
        return [], []
    clip = shapely.intersection(area, cell)
    shapely.prepare(clip)

    b = args.border
    heights = read_heights(px - b, py - b, BLOCK + 2 * b, BLOCK + 2 * b, base, dmr)
    if np.isnan(heights).all():
        return [], []
    xs = west + (np.arange(-b, BLOCK + b) + 0.5) * res
    ys = north - (np.arange(-b, BLOCK + b) + 0.5) * res
    geoms, eles = trace(heights, xs, ys, clip, res, args)
    return [shapely.to_wkb(shapely.transform(g, to_lonlat)) for g in geoms], eles


def to_merc(coords):
    return np.column_stack(lonlat_to_merc(coords[:, 0], coords[:, 1]))


def build(args):
    root = Path(args.data_dir)
    source = args.source
    if source == "auto":
        source = "dmr5g" if dmr_dir(root) else "sonny"
    for name, value in DEFAULTS[source].items():
        if getattr(args, name) is None:
            setattr(args, name, value)
    log(
        f"source: {source}, sigma {args.sigma}, simplify {args.simplify}, "
        f"min loop {args.min_loop} px"
    )
    if source in ("dmr5g", "sonny"):
        files = find_sonny(root)
        if not files:
            sys.exit(
                "No HGT files in terrain/sonny/ or data/sonny/. Run git lfs pull, "
                "or download Sonny's 1\" DTM (https://sonny.4lima.de) into data/sonny/."
            )
    else:
        files = find_copernicus(root / "dem")
        log("WARNING: Copernicus is a surface model; use it only for tests")
    log(f"{len(files)} DEM tiles from {'sonny' if source == 'dmr5g' else source}")

    rings = read_poly(Path(args.poly))
    area = shapely.unary_union([shapely.Polygon(r) for r in rings]).buffer(args.margin)
    if source == "dmr5g":
        dmr = dmr_dir(root)
        if dmr is None:
            sys.exit("No files in data/dmr5g/. Run: node tools/czmap.mjs download-dmr")
        area = shapely.transform(area, to_merc)
        res = pixel_size()
        west, south, east, north = area.bounds
        bx0, bx1 = int((west + WORLD) // (BLOCK * res)), int(
            (east + WORLD) // (BLOCK * res)
        )
        by0, by1 = int((WORLD - north) // (BLOCK * res)), int(
            (WORLD - south) // (BLOCK * res)
        )
        base = sorted(files.items())
        jobs = [
            (bx, by, base, dmr, shapely.to_wkb(area), args)
            for by in range(by0, by1 + 1)
            for bx in range(bx0, bx1 + 1)
        ]
        worker = contour_block
    else:
        west, south, east, north = area.bounds
        tiles = [
            (lat, lon)
            for lat in range(int(np.floor(south)), int(np.ceil(north)))
            for lon in range(int(np.floor(west)), int(np.ceil(east)))
            if (lat, lon) in files
        ]
        if args.only:
            only = {tuple(int(v) for v in t.split(",")) for t in args.only}
            tiles = [t for t in tiles if t in only]
        jobs = [(files, lat, lon, shapely.to_wkb(area), args) for lat, lon in tiles]
        worker = contour_tile
    log(f"{len(jobs)} blocks")

    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    tmp = output.with_suffix(".tmp.gpkg")
    tmp.unlink(missing_ok=True)

    started = time.time()
    count = 0
    with ProcessPoolExecutor(max_workers=args.workers) as pool:
        for i, (geoms, eles) in enumerate(pool.map(worker, jobs), 1):
            if geoms:
                pyogrio.raw.write(
                    tmp,
                    geometry=np.array(geoms, dtype=object),
                    field_data=[np.array(eles, dtype=np.int32)],
                    fields=["ele"],
                    layer="contours",
                    driver="GPKG",
                    geometry_type="LineString",
                    crs="EPSG:4326",
                    append=tmp.exists(),
                )
                count += len(geoms)
            log(
                f"block {i}/{len(jobs)}: {len(geoms)} lines "
                f"({time.time() - started:.0f} s)"
            )
    tmp.replace(output)
    size = output.stat().st_size / 1e6
    log(
        f"wrote {output} ({count} lines, {size:.0f} MB) "
        f"in {time.time() - started:.0f} s"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--data-dir", default="data")
    parser.add_argument(
        "--poly", required=True, help="area polygon (.poly), e.g. data/poly/cz.poly"
    )
    parser.add_argument("--output", default="data/contours/cz.gpkg")
    parser.add_argument(
        "--source", choices=["auto", "dmr5g", "sonny", "copernicus"], default="auto"
    )
    parser.add_argument("--interval", type=float, default=10, help="metres")
    parser.add_argument(
        "--sigma", type=float, default=None, help="smoothing in pixels (see DEFAULTS)"
    )
    parser.add_argument(
        "--simplify", type=float, default=None, help="tolerance in pixels"
    )
    parser.add_argument(
        "--min-loop", type=float, default=None, help="pixels; shorter loops go"
    )
    parser.add_argument(
        "--border", type=int, default=8, help="pixels from neighbour tiles"
    )
    parser.add_argument(
        "--margin", type=float, default=0.03, help="degrees around area"
    )
    parser.add_argument(
        "--only", nargs="*", help="only these 1 x 1 degree tiles, e.g. 49,16 (tests)"
    )
    parser.add_argument(
        "--workers", type=int, default=max(1, (os.cpu_count() or 2) // 2)
    )
    build(parser.parse_args())


if __name__ == "__main__":
    main()
