# Tile schema

Every part of the map (`regions/`, ADR 0004) has the four files below in `dist/<part>/`.
`dist/regions.json` lists the parts, their bounds, area polygons and built sets. The style reads the sets as
four sources with tile URLs `tiles://<set>/{z}/{x}/{y}` (routed by `viewer/tiles.js`).


| File | Source | Type | Zoom | Built by |
|---|---|---|---|---|
| `base.pmtiles` | `base` | vector (MVT) | 0–14 | `tiles/` (Planetiler, profile `base`) |
| `routes.pmtiles` | `routes` | vector (MVT) | 0–14 | `tiles/` (Planetiler, profile `routes`) |
| `relief.pmtiles` | `relief` | raster-dem (Terrarium, WebP) | 6–13 | `relief/build_relief.py` |
| `contours.pmtiles` | `contours` | vector (MVT) | 11–14 | `relief/build_contours.py` + `tiles/` (profile `contours`) |

MapLibre over-zooms all sources above their max zoom, so the map stays sharp up to zoom 18.

## base.pmtiles

No POIs. Only land cover, water, transport, buildings, boundaries and names.

| Layer | Geometry | Attributes | Min zoom |
|---|---|---|---|
| `landcover` | polygon | `kind`: forest, grass, orchard, vineyard, scrub, heath, wetland, residential, industrial, farmyard, cemetery, park, allotments, quarry, rock, scree, sand, sport, pedestrian (squares and pedestrian areas, z13+), apron (airport aprons, helipads, runways and taxiways drawn as areas, z12+), platform (stop platforms and bus station islands on the surface, z14+); `leaf`: needle (z12+) | 7–13 by kind |
| `water` | polygon | – | 6 |
| `water_labels` | point | `name` | by area |
| `waterway` | line | `kind`: river, stream; `intermittent`, `tunnel` (1), `name` | river 8, stream 12, ditch 14 |
| `roads` | line | `kind`: motorway, trunk, primary, secondary, tertiary, minor, pedestrian, service, raceway (named race circuits, also with `access=no`, z12+), raceway_small (circuits without a name: karting, motocross, z13+), platform (platforms drawn as lines, also `highway=footway` + `railway=platform`, z14+), track, path, cycleway, steps, crossing (marked pedestrian crossings, `footway=crossing`, a short line straight across the road, centred on it, as long as 5 stripes of the style, 2 on service roads; `over`: kind of the road; z14+; without a road in the map they are paved paths); `link`, `bridge`, `tunnel` (1); `grade` (track, 1–5); `access`: no (track, path, cycleway, steps without access on foot: `foot=no/private`, or `access=no/private` without `foot`; z13+); `paved` (1: path, cycleway, steps with a paved `surface`, z14+); `ref`; `name` | 5–14 by kind |
| `rail` | line | `kind`: rail, narrow, tram; `service`, `bridge`, `tunnel` (1). Parallel tram tracks (≤ 5 m apart, ≤ 25° angle) are one line in the middle between them, at all zooms; switches and junction curves join it at a slant. Ways that are both a road and a railway (tram in a street, `highway=service` + `railway=tram`) are in `roads` and `rail` | 8–13 |
| `aeroways` | line | `kind`: runway, taxiway; `width` (metres; default 30 and 15); `unpaved` (1: grass, ground) | runway 10, taxiway 12 |
| `stands` | point | `ref`: stand number of a bus station or a numbered stop (`local_ref` up to 3 characters; without it `ref` of a bus stop, up to 2 characters). At the platform; on the road (`stop_position`) only when no platform within 50 m has the same number. Only the number: stops themselves are POIs and are not in the map | 14 |
| `buildings` | polygon | – | 13 |
| `cliffs` | line | `kind`: cliff (`natural=cliff`), bank (`natural=earth_bank`, `man_made=embankment`). The lower side is on the right of the line direction; lines are not merged, so the direction is kept | cliff 13, bank 14 |
| `protected` | polygon | `kind`: national_park, landscape (CHKO), reserve (also natural monuments PP, NPP: `protect_class` 3), military (`landuse=military`, `military=training_area`/`danger_area`); `name` | 7; reserve 11; military 8 (training area), 12 |
| `protected_labels` | point | `kind` (as `protected`); `name`: `short_name`, or the name with the usual abbreviation (PR, NPR, PP, NPP, CHKO, NP, VÚ). One point inside each area | kind min zoom, or later until the area is about 100 px wide; 14 at the latest |
| `boundaries` | line | `level`: 2 (state), 6 (region) | 0 / 7 |
| `places` | point | `kind`: city, town, village, suburb, hamlet, isolated_dwelling, locality; `name` | 5–14 |
| `peaks` | point | `name`, `ele` | 10 (≥ 1000 m), 12 |
| `rocks` | point | `name` (optional). `natural=rock`, `natural=stone` and `natural=cliff` points; named `natural=rock` areas as one point | 13 (named), 15 |

Service roads without access on foot are not stored, except bus roads (`psv=yes`, `bus=yes`), so bus stations are complete.

Farmland is not stored. It is the map background colour.

## routes.pmtiles

Route relations are flattened to their member ways.

| Layer | Geometry | Attributes | Min zoom |
|---|---|---|---|
| `hiking` | line | `color`: red, blue, green, yellow; `kind`: major, local, learning, other; `slot`, `count` | 9 (major), 11 |
| `cycling` | line | `network`: 0 icn, 1 ncn, 2 rcn, 3 lcn; `mtb` (1); `refs` (z12+, e.g. "4, 24") | 8 / 10 |

One way can carry several hiking colours. Each colour is one feature. `count` is the number of colours on the way,
`slot` is the index (0 = first in order red, blue, green, yellow). The style shifts each stripe by
`(slot - (count - 1) / 2) * stripe width`, so the stripes lie side by side.

## contours.pmtiles

Contour lines from the national terrain models (CZ, SK, AT; grid of about 12 m) and Sonny's 1" DTM elsewhere, via
`data/contours/<part>.gpkg` (see ADR 0008).

| Layer | Geometry | Attributes | Min zoom |
|---|---|---|---|
| `contours` | line | `ele` (metres, multiple of 10) | 11 (every 100 m), 12 (every 50 m), 13 (all) |

Heights are smoothed before tracing (`--sigma`, default 2 px for DMR 5G, 1.5 px for Sonny) to remove noise
and the 1 m steps of the HGT values. Short closed loops (noise) are dropped.

## relief.pmtiles

- Source: national terrain models (`data/dmr*/`, `czmap download-dmr`) in CZ, SK and AT; Sonny's LiDAR DTM 1" (`data/sonny/`,
  `czmap download-sonny`) outside; Copernicus DEM GLO-30 where Sonny has no tiles. See ADR 0008, 0009.
- Grid: Web Mercator, 256 px tiles at zoom 13, about 12 m per pixel in Czechia (`relief/dem_sources.py`).
- Encoding: [Terrarium](https://github.com/tilezen/joerd/blob/master/docs/formats.md#terrarium):
  `height = R * 256 + G + B / 256 - 32768`
- Heights are rounded to 0.25 m (`--step`). This makes the tiles much smaller with no visible change in hillshading.
- Tile format: lossless WebP, 256 px. Zoom 6–13 (6–12 without DMR 5G).
- Only tiles near the border of the OSM extract are stored.
- The style takes the max zoom of the source from the file header (`reliefMaxzoom` in `tools/regions.mjs`).
- Size for Czechia: 375 MB, close to the 500 MB limit. Zoom 14 (about 6 m) would be about 1.3 GB and needs
  the relief split into several files.
