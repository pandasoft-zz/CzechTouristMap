// Entry point of the map style. It returns a MapLibre style object.
//
// Layer groups (used by the viewer to switch layers on and off):
//   base    - own base map (land cover, water, roads, labels)
//   relief  - hillshading from the elevation model
//   contours - contour lines
//   hiking  - KČT hiking routes
//   cycling - cycling routes
//
// Style variants (colours, widths, labels) are in style/themes/.

import { baseLayers, baseOverlayLayers } from './layers/base.mjs';
import { reliefLayers } from './layers/relief.mjs';
import { hikingLayers, cyclingLayers, cyclingLabelLayers } from './layers/routes.mjs';
import { labelLayers } from './layers/labels.mjs';
import { contourLayers, contourLabelLayers } from './layers/contours.mjs';
import { getTheme, THEMES, DEFAULT_THEME } from './themes/index.mjs';
import { nativeLayers } from './native.mjs';

// MapLibre places symbols from the top layer down, so upper layers win collisions.
// Route numbers go above road names and peaks, but below place names: a number repeats along
// its route and can move, a town name has only one place (e.g. Velké Meziříčí and route 5234).
function withPlacesOnTop(labels, routeLabels) {
  const i = labels.findIndex((l) => l['source-layer'] === 'places');
  return [...labels.slice(0, i), ...routeLabels, ...labels.slice(i)];
}

export const GROUPS =['base', 'relief', 'contours', 'hiking', 'cycling'];

export { THEMES, DEFAULT_THEME };

const ATTRIBUTION = '<a href="https://www.openstreetmap.org/copyright">© OpenStreetMap contributors</a>';

// Relief and contours: national models (ČÚZK, ÚGKK SR, BEV), Sonny's LiDAR DTM and Copernicus around them
// (relief/dem_sources.py, ADR 0009).
const TERRAIN_ATTRIBUTION = [
  '<a href="https://sonny.4lima.de/">© Sonny’s LiDAR DTM</a>',
  '<a href="https://geoportal.cuzk.gov.cz/">© ČÚZK</a>',
  '<a href="https://www.skgeodesy.sk/">© ÚGKK SR</a>',
  '<a href="https://data.bev.gv.at/">© BEV</a>',
  '<a href="https://dataspace.copernicus.eu/">© Copernicus DEM</a>',
].join(' ');

/**
 * Build the style.
 * @param {object} options
 * @param {string} options.tiles  URL of the dist/ folder (regions.json, <part>/*.pmtiles).
 * @param {string} options.glyphs Glyph URL template with {fontstack} and {range}.
 * @param {string} options.sprite Sprite base URL (without .json / .png), see tools/sprite.mjs.
 * @param {string} [options.variant] Style variant id from style/themes/ (default: "tourist").
 * @param {number} [options.reliefMaxzoom] Max zoom of relief.pmtiles (tools/regions.mjs reliefMaxzoom).
 *   MapLibre shows no hillshading where the source promises tiles that the file does not have.
 */
export function buildStyle({ tiles, glyphs, sprite, variant = DEFAULT_THEME, reliefMaxzoom = 13 }) {
  const t = getTheme(variant);
  return {
    version: 8,
    name: `Czech Tourist Map – ${t.name}`,
    metadata: { variant: t.id, 'tiles:url': tiles },
    glyphs,
    sprite,
    // Tiles come from the files of all parts (dist/<part>/<set>.pmtiles). The page registers the
    // "tiles" protocol (viewer/tiles.js) with the URL in metadata["tiles:url"].
    sources: {
      base: {
        type: 'vector',
        tiles: ['tiles://base/{z}/{x}/{y}'],
        maxzoom: 14,
        attribution: ATTRIBUTION,
      },
      routes: {
        type: 'vector',
        tiles: ['tiles://routes/{z}/{x}/{y}'],
        maxzoom: 14,
      },
      contours: {
        type: 'vector',
        tiles: ['tiles://contours/{z}/{x}/{y}'],
        minzoom: 11,
        maxzoom: 14,
        attribution: TERRAIN_ATTRIBUTION,
      },
      relief: {
        type: 'raster-dem',
        tiles: ['tiles://relief/{z}/{x}/{y}'],
        minzoom: 6,
        maxzoom: reliefMaxzoom,
        encoding: 'terrarium',
        attribution: TERRAIN_ATTRIBUTION,
        tileSize: 256,
      },
    },
    // Layers are split where MapLibre Native needs it (style/native.mjs).
    layers: nativeLayers([
      ...baseLayers(t),
      ...reliefLayers(t),
      ...contourLayers(t),
      ...baseOverlayLayers(t),
      ...cyclingLayers(t),
      ...hikingLayers(t),
      ...contourLabelLayers(t),
      ...withPlacesOnTop(labelLayers(t), cyclingLabelLayers(t)),
    ]),
  };
}
