# Czech Tourist Map

Tourist map of the Czech Republic as [PMTiles](https://docs.protomaps.com/pmtiles/) with a
[MapLibre](https://maplibre.org/) style.

The map has no POIs. It has five layer groups:

| Group | Content | Data |
|---|---|---|
| Base map (`base`) | land cover, water, roads, railways, buildings, boundaries, names | `base.pmtiles` (OpenStreetMap) |
| Relief (`relief`) | multi-directional hillshading ("plastic" look) | `relief.pmtiles` (national terrain models, Sonny's LiDAR DTM) |
| Contours (`contours`) | contour lines every 10 m, labels on 50 m lines | `contours.pmtiles` (national terrain models, Sonny's LiDAR DTM) |
| Hiking routes (`hiking`) | KČT marked trails in red, blue, green, yellow | `routes.pmtiles` (OpenStreetMap) |
| Cycling routes (`cycling`) | cycling routes with route numbers | `routes.pmtiles` (OpenStreetMap) |

The map is built in parts (`regions/`): one part is one OSM extract, its files are in `dist/<part>/`.
Size limits: 500 MB per PMTiles file (Cloudflare cache) and 10 GB in total (R2 free); `czmap info` checks both.

## Requirements

- Node.js 20+
- Java 21+ and Maven (vector tiles, [Planetiler](https://github.com/onthegomap/planetiler)),
  or Docker. Without native Java 21+ the build runs in Docker. Set `CZMAP_DOCKER=1` to force Docker.
- Python 3.11+ (relief; packages in `relief/requirements.txt`, installed into `.venv` automatically)
- About 10 GB free disk and 8 GB RAM for a full build

```
npm install
```

## Terrain data

Quick way, when the images exist: `node tools/czmap.mjs fetch-terrain` gets finished relief and contours, and
`fetch-heights` gets all heights for your own build ([docs/publishing.md](docs/publishing.md), "Terrain images").
The rest of this section is for a build from the original sources.

In Czechia relief and contours use **ČÚZK DMR 5G** (airborne laser scanning, CC BY 4.0) on a grid of about
12 m. Download it once (about 350 MB on disk, about 10 GB of transfer, 11 minutes) into `data/dmr5g/`:

```
node tools/czmap.mjs download-dmr
```

Slovakia uses ZBGIS DMR 3.5 (10 m, 2.4 GB download), Austria the BEV ALS DTM (1 m, read in parts from the
server). Each country is in its own folder `data/dmr-sk/`, `data/dmr-at/` (ADR 0009).

Outside Czechia they use [Sonny's LiDAR DTM of Europe](https://sonny.4lima.de) (1", CC BY 4.0).
The tiles of the map area are in `terrain/sonny/`, stored with **Git LFS**. After cloning:

```
git lfs pull
```

For more regions download the zip files in a browser (Google Drive does not allow script
downloads) into `data/sonny/` (subfolders are fine, do not unzip), for example
[Europe 1" v2](https://bit.ly/dtm-europe-1s-v2). See [terrain/README.md](terrain/README.md).
Tiles without Sonny data are filled from the Copernicus DSM. Options of the builders use the
`--name=value` form.

## Commands

All tasks use one CLI: `node tools/czmap.mjs <command>` (or `npx czmap <command>`).

| Command | What it does |
|---|---|
| `download` | Download the OSM extract of the Czech Republic to `data/` |
| `download-dmr` | Download national terrain models (CZ DMR 5G, SK DMR 3.5, AT BEV ALS) to `data/dmr*/` |
| `fetch-terrain` | Get relief and contours from the terrain images into `dist/<part>/` (needs Docker) |
| `fetch-heights` | Get the heights for relief builds from the images into `data/` |
| `push-image <name>` | Store local heights or relief and contours as an image, see [docs/publishing.md](docs/publishing.md) |
| `build all` | Build all sets (`base`, `routes`, `relief`, `contours`) of all parts into `dist/<part>/` |
| `build base routes` | Build only some sets |
| `build all --country cz` | Build only the parts of one country (`--part ID` for one part) |
| `index` | Write `dist/regions.json` (tile index, also written by `build`) |
| `serve` | Start the viewer at http://localhost:8080 |
| `serve --host 0.0.0.0` | Viewer for other devices in the same network |
| `render --place snezka` | Render a PNG image of a preset place to `out/` |
| `render --center 14.42,50.09 --zoom 14` | Render any place |
| `render --place all --layers base,relief` | Render all presets with some layer groups |
| `render --place snezka --variant all` | Render one image per map (`tourist`, `topo`) |
| `render --place praha --compare` | Render both maps side by side in one image |
| `places` | List render presets (`regions/*/places.json`) |
| `style --tiles https://example.com/map` | Write `dist/style-tourist.json` and `dist/style-topo.json` for production |
| `release --base-url URL` | Prepare a release: `dist/latest.json` and styles for `v/<version>/` |
| `check` | Validate the styles of both maps |
| `check-native` | Load the styles in MapLibre Native (Docker), fail on dropped layers (docs/native.md) |
| `info` | Show file sizes against the limits (500 MB per file, 10 GB in total) |

### Viewer

`czmap serve` opens a MapLibre map with switches for the four layer groups.

- The style is built from `style/*.mjs` on each load. Edit the style, then press **R** (or *Reload style*).
- *Mapa* switches between the two maps. *Porovnat mapy* shows them side by side.
- *Inspect features* shows the source layer and attributes of features under the click.
- *Tile borders* shows tile boundaries.
- The URL keeps the position (`#zoom/lat/lon`), so you can share a view.

### Render

`czmap render` opens the same viewer in headless Chromium and saves a screenshot. It prints map errors
(for example invalid style expressions) and exits with code 1 if there are any.
Playwright needs Chromium: `npx playwright install chromium` (or set `CHROMIUM_PATH`).

## Project layout

```
tiles/      Planetiler profiles (Java): OSM -> base.pmtiles, routes.pmtiles
relief/     DEM -> relief.pmtiles (Python)
style/      Map style as JavaScript modules -> MapLibre style JSON
viewer/     Browser viewer (MapLibre GL JS + PMTiles)
tools/      czmap CLI, dev server, PNG renderer, render presets
fonts/      Glyph PBF files (Noto Sans; ZTM10-like fonts for the topographic map)
regions/    Countries and parts of the map (build units)
terrain/    Terrain model tiles (Sonny's LiDAR DTM, Git LFS)
sprite/     Style sprite (generated by `czmap sprite` from tools/sprite.mjs)
docs/       Design manuals, tile schema, map standards
```

## Style

The style is JavaScript (`style/index.mjs`), not hand-written JSON. Layers are in `style/layers/`.
Colours, widths and label settings of the two maps are in `style/themes/`
(see [docs/style-variants.md](docs/style-variants.md)). Fonts and helpers are in `style/theme.mjs`.
Each layer has `metadata.group` (`base`, `relief`, `hiking`, `cycling`), which
the viewer uses for the layer switches.

## Deploy

The map is published to Cloudflare R2 at `https://maps.gotrasio.cz` by GitHub Actions
(`.github/workflows/maps.yml`), once a month and on demand. Every release goes to its own folder
`v/<version>/`; `latest.json` switches to it after the upload. Web pages embed the map with the loader
`https://maps.gotrasio.cz/map.js` (`CzechTouristMap.createMap('map')`). See [docs/publishing.md](docs/publishing.md)
for the bucket layout, the `latest.json` format (also for the mobile app) and the Cloudflare setup.

```
node tools/czmap.mjs build all
node tools/czmap.mjs release --base-url https://maps.gotrasio.cz
bash tools/publish-r2.sh        # needs the R2_* variables and the AWS CLI
```

## Data and licenses

- Map data © [OpenStreetMap contributors](https://www.openstreetmap.org/copyright), ODbL.
  Extract from [openstreetmap.fr](https://download.openstreetmap.fr/extracts/europe/).
- Terrain of Czechia: ČÚZK DMR 5G (https://geoportal.cuzk.gov.cz), CC BY 4.0.
- Terrain of Slovakia: ÚGKK SR, ZBGIS DMR 3.5 (https://www.skgeodesy.sk), CC BY 4.0.
- Terrain of Austria: BEV ALS DTM (https://data.bev.gv.at), CC BY 4.0.
- Terrain elsewhere (and under the national models): Sonny's LiDAR DTM of Europe (https://sonny.4lima.de), CC BY 4.0.
- Elevation (fallback): Copernicus DEM GLO-30 © DLR e.V. 2010–2014 and © Airbus Defence and Space GmbH 2014–2018,
  provided under COPERNICUS by the European Union and ESA.
- Fonts: Noto Sans, Liberation Sans, Barlow Condensed (SIL OFL 1.1), Liberation Sans Narrow (GPL v2 with font
  exception), Roboto (Apache 2.0). See [fonts/README.md](fonts/README.md).

## Documentation

- [site/](site/) — project page on GitHub Pages (description, both maps, live demo)

- [docs/tile-schema.md](docs/tile-schema.md) — layers and attributes in the PMTiles files
- [docs/publishing.md](docs/publishing.md) — release to Cloudflare R2, `latest.json`, Cloudflare setup
- [docs/style-variants.md](docs/style-variants.md) — the two maps, their sources and limits
- [docs/adr/](docs/adr/) — architecture decisions (Planetiler / Java, terrain data)
- [docs/design-manual-project.md](docs/design-manual-project.md) — colours and line widths of the tourist map
- [docs/design-manual-cuzk.md](docs/design-manual-cuzk.md) — ČÚZK map standards, basis of the topographic map
- [docs/design-manual-typography.md](docs/design-manual-typography.md) — labels
- [docs/standards/](docs/standards/) — official map symbol standards (PDF)
