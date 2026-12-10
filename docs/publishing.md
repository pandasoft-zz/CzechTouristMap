# Publishing

The map is hosted on Cloudflare R2 at `https://maps.gotrasio.cz` (see ADR 0005).
GitHub Actions (`.github/workflows/maps.yml`) builds and uploads it once a month and on demand.
The workflow builds `base` and `routes` from OSM. Relief and contours come from the terrain model: they are
built locally and uploaded by hand to `terrain/<part>/` in the bucket, and the workflow copies them into each
release (ADR 0008, see "Update relief and contours").

## Layout in the bucket

```
latest.json                      catalog of the live version (short cache: 5 min)
terrain/<part>/relief.pmtiles    relief and contours, uploaded by hand; the workflow copies them into
terrain/<part>/contours.pmtiles  every release. Not for clients: use the URLs from latest.json
map.js                           loader for web pages (short cache: 5 min)
lib/maplibre-gl@<v>/             MapLibre and PMTiles for the loader, folder per library version
lib/pmtiles@<v>/pmtiles.js
v/<version>/                     one folder per release, never changed after upload
  catalog.json                   copy of latest.json of this release
  regions.json                   tile index for viewer/tiles.js and the map area
  style-tourist.json             styles with absolute URLs into this folder
  style-topo.json
  <part>/base.pmtiles            routes, relief, contours: one set of files per part
  fonts/<font>/<range>.pbf
  sprite/sprite.json, .png, @2x
```

`<version>` is the build time in UTC, for example `20261020-0315`. Versions sort by time.

## Release flow

R2 has no symlinks. The switch is the upload of one small file:

1. `czmap fetch-terrain` (relief and contours from `terrain/<part>/` in the bucket; without them from the
   live release) and `czmap build base routes`: all PMTiles in `dist/<part>/`, and `dist/regions.json`.
2. `czmap info`: fails when a file is over 500 MB or all files are over 10 GB.
3. `czmap release --base-url https://maps.gotrasio.cz`: writes `dist/latest.json` and the styles
   with URLs into `v/<version>/`.
4. `tools/publish-r2.sh`:
   1. uploads everything to `v/<version>/` (the live map still uses the old version),
   2. checks that every file is in the bucket,
   3. uploads `lib/`, then `latest.json` — from now on clients use the new version — and `map.js`,
   4. deletes old versions and keeps the newest two (`R2_KEEP_VERSIONS`).

If any step fails, `latest.json` is not changed and the old version stays live.

Files in `v/` get `Cache-Control: public, max-age=31536000, immutable`; `latest.json` gets
`max-age=300`. A client sees a new version at most 5 minutes after the switch.

## latest.json (for the web and the mobile app)

```json
{
  "schema": 1,
  "version": "20261020-0315",
  "published": "2026-10-20T03:15:00Z",
  "baseUrl": "https://maps.gotrasio.cz/v/20261020-0315",
  "regions": "https://maps.gotrasio.cz/v/20261020-0315/regions.json",
  "styles": {
    "tourist": { "name": "Turistická", "url": ".../style-tourist.json" },
    "topo": { "name": "Topografická", "url": ".../style-topo.json" }
  },
  "assets": {
    "glyphs": ".../fonts/{fontstack}/{range}.pbf",
    "sprite": ".../sprite/sprite",
    "fonts": { "NotoSans-Regular": ["0-255", "256-511", "512-767", "7680-7935", "8192-8447"] },
    "files": [
      { "path": "fonts/NotoSans-Regular/0-255.pbf", "url": "...", "size": 70000, "sha256": "…" },
      { "path": "sprite/sprite.json", "url": "...", "size": 1760, "sha256": "…" }
    ]
  },
  "countries": [
    {
      "id": "cz",
      "name": "Česko",
      "view": { "center": [15.5, 49.8], "zoom": 7 },
      "parts": [
        {
          "id": "cz",
          "name": "Česko",
          "bounds": [12.07, 48.53, 18.88, 51.075],
          "files": {
            "base": {
              "url": ".../cz/base.pmtiles",
              "size": 408800000,
              "sha256": "…",
              "updated": "2026-10-20T03:15:00Z"
            },
            "routes": {}, "relief": {}, "contours": {}
          }
        }
      ]
    }
  ]
}
```

- `schema` changes only when the format changes in a way old apps cannot read.
- `updated` is the time the content of the file last changed. If a file is the same as in the live
  version (same `sha256`), it keeps the old date. Relief and contours rarely change, so apps do not
  download them again every month.
- Countries and parts are the offline download units. A large country has several parts.
- `assets` lists the files the styles need besides PMTiles: the fonts that a style uses (all their glyph
  ranges) and the sprite (`.json` and `.png`, 1x and @2x). `path` is relative to the version folder.
  For offline use, download all `files` and keep their paths (about 4 MB).

### Mobile app

1. Read `latest.json` (on start, at most once a day).
2. For each downloaded part and file: if `sha256` differs from the local copy, offer an update.
   `updated` is for display ("Mapa z 20. 10. 2026").
3. Download from `url` and check `sha256` before replacing the local file.
4. URLs belong to one version. Old versions are deleted after two newer releases (about two months),
   so always take the URLs from the current `latest.json`.

### Web page

The simplest way is the loader `map.js`. It reads `latest.json`, loads MapLibre and PMTiles from
`lib/`, registers the `tiles://` protocol and returns a normal `maplibregl.Map`:

