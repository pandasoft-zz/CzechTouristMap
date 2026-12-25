# ADR 0010: Terrain data in OCI images

- Status: Accepted
- Date: 2026-12-25
- Changes: ADR 0008 and ADR 0009 (relief and contours are not uploaded by hand any more)

## Context

Relief and contours were built on one computer and uploaded by hand to `terrain/<part>/` in the R2 bucket. The
files had no version, nobody could see how they were built, and they used 1.4 GB of the 10 GB of free storage
for CZ, SK and AT. More countries are planned (Slovenia, Croatia, parts of Germany and Poland).

## Decision

- Terrain data is stored in OCI images in ghcr.io, separately for each country: `heights-<country>` (input) and
  `terrain-<country>` (relief and contours). `heights-europe` has Sonny's tiles for the land around.
- `regions/images.json` pins the images by digest. A new terrain is a pull request.
- The workflow `terrain.yml` builds the images. The monthly `maps.yml` only copies the files out.
- The images have only files (`FROM scratch`). The files are copied out with `docker create` and `docker cp`.
  Docker can also mount an image into a container (`--mount type=image`), but the builds run on the runner
  itself, not in a container.
- A finished release stays in R2: browsers and apps read PMTiles by HTTP range requests, and a registry cannot
  serve them. The limit of 500 MB per file (Cloudflare cache) stays too.

## Consequences

- No manual upload. The folder `terrain/` in the bucket can be deleted after the first release from images.
- `fetch-terrain` needs Docker.
- A country without an image is taken from the live release, so the monthly build works before the first images exist.
- Sonny's tiles come from his public Google Drive folder (`relief/fetch_sonny.py`): 241 tiles, 1.7 GB, about
  2 minutes. The script reads the web page of the folder. If Google changes the page, the script fails, but the
  builds still have the pinned image.
- `terrain/sonny/` and Git LFS are removed. The 32 tiles were identical with the ones on Google Drive.
- Other models for the land around were tested at the border in the Šumava mountains: Copernicus GLO-30 (forests
  show as bumps) and GEDTM30 (noisy in forests). Sonny's DTM fits the national models without a visible edge.
