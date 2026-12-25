// Terrain data in OCI images (docs/publishing.md "Terrain images", ADR 0010).
//
//   heights-europe     Sonny's DTM tiles around all countries      -> data/sonny/europe/
//   heights-<country>  height chunks of the national terrain model -> data/dmr*/
//   terrain-<country>  relief and contours of all parts            -> dist/<part>/
//
// An image has only files, in the folder /data. regions/images.json pins every image by digest, so
// a commit of the repository always gives the same terrain.

import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { ROOT, DATA } from './paths.mjs';
import { loadCountries, partFiles } from './regions.mjs';

const PINS = path.join(ROOT, 'regions/images.json');
const REGISTRY = process.env.CZMAP_REGISTRY || 'ghcr.io/pandasoft-zz/czechtouristmap';
const SOURCE = 'https://github.com/pandasoft-zz/CzechTouristMap';

export const TERRAIN_SETS = ['relief', 'contours'];

// Sonny tiles in heights-europe (degrees, south-west corners): all countries of the map and the
// planned ones, with the area of their zoom 6 tiles.
const EUROPE = { west: 5, east: 25, south: 42, north: 55 };

/** National terrain models: fetch script and folder of the height chunks (ADR 0008, 0009). */
export const NATIONAL = {
  cz: { script: 'relief/fetch_dmr5g.py', dir: 'dmr5g' },
  sk: { script: 'relief/fetch_zbgis.py', dir: 'dmr-sk' },
  at: { script: 'relief/fetch_bev.py', dir: 'dmr-at' },
};

function docker(args, { capture = false, input } = {}) {
  console.log(`$ docker ${args.join(' ')}`);
  const stdio = [input === undefined ? 'ignore' : 'pipe', capture ? 'pipe' : 'inherit', 'inherit'];
  const result = spawnSync('docker', args, { cwd: ROOT, stdio, input, encoding: 'utf8' });
  if (result.error) {
    throw result.error;
  }
  if (result.status !== 0) {
    throw new Error(`docker ${args[0]} failed (${result.status})`);
  }
  return result.stdout?.trim();
}

/** Pinned images: { name: "registry/name:version@sha256:..." }. */
export function readPins() {
  return fs.existsSync(PINS) ? JSON.parse(fs.readFileSync(PINS, 'utf8')) : {};
}

/** Add pins to regions/images.json. */
export function writePins(pins) {
  const all = Object.entries({ ...readPins(), ...pins }).sort(([a], [b]) => a.localeCompare(b));
  fs.writeFileSync(PINS, `${JSON.stringify(Object.fromEntries(all), null, 2)}\n`);
}

// Like find_sonny in relief/dem_sources.py: terrain/sonny/ first, then data/sonny/.
function europeFiles() {
  const files = new Map();
  for (const root of [path.join(ROOT, 'terrain/sonny'), path.join(DATA, 'sonny')]) {
    for (const file of fs.existsSync(root) ? fs.readdirSync(root, { recursive: true }).sort() : []) {
      const m = /^N(\d{2})E(\d{3})\.zip$/.exec(path.basename(file));
      const [lat, lon] = m ? [Number(m[1]), Number(m[2])] : [];
      if (!m || lat < EUROPE.south || lat >= EUROPE.north || lon < EUROPE.west || lon >= EUROPE.east) {
        continue;
      }
      // A file of Git LFS that was not pulled is a small text file.
      if (!files.has(m[0]) && fs.statSync(path.join(root, file)).size > 1000) {
        files.set(m[0], path.join(root, file));
      }
    }
  }
  return files;
}

// Content of an image: [[path in /data, file on disk]].
function imageFiles(name) {
  const [kind, id] = name.split('-');
  if (name === 'heights-europe') {
    return [...europeFiles()];
  }
  const country = loadCountries().find((c) => c.id === id);
  if (kind === 'heights' && country && NATIONAL[id]) {
    const dir = path.join(DATA, NATIONAL[id].dir);
    const chunks = fs.existsSync(dir) ? fs.readdirSync(dir).filter((f) => /^\d+_\d+\.tif$/.test(f)) : [];
    return chunks.map((f) => [f, path.join(dir, f)]);
  }
  if (kind === 'terrain' && country) {
    return country.parts.flatMap((part) => TERRAIN_SETS.map((set) => {
      const file = partFiles(part).pmtiles(set);
      if (!fs.existsSync(file)) {
        throw new Error(`${file} is missing. Run: node tools/czmap.mjs build relief contours --part ${part.id}`);
      }
      return [`${part.id}/${set}.pmtiles`, file];
    }));
  }
  const countries = loadCountries().map((c) => c.id).join('|');
  throw new Error(`Unknown image ${name}. Images: heights-europe, heights-<${countries}>, terrain-<${countries}>`);
}

