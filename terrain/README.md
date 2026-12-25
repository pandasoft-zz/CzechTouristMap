# terrain/

Terrain model for the relief and the contours outside Czechia, kept in the repository so a local build
needs no manual download. In Czechia the builders use ČÚZK DMR 5G from `data/dmr5g/`
(`node tools/czmap.mjs download-dmr`, ADR 0008).

- `sonny/` — [Sonny's LiDAR DTM of Europe](https://sonny.4lima.de), 1" HGT tiles (1 x 1 degree) as zip
  files. Licence: CC BY 4.0, attribution "Sonny (sonny.4lima.de)". For Czechia the source is ČÚZK DMR 4G
  (CC BY 4.0). `_Readme-Czechia.txt` and `_Datasources.txt` are Sonny's notes on the sources.
- The zip files are stored with **Git LFS** (`.gitattributes`). After cloning run `git lfs pull`.
  The monthly workflow does not need them: it takes relief and contours from images (ADR 0010).

## Which tiles

Only the tiles of the map area: 48–51° N, 11–18° E (the relief area of `relief/build_relief.py`),
32 tiles, about 200 MB.
GitHub's free LFS quota is 10 GiB storage and 10 GiB download per month, so the whole of Europe (about
4.8 GB) is not stored here.

## Add tiles

1. Download the zip files from Sonny's site (Google Drive, in a browser) into `data/sonny/`.
   Google Drive packs a large folder into several archives of about 2 GB; download all parts.
2. Copy the needed `NxxEyyy.zip` files into `terrain/sonny/` and commit them.

The builders read `terrain/sonny/` first, then `data/sonny/`.