```html
<div id="map" style="height: 500px"></div>
<script src="https://maps.gotrasio.cz/map.js"></script>
<script>
  CzechTouristMap.createMap('map', { style: 'topo', center: [16.6, 49.2], zoom: 12 })
    .then((map) => {
      new CzechTouristMap.maplibregl.Marker().setLngLat([16.6, 49.2]).addTo(map);
    });
</script>
```

- `style`: `tourist` (default) or `topo`. All other options go to `new maplibregl.Map`.
- `maplibregl`: pass your own MapLibre module (version 5 or newer); the loader then does not load it.
- The page stays on the version it was loaded with. A new version is used after a reload.

A page can also create the map itself and use only the protocol from the loader:

```js
const catalog = await CzechTouristMap.getCatalog();               // latest.json
await CzechTouristMap.registerTiles(maplibregl, catalog.baseUrl); // tiles:// for this version
new maplibregl.Map({ container: 'map', style: catalog.styles.tourist.url });
```

The source of the loader is `viewer/map.js`; `czmap release` inserts the host, the library versions
(from `package.json`) and `viewer/tiles.js`.

## regions.json

The tile index of one version. `viewer/tiles.js` reads `bounds` and `sets` of every part to route
tiles. `area` is the area polygon of the part (from the `.poly` file of the OSM extract) as a GeoJSON
MultiPolygon. The map has data only inside it, so a page can draw another map outside the area.

```json
{
  "view": { "center": [15.5, 49.8], "zoom": 7 },
  "bounds": [12.07, 48.53, 18.88, 51.075],
  "parts": [
    {
      "id": "cz",
      "country": "cz",
      "name": "Česko",
      "bounds": [12.07, 48.53, 18.88, 51.075],
      "area": { "type": "MultiPolygon", "coordinates": [[[[18.418, 49.335], "…"]]] },
      "sets": ["base", "routes", "relief", "contours"]
    }
  ]
}
```

## Cloudflare setup (once, by hand)

1. **R2 bucket**, for example `maps`.
2. **Custom domain** on the bucket: `maps.gotrasio.cz` (the zone `gotrasio.cz` must be on Cloudflare).
   Do not use the `r2.dev` URL in production: it is rate limited and not cached.
3. **Cache rule** for `maps.gotrasio.cz`: *Eligible for cache*, *Use cache-control header from origin*.
   Cloudflare does not cache `.pmtiles` and `.json` by default. Without the rule every tile request is
   an R2 read (free plan: 10 million per month).
4. **CORS** on the bucket (the viewer reads byte ranges from other origins):
   ```json
   [{
     "AllowedOrigins": ["*"],
     "AllowedMethods": ["GET", "HEAD"],
     "AllowedHeaders": ["Range", "If-Match"],
     "ExposeHeaders": ["ETag", "Content-Length", "Content-Range", "Accept-Ranges"],
     "MaxAgeSeconds": 86400
   }]
   ```
5. **R2 API token** with *Object Read & Write* for the bucket.
6. **S3 API URL**: bucket → *Settings* → *S3 API*, for example
   `https://<account>.eu.r2.cloudflarestorage.com/maps`. A bucket with the EU jurisdiction has the
   `.eu.` endpoint; the endpoint without it answers "Access Denied". The bucket name at the end is
   removed by the script.
7. **GitHub** (Settings → Secrets and variables → Actions):
   - secrets `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`, `R2_BUCKET`
   - variable `R2_ENDPOINT`: the S3 API URL from step 6 (a secret of the same name works too)
   - variable `MAPS_BASE_URL`: the public URL of the bucket, `https://maps.gotrasio.cz`.
     `maps.yml` writes it into the release, `pages.yml` into the project page.
   - variable `R2_KEEP_VERSIONS` (optional, default `2`)

Without the secrets the workflow builds and checks the map but does not upload.

## Limits

- 500 MB per file: Cloudflare caches files up to 512 MB (free plan).
- 10 GB in the bucket (R2 free). Two versions are kept, so one release may use up to 5 GB.
- Git LFS: the workflow does not check out the terrain tiles. Only local relief builds need them.

## Update relief and contours

Needed when the terrain data or the builders change. Relief and contours do not change with OSM, so the
monthly workflow does not build them.

1. Build them locally and check the sizes:
   ```
   node tools/czmap.mjs download-dmr      # once: ČÚZK DMR 5G into data/dmr5g/ (about 350 MB)
   node tools/czmap.mjs build relief contours
   node tools/czmap.mjs info
   ```
2. Look at the result in the viewer (`czmap serve`) and render a few places.
3. Cloudflare dashboard → R2 → the bucket → folder `terrain/cz/` → upload `dist/cz/relief.pmtiles` and
   `dist/cz/contours.pmtiles`. Keep the file names; the upload replaces the old files.
4. GitHub → Actions → *Build and publish maps* → *Run workflow*. The log of the step "Relief and contours"
   says where the files came from. Apps download them again only when their content changed.

The workflow reads `terrain/` through the S3 API, not through the public URL, so the CDN cache does not
give it an older copy.

## Manual release

All steps of the workflow on your computer, for example to test a release:

```
node tools/czmap.mjs build all
node tools/czmap.mjs release --base-url https://maps.gotrasio.cz
R2_ENDPOINT=https://….r2.cloudflarestorage.com R2_ACCESS_KEY_ID=… R2_SECRET_ACCESS_KEY=… R2_BUCKET=maps bash tools/publish-r2.sh
```

`DRY_RUN=1` prints the upload commands without running them. The script needs the AWS CLI.
