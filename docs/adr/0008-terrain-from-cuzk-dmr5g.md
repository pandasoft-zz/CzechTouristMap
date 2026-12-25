# ADR 0008: Terrain of Czechia from ČÚZK DMR 5G; relief and contours built locally

- Status: Accepted; the upload by hand is replaced by ADR 0010
- Date: 2026-12-08
- Changes: ADR 0003 (Sonny stays for areas outside Czechia)

## Context

The relief ended at zoom 12: Sonny's 1" DTM has about 25 m per pixel. Small landforms were missing at
large zoom: quarry benches (lom Hády, velkolom Mokrá), castle walls (Špilberk), embankments, the rock
towns of Český ráj.

ČÚZK publishes DMR 5G (airborne laser scanning, CC BY 4.0) as an image service that resamples the model
to any grid: `https://ags.cuzk.gov.cz/arcgis2/rest/services/dmr5g/ImageServer`. It answers images of
2048 x 2048 px and refuses 3072 x 3072 px.

Sizes measured on six samples (Krkonoše, Polabí, Brno, Moravský kras, Šumava, Vysočina), lossless WebP,
heights rounded to 0.25 m:

| Relief | Size for Czechia |
|---|---|
| Sonny 1", zoom 6–12 | 134 MB |
| DMR 5G, zoom 6–13 (about 12 m) | about 420 MB |
| DMR 5G, zoom 6–14 (about 6 m) | about 1.3 GB (3 files) |

A z13 tile from DMR 5G is about 0.8 times the size of a z12 tile from Sonny: finer pixels have smaller
height steps between neighbours. Rendered comparisons showed a large gain from z12 to z13 and a small
gain from z13 to z14.

## Decision

- Relief and contours of Czechia come from DMR 5G on one grid: Web Mercator, 256 px tiles at zoom 13
  (`relief/dem_sources.py`). The relief has tiles up to zoom 13.
- `czmap download-dmr` (`relief/fetch_dmr5g.py`) downloads the grid once into `data/dmr5g/`:
  593 files of 1024 x 1024 px, int16 decimetres. Each file is requested at 2048 px (about 6 m) and
  averaged 2 x 2. At the grid resolution the service reads a coarser level of its image pyramid, and
  small landforms such as the bastions of Špilberk come out blurred.
- Outside Czechia Sonny's DTM (and Copernicus where Sonny has no tiles) fills the grid, so the
  shading is even up to the edge of the tiles.
- The relief is built in blocks of 16 x 16 tiles in parallel. A mosaic of all of Czechia at zoom 13
  would need more than 8 GB of memory.
- DMR 5G is not stored in the repository, and CI does not download it. Relief and contours do not change
  with OSM data: they are built locally when the terrain data or the builders change, and uploaded by hand
  (Cloudflare dashboard) to `terrain/<part>/` in the bucket. The workflow copies them from there into every
  release (`czmap fetch-terrain`, through the S3 API) and builds only `base` and `routes`. The release
  is made by the workflow, so every release is visible in GitHub Actions. The catalog keeps the hash and
  date of unchanged files, so apps do not download them again.
- The style reads the max zoom of the relief from the PMTiles header (`reliefMaxzoom` in
  `tools/regions.mjs`). MapLibre shows no hillshading where the source promises tiles that the file does
  not have, so an old relief file with a new style still works.

## Consequences

- The relief file of Czechia is 375 MB (zoom 6–13), close to the 500 MB limit. More detail (zoom 14)
  needs the relief to be split into several files.
- Contours follow the quarry benches and walls that the shading shows. The file grows from 70 to 76 MB.
- The monthly build needs no Git LFS and no Python. `terrain/sonny/` is used only for local builds.
- A new relief needs a local build and an upload in the Cloudflare dashboard, no credentials on the
  computer (docs/publishing.md, "Update relief and contours").
- New parts in Czechia need `download-dmr` first. Other countries use Sonny at zoom 12, until a similar
  national model is added.
- Attribution: "© ČÚZK, © Sonny's LiDAR DTM".
