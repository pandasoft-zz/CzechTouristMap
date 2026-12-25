# regions/

Countries and parts of the map (see `docs/adr/0004-map-built-in-parts.md`).

```
regions.json              countries in build order
<country>/country.json    name, start view, parts
<country>/places.json     render presets (czmap render --place NAME)
<country>/parts/<id>.json one file per part, only for countries with several parts
```

A **part** is one build unit: one OSM extract and one area polygon. Its files go to
`data/osm/<part>.osm.pbf`, `data/poly/<part>.poly`, `data/contours/<part>.gpkg` and
`dist/<part>/*.pmtiles`. Every PMTiles file must stay under 500 MB (Cloudflare cache limit).
Split a country into several parts when a file gets bigger.

## Part

```json
{
  "id": "de-sn",
  "name": "Sachsen",
  "osm": "https://download.geofabrik.de/europe/germany/sachsen-latest.osm.pbf",
  "poly": "https://download.geofabrik.de/europe/germany/sachsen.poly"
}
```

`country.json` lists parts inline (objects) or by id (strings, read from `parts/<id>.json`).

## Terrain options

`country.json` may have a `terrain` object (used for the relief of all parts of the country):

```json
"terrain": { "attribution": "© ...", "step": 0.5 }
```

- `attribution`: text in the relief metadata.
- `step`: height step of the relief in metres (default 0.25). A coarser step makes the file smaller. Use it
  when a relief file is over the 500 MB limit. `czmap build relief --step=N` overrides it.

## Add a country

1. Create `regions/<country>/country.json` (and `parts/` for a large country).
2. Add the country to `regions.json`.
3. Terrain: Sonny's tiles for 42–55° N, 5–25° E are in the image `heights-europe`. For a better model write a
   fetch script in `relief/` and add it to `NATIONAL` in `tools/images.mjs`. Without one the workflow
   *Build terrain* does not know the country yet.
4. Build: `node tools/czmap.mjs fetch-heights`, then `node tools/czmap.mjs build all --country <country>`.
5. Run the workflow *Build terrain* for the country before the next release (docs/publishing.md).
6. Borders need no extra step: the viewer merges the tiles of neighbour parts (ADR 0004).