/**
 * Build an image from local files, push it and pin it. Needs "docker login" for the registry.
 * pinFile: also write only this pin to a file, for "czmap pin" in another CI job.
 */
export function pushImage(name, { version, pinFile }) {
  const files = imageFiles(name);
  if (files.length === 0) {
    throw new Error(`${name}: no files in data/`);
  }
  fs.mkdirSync(path.join(DATA, 'tmp'), { recursive: true });
  const context = fs.mkdtempSync(path.join(DATA, 'tmp', 'image-'));
  try {
    for (const [target, file] of files) {
      const link = path.join(context, 'data', target);
      fs.mkdirSync(path.dirname(link), { recursive: true });
      fs.linkSync(file, link); // no copy: the files are large
    }
    // One layer per part, so a changed part does not upload the other parts again.
    const dirs = new Set(files.map(([target]) => (target.includes('/') ? `${target.split('/')[0]}/` : '')));
    const dockerfile = [
      'FROM scratch',
      `LABEL org.opencontainers.image.source=${SOURCE}`,
      `LABEL org.opencontainers.image.version=${version}`,
      ...[...dirs].map((dir) => `COPY data/${dir} /data/${dir}`),
    ];
    const tag = `${REGISTRY}/${name}:${version}`;
    const metadata = path.join(context, 'metadata.json');
    docker(['buildx', 'build', '--push', '--provenance=false', '--platform=linux/amd64',
      `--metadata-file=${metadata}`, '-t', tag, '-f', '-', context], { input: `${dockerfile.join('\n')}\n` });
    const digest = JSON.parse(fs.readFileSync(metadata, 'utf8'))['containerimage.digest'];
    const pin = { [name]: `${tag}@${digest}` };
    writePins(pin);
    if (pinFile) {
      fs.writeFileSync(pinFile, JSON.stringify(pin));
    }
    console.log(`${name}: ${files.length} files, pinned ${tag}@${digest}`);
  } finally {
    fs.rmSync(context, { recursive: true, force: true });
  }
}

// Copy a file or a folder of a pinned image to a folder.
function copyFromImage(ref, paths) {
  // The image has no command. "docker create" needs one, but it never runs.
  const id = docker(['create', '--platform=linux/amd64', ref, 'none'], { capture: true });
  try {
    for (const [from, to] of paths) {
      fs.mkdirSync(path.dirname(to), { recursive: true });
      docker(['cp', '-q', `${id}:/data/${from}`, to]);
    }
  } finally {
    docker(['rm', id], { capture: true });
  }
}

/** Relief and contours of a country from its image. Returns false when no image is pinned. */
export function pullTerrain(country, parts, { force }) {
  const ref = readPins()[`terrain-${country}`];
  if (!ref) {
    return false;
  }
  const wanted = parts.flatMap((part) => TERRAIN_SETS.map((set) => [part, set]))
    .filter(([part, set]) => {
      const keep = fs.existsSync(partFiles(part).pmtiles(set)) && !force;
      if (keep) {
        console.log(`${part.id}/${set}: in dist/, kept`);
      }
      return !keep;
    });
  if (wanted.length > 0) {
    copyFromImage(ref, wanted.map(([part, set]) => [`${part.id}/${set}.pmtiles`, `${partFiles(part).pmtiles(set)}.download`]));
    for (const [part, set] of wanted) {
      const file = partFiles(part).pmtiles(set);
      fs.renameSync(`${file}.download`, file);
      console.log(`${part.id}/${set}: ${(fs.statSync(file).size / 1e6).toFixed(1)} MB from ${ref}`);
    }
  }
  return true;
}

/** Heights of all countries (a relief also needs its neighbours) and Sonny's tiles into data/. */
export function pullHeights({ force }) {
  const pins = readPins();
  const targets = [['heights-europe', path.join(DATA, 'sonny/europe')],
    ...loadCountries().filter((c) => NATIONAL[c.id])
      .map((c) => [`heights-${c.id}`, path.join(DATA, NATIONAL[c.id].dir)])];
  for (const [name, dir] of targets) {
    if (!pins[name]) {
      console.warn(`${name}: no image in regions/images.json, skipped`);
    } else if (fs.existsSync(dir) && fs.readdirSync(dir).length > 0 && !force) {
      console.log(`${name}: ${path.relative(ROOT, dir)} has files, kept`);
    } else {
      fs.mkdirSync(dir, { recursive: true });
      copyFromImage(pins[name], [['.', dir]]);
      console.log(`${name}: ${fs.readdirSync(dir).length} files from ${pins[name]}`);
    }
  }
}
