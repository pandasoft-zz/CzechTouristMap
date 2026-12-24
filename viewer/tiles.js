// Tile routing for a map built in parts (dist/regions.json, see docs/adr/0004).
//
// Style sources use tile URLs like tiles://base/{z}/{x}/{y}. For each tile the protocol takes the
// parts whose bounds touch the tile and reads the tile from the first part file that has it.
// Neighbour parts overlap at their borders: a border tile exists in both files, each with the data of its
// own side. Vector tiles of all parts that have the tile are merged (layer by layer, duplicate features
// removed). A raster tile (relief) is taken from the first part, both have the same terrain there.
//
// Needs the PMTiles library as the global "pmtiles" (pmtiles.js).

// Extra degrees around the part bounds: the relief has a margin of tiles outside the area.
const MARGIN = 0.3;

function tileBounds(z, x, y) {
  const n = 2 ** z;
  const lon = (i) => (i / n) * 360 - 180;
  const lat = (j) => (Math.atan(Math.sinh(Math.PI * (1 - (2 * j) / n))) * 180) / Math.PI;
  return [lon(x), lat(y + 1), lon(x + 1), lat(y)];
}

// --- Merge of vector tiles (Mapbox Vector Tile, protobuf) ---

function readVarint(buf, pos) {
  let result = 0;
  let mul = 1;
  while (buf[pos] & 0x80) {
    result += (buf[pos++] & 0x7f) * mul;
    mul *= 128;
  }
  return [result + buf[pos++] * mul, pos];
}

// Fields of a protobuf message: [{ no, wire, value }]; value is a number or a Uint8Array.
function readFields(buf) {
  const fields = [];
  let pos = 0;
  while (pos < buf.length) {
    let tag;
    [tag, pos] = readVarint(buf, pos);
    const no = Math.floor(tag / 8);
    const wire = tag % 8;
    if (wire === 0) {
      let value;
      [value, pos] = readVarint(buf, pos);
      fields.push({ no, wire, value });
    } else if (wire === 2) {
      let len;
      [len, pos] = readVarint(buf, pos);
      fields.push({ no, wire, value: buf.subarray(pos, pos + len) });
      pos += len;
    } else {
      throw new Error(`Unsupported protobuf wire type ${wire}`);
    }
  }
  return fields;
}

function varintBytes(n) {
  const out = [];
  while (n >= 128) {
    out.push((n % 128) | 0x80);
    n = Math.floor(n / 128);
  }
  out.push(n);
  return out;
}

function packed(buf) {
  const out = [];
  let pos = 0;
  while (pos < buf.length) {
    let v;
    [v, pos] = readVarint(buf, pos);
    out.push(v);
  }
  return out;
}

class Writer {
  constructor() {
    this.parts = [];
  }

  varint(no, value) {
    this.parts.push(Uint8Array.from([...varintBytes(no * 8), ...varintBytes(value)]));
  }

  bytes(no, value) {
    this.parts.push(Uint8Array.from(varintBytes(no * 8 + 2)), Uint8Array.from(varintBytes(value.length)), value);
  }

  finish() {
    const out = new Uint8Array(this.parts.reduce((n, p) => n + p.length, 0));
    let pos = 0;
    for (const p of this.parts) {
      out.set(p, pos);
      pos += p.length;
    }
    return out;
  }
}

const decoder = new TextDecoder();
const encoder = new TextEncoder();
const latin1 = (bytes) => Array.from(bytes, (b) => String.fromCharCode(b)).join('');

