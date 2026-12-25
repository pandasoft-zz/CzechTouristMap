# ADR 0009: National terrain models for Slovakia and Austria

- Status: Accepted; the upload by hand is replaced by ADR 0010
- Date: 2026-12-24
- Changes: ADR 0008 (more countries than Czechia use a national model)

## Context

Czechia has relief and contours from DMR 5G on the project grid (ADR 0008). Sonny's DTM (1", about 25 m)
would give the new countries a coarser relief. Both countries publish airborne laser scanning (ALS) models
under CC BY 4.0:

| Country | Source | Format | Access |
|---|---|---|---|
| Austria | BEV ALS DTM, 1 m | 55 tiles of 50 km, EPSG:3035, Cloud Optimized GeoTIFF (12 GB each, overviews) | `https://data.bev.gv.at/download/ALS/DTM/<date>/`, HTTP range requests |
| Slovakia | ÚGKK SR DTM 5.0, 1 m | one 156 GB GeoTIFF inside a deflated zip, 197 GB | not readable in parts |
| Slovakia | ÚGKK SR DMR 3.5, 10 m | one 2 GB GeoTIFF (zip, 2.4 GB), S-JTSK | `https://opendata.skgeodesy.sk/static/DMR3_5/dmr3_5-10.zip` |

## Decision

- Every country has its own fetch script. All write chunks of the same grid and format as DMR 5G
  (Web Mercator, zoom 13, 1024 x 1024 px, int16 decimetres), each country into its own folder:
  `data/dmr5g/` (CZ), `data/dmr-sk/`, `data/dmr-at/`. A chunk at a border does not hide the chunk of the
  neighbour. `dem_sources.dmr_dir` returns all these folders; `read_heights` puts them on top of Sonny.
- Austria (`relief/fetch_bev.py`): reads the overview level that fits the grid by HTTP range requests, so
  nothing but the needed pixels is downloaded (one chunk needs about 6 s). The reference date is set in the
  script (`DATE`).
- Slovakia (`relief/fetch_zbgis.py`): downloads DMR 3.5 (10 m) once into `data/zbgis/`. The 1 m DTM 5.0
  is a 197 GB zip with a deflated file; it would need 200 GB of disk to unpack. DMR 3.5 has about the
  size of the 12 m grid cell.
- `czmap download-dmr` picks the script by country. `country.json` may have `terrain.attribution`, which
  goes into the relief metadata.
- `country.json` may set `terrain.step`, the height step of the relief. The Austrian relief at 0.25 m was
  501 MB, just over the 500 MB limit; Austria uses 0.5 m (396 MB). The step is in the repository, so every
  rebuild gives the same file.
- A tile of zoom 6-8 is much larger than a country, and next to a border the viewer may take it from either
  part. So `build_relief.py` reads heights for the whole area of these tiles: Sonny, and Copernicus for the
  cells that Sonny does not have (Ukraine). Before, blocks outside the country were skipped and filled with
  smeared edge values, which showed as streaks over the neighbour country.
- Relief and contours of the new countries are built locally and uploaded by hand, as for Czechia.

## Consequences

- Relief at zoom 13 for Slovakia and Austria. The Alps make the Austrian relief file large:
  check `czmap info` (500 MB limit) and split the part when needed.
- Slovakia has 10 m, not the 1 m of its ALS model. A better model needs the lots of the 2nd cycle
  (13 GB each, 73 lots) or a service that resamples them.
- Attribution: "© BEV", "© ÚGKK SR" (see README).
