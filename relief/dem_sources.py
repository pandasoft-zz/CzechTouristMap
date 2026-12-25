"""Find and read terrain models: ČÚZK DMR 5G, Sonny's LiDAR DTM, Copernicus.

The relief and the contours read heights on one grid: Web Mercator pixels of 256 px tiles
at GRID_ZOOM (about 12 m in Czechia). DMR 5G is stored on this grid (fetch_dmr5g.py);
the other models are reprojected to it.
"""

import math
import re
import zipfile
from pathlib import Path

import numpy as np
import rasterio
from rasterio.transform import from_origin
from rasterio.warp import Resampling, reproject
from rasterio.windows import Window

# Sonny's tiles in the repository (Git LFS). They win over downloads in data/sonny/.
REPO_SONNY = Path(__file__).resolve().parent.parent / "terrain" / "sonny"

NAME = re.compile(r"([NS])(\d{2})_?(?:00_)?([EW])(\d{3})", re.IGNORECASE)

WORLD = 20037508.342789244  # half of the Web Mercator world width in metres
TILE_SIZE = 256
GRID_ZOOM = 13  # zoom of the height grid: about 12 m per pixel in Czechia

# DMR 5G files in data/dmr5g/: DMR_CHUNK x DMR_CHUNK pixels of the grid, int16 decimetres.
DMR_CHUNK = 1024
DMR_NODATA = -32768
DMR_SCALE = 0.1


def tile_key(name):
    """(lat, lon) of the south-west corner from a name like N49E016 or N49_00_E016."""
    m = NAME.search(name)
    if not m:
        return None
    lat = int(m.group(2)) * (1 if m.group(1).upper() == "N" else -1)
    lon = int(m.group(4)) * (1 if m.group(3).upper() == "E" else -1)
    return lat, lon


def find_sonny(data_dir):
    """Map (lat, lon) -> GDAL path for every HGT file (also inside zip files).

    Searches terrain/sonny/ (in the repository) first, then <data_dir>/sonny/.
    """
    files = {}
    paths = [
        p
        for root in (REPO_SONNY, Path(data_dir) / "sonny")
        for p in sorted(root.rglob("*"))
    ]
    for path in paths:
        if path.suffix.lower() == ".hgt":
            names = [(path.name, str(path))]
        elif path.suffix.lower() == ".zip" and zipfile.is_zipfile(path):
            # Without git lfs pull the files in the repository are only text pointers.
            with zipfile.ZipFile(path) as z:
                names = [
                    (Path(n).name, f"/vsizip/{path.resolve().as_posix()}/{n}")
                    for n in z.namelist()
                    if n.lower().endswith(".hgt")
                ]
        else:
            continue
        for name, gdal_path in names:
            key = tile_key(name)
            if key and key not in files:
                files[key] = gdal_path
    return files


def find_copernicus(root):
    files = {}
    for path in sorted(root.glob("*.tif")):
        key = tile_key(path.name)
        if key:
            files[key] = str(path)
    return files


def dmr_dir(data_dir):
    """Folders with national model chunks (dmr5g, dmr-sk, dmr-at); empty when no files.

    Every folder holds chunks of its own country, so a chunk at a border does not
    hide the chunk of the neighbour.
    """
    root = Path(data_dir)
    return [
        p
        for p in sorted(root.glob("dmr5g")) + sorted(root.glob("dmr-*"))
        if p.is_dir() and any(p.glob("*.tif"))
    ]


def dmr_path(folder, cx, cy):
    """Chunk file (cx, cy) of a national model: grid pixels from (cx, cy) * DMR_CHUNK."""
    return Path(folder) / f"{cx}_{cy}.tif"


def pixel_size(zoom=GRID_ZOOM):
    """Pixel size in Web Mercator metres (real size: times cos(latitude))."""
    return 2 * WORLD / (TILE_SIZE * 2**zoom)


def window_transform(px, py, zoom=GRID_ZOOM):
    """Transform of a window whose top-left pixel is (px, py) of the grid at zoom."""
    res = pixel_size(zoom)
    return from_origin(-WORLD + px * res, WORLD - py * res, res, res)


def lonlat_to_merc(lon, lat):
    x = np.asarray(lon, dtype=float) * WORLD / 180
    lat = np.asarray(lat, dtype=float)
    y = np.log(np.tan((90 + lat) * math.pi / 360)) * WORLD / math.pi
    return x, y


def merc_to_lonlat(x, y):
    lon = np.asarray(x, dtype=float) / WORLD * 180
    y = np.asarray(y, dtype=float)
    lat = np.degrees(2 * np.arctan(np.exp(y / WORLD * math.pi)) - math.pi / 2)
    return lon, lat


def read_heights(px, py, width, height, base_files=(), dmr=None, zoom=GRID_ZOOM):
    """Heights in metres (float32, NaN = no data) of a window of the grid at zoom.

    base_files: ((lat, lon), path) of 1 x 1 degree DEM files, reprojected into the
    window in list order (later files win). Chunks of the national models from the
    folders in dmr (dmr_dir) are put on top: they replace the other models. They need
    zoom == GRID_ZOOM.
    """
    heights = np.full((height, width), np.nan, dtype=np.float32)
    transform = window_transform(px, py, zoom)
    res = pixel_size(zoom)
    west, north = merc_to_lonlat(transform.c, transform.f)
    east, south = merc_to_lonlat(transform.c + width * res, transform.f - height * res)
    for (lat, lon), path in base_files:
        if lon > east or lon + 1 < west or lat > north or lat + 1 < south:
            continue
        with rasterio.open(path) as src:
            reproject(
                source=rasterio.band(src, 1),
                destination=heights,
                dst_transform=transform,
                dst_crs="EPSG:3857",
                dst_nodata=np.nan,
                init_dest_nodata=False,
                resampling=Resampling.bilinear,
            )
    if not dmr:
        return heights
    if zoom != GRID_ZOOM:
        raise ValueError(f"National model chunks are on the grid of zoom {GRID_ZOOM}")
    for folder, cy, cx in (
        (folder, cy, cx)
        for folder in dmr
        for cy in range(py // DMR_CHUNK, (py + height - 1) // DMR_CHUNK + 1)
        for cx in range(px // DMR_CHUNK, (px + width - 1) // DMR_CHUNK + 1)
    ):
        path = dmr_path(folder, cx, cy)
        if not path.exists():
            continue
        x0, y0 = cx * DMR_CHUNK, cy * DMR_CHUNK
        ax0, ay0 = max(px, x0), max(py, y0)
        ax1 = min(px + width, x0 + DMR_CHUNK)
        ay1 = min(py + height, y0 + DMR_CHUNK)
        with rasterio.open(path) as src:
            data = src.read(1, window=Window(ax0 - x0, ay0 - y0, ax1 - ax0, ay1 - ay0))
        valid = data != DMR_NODATA
        target = heights[ay0 - py : ay1 - py, ax0 - px : ax1 - px]
        target[valid] = data[valid] * DMR_SCALE
    return heights