/** Merge vector tiles: layers with the same name are joined, identical features are kept once. */
function mergeVectorTiles(tiles) {
  const layers = new Map();
  for (const tile of tiles) {
    for (const f of readFields(tile)) {
      if (f.no !== 3) {
        continue;
      }
      const src = { name: '', version: 2, extent: 4096, keys: [], values: [], features: [] };
      for (const lf of readFields(f.value)) {
        if (lf.no === 1) src.name = decoder.decode(lf.value);
        else if (lf.no === 2) src.features.push(lf.value);
        else if (lf.no === 3) src.keys.push(decoder.decode(lf.value));
        else if (lf.no === 4) src.values.push(latin1(lf.value));
        else if (lf.no === 5) src.extent = lf.value;
        else if (lf.no === 15) src.version = lf.value;
      }
      if (!layers.has(src.name)) {
        layers.set(src.name, {
          name: src.name, version: src.version, extent: src.extent,
          keys: new Map(), values: new Map(), seen: new Set(), features: [],
        });
      }
      const dst = layers.get(src.name);
      const index = (map, item) => {
        if (!map.has(item)) {
          map.set(item, map.size);
        }
        return map.get(item);
      };
      for (const raw of src.features) {
        const feature = readFields(raw);
        const tags = packed(feature.find((x) => x.no === 2)?.value ?? new Uint8Array());
        const geometry = feature.find((x) => x.no === 4)?.value ?? new Uint8Array();
        const type = feature.find((x) => x.no === 3)?.value ?? 0;
        const id = feature.find((x) => x.no === 1)?.value;
        const newTags = [];
        for (let i = 0; i + 1 < tags.length; i += 2) {
          newTags.push(index(dst.keys, src.keys[tags[i]]), index(dst.values, src.values[tags[i + 1]]));
        }
        // The same feature in two extracts has the same type, tags and geometry in the tile.
        const signature = `${type}|${newTags.join(',')}|${latin1(geometry)}`;
        if (!dst.seen.has(signature)) {
          dst.seen.add(signature);
          dst.features.push({ id, type, tags: newTags, geometry });
        }
      }
    }
  }
  const tile = new Writer();
  for (const layer of layers.values()) {
    const out = new Writer();
    out.bytes(1, encoder.encode(layer.name));
    for (const feature of layer.features) {
      const f = new Writer();
      if (feature.id !== undefined) f.varint(1, feature.id);
      if (feature.tags.length > 0) f.bytes(2, Uint8Array.from(feature.tags.flatMap(varintBytes)));
      f.varint(3, feature.type);
      f.bytes(4, feature.geometry);
      out.bytes(2, f.finish());
    }
    for (const key of layer.keys.keys()) out.bytes(3, encoder.encode(key));
    for (const value of layer.values.keys()) out.bytes(4, Uint8Array.from(value, (c) => c.charCodeAt(0)));
    out.varint(5, layer.extent);
    out.varint(15, layer.version);
    tile.bytes(3, out.finish());
  }
  return tile.finish();
}

function touches(a, b) {
  return a[0] - MARGIN <= b[2] && b[0] <= a[2] + MARGIN && a[1] - MARGIN <= b[3] && b[1] <= a[3] + MARGIN;
}

/**
 * Register the "tiles" protocol in MapLibre.
 * @param {object} maplibregl MapLibre module
 * @param {string} baseUrl    URL of the dist/ folder (with regions.json and <part>/<set>.pmtiles)
 * @returns {Promise<object>} the parsed regions.json
 */
export async function registerTiles(maplibregl, baseUrl) {
  const index = await fetch(`${baseUrl}/regions.json`).then((res) => {
    if (!res.ok) {
      throw new Error(`${baseUrl}/regions.json: ${res.status}. Run: node tools/czmap.mjs index`);
    }
    return res.json();
  });
  const archives = new Map();
  const archive = (part, set) => {
    const key = `${part.id}/${set}`;
    if (!archives.has(key)) {
      archives.set(key, new pmtiles.PMTiles(`${baseUrl}/${key}.pmtiles`));
    }
    return archives.get(key);
  };

  maplibregl.addProtocol('tiles', async (params, abort) => {
    const m = /^tiles:\/\/(\w+)\/(\d+)\/(\d+)\/(\d+)/.exec(params.url);
    if (!m) {
      throw new Error(`Invalid tile URL ${params.url}`);
    }
    const [set, z, x, y] = [m[1], Number(m[2]), Number(m[3]), Number(m[4])];
    const box = tileBounds(z, x, y);
    const found = [];
    for (const part of index.parts) {
      if (!part.sets.includes(set) || !touches(part.bounds, box)) {
        continue;
      }
      const tile = await archive(part, set).getZxy(z, x, y, abort.signal);
      if (!tile) {
        continue;
      }
      if (set === 'relief') {
        return { data: new Uint8Array(tile.data), cacheControl: tile.cacheControl, expires: tile.expires };
      }
      found.push(tile);
    }
    if (found.length === 1) {
      return { data: new Uint8Array(found[0].data), cacheControl: found[0].cacheControl, expires: found[0].expires };
    }
    if (found.length > 1) {
      return { data: mergeVectorTiles(found.map((t) => new Uint8Array(t.data))) };
    }
    // No part has the tile: an empty vector tile, or no raster tile.
    return { data: set === 'relief' ? null : new Uint8Array() };
  });
  return index;
}
