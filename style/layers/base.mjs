// Base map layers: land cover, water, boundaries, buildings, roads and railways.
// Labels are in labels.mjs, so they stay on top of the route overlays.

import { width, linear, matchKind, cliffImage, noAccessImage, protectedKinds } from '../theme.mjs';

const SOURCE = 'base';
const group = { group: 'base' };

// Width per road kind at a few zoom stops.
// Each row: zoom -> { kind: width in px }.
const ROAD_WIDTH = {
  6: { motorway: 1.2, trunk: 1, primary: 0.8 },
  9: { motorway: 2, trunk: 1.8, primary: 1.5, secondary: 1.1, tertiary: 0.8 },
  12: { motorway: 3.5, trunk: 3.2, primary: 3, secondary: 2.6, tertiary: 2.2, minor: 1.4, pedestrian: 1, service: 0.8, raceway: 1.4, raceway_small: 0.4 },
  14: { motorway: 6, trunk: 5.5, primary: 5, secondary: 4.5, tertiary: 4, minor: 3, pedestrian: 2.5, service: 1.8, raceway: 3.5, raceway_small: 1 },
  17: { motorway: 18, trunk: 16, primary: 15, secondary: 13, tertiary: 12, minor: 10, pedestrian: 8, service: 6, raceway: 14, raceway_small: 5 },
};
// From zoom 17 roads keep about their real width in metres: the width doubles with each zoom level,
// as on mapy.cz. At zoom 17 a minor street is about 9 m wide.
for (const zoom of [18, 19, 20]) {
  ROAD_WIDTH[zoom] = Object.fromEntries(Object.entries(ROAD_WIDTH[17]).map(([k, w]) => [k, w * 2 ** (zoom - 17)]));
}

// Width stops above zoom 17 for ways with a real width: the zoom 17 width doubles per zoom level.
// f maps a width to the value for the stop (for example a data expression).
const grow = (w17, f = (w) => w) => [18, f(w17 * 2), 19, f(w17 * 4), 20, f(w17 * 8)];

function roadWidth(t, extra = 0, scale = 1) {
  const factor = t.road.widthFactor;
  const stops = [];
  for (const [zoom, widths] of Object.entries(ROAD_WIDTH)) {
    const scaled = Object.fromEntries(Object.entries(widths)
      .map(([k, w]) => [k, w * (factor[k] ?? 1) * scale + extra]));
    stops.push(Number(zoom), matchKind(scaled, 0));
  }
  return ['interpolate', ['exponential', 1.5], ['zoom'], ...stops];
}

// Small helpers for "value by kind" inside zoom interpolations.
const river = (big, small) => ['match', ['get', 'kind'], 'river', big, small];

const PAVED = ['motorway', 'trunk', 'primary', 'secondary', 'tertiary', 'minor', 'pedestrian', 'service',
  'raceway', 'raceway_small'];

// Areas with their own surface, drawn above the relief: squares, airport aprons, platforms.
const SURFACES = ['pedestrian', 'apron', 'platform'];

// Real width in px of a way with the attribute "width" in metres, times scale, plus extra px.
// At latitude 49.8 one px is about 50500 / 2^zoom metres; base 2 keeps the width exact between the stops.
const PX_PER_METRE_Z10 = 2 ** 10 / 50500;
function metricWidth(minWidth, extra = 0) {
  const at = (zoom) => ['+', ['*', ['get', 'width'], PX_PER_METRE_Z10 * 2 ** (zoom - 10)], extra];
  return ['interpolate', ['exponential', 2], ['zoom'], 10, ['max', minWidth, at(10)], 20, at(20)];
}

const widthByKind = (values) => Object.fromEntries(Object.entries(values).map(([kind, v]) => [kind, v.width]));

// Value per protected area kind from the theme, e.g. protectedValue(t, 'color').
function protectedValue(t, key, literal = false) {
  const wrap = (v) => (literal ? ['literal', v] : v);
  const kinds = Object.entries(protectedKinds(t));
  const values = Object.fromEntries(kinds.map(([kind, p]) => [kind, wrap(p[key] ?? 0)]));
  return matchKind(values, wrap(t.protected.landscape[key] ?? 0));
}

// Marked crossings: light stripes, each with a thin dark outline (no source). All lengths are in widths of the
// stripe layer. The tiles make each crossing as long as a whole number of stripes: 5, on service roads 2
// (LENGTH in CrossingClip.java): change both together.
// The outline is a second dashed line below, wider and with longer dashes. Dash lengths are in widths of the own
// line, so they are divided by the scale of the layer. The stripes start one outline later than the line.
const CROSSING = { width: 7, stripe: 0.18, gap: 0.27, outline: 0.06 };
// Scale in which the stripes fill the width of the road. The road kind is in "over"; service roads have 1.
const CROSSING_SCALE = { motorway: 0.88, trunk: 0.84, primary: 0.92, secondary: 0.86, tertiary: 0.8, minor: 0.8 };
const crossingWidth = (w) => matchKind(
  Object.fromEntries(Object.entries(CROSSING_SCALE).map(([kind, scale]) => [kind, w * scale])), w, 'over');
const crossingScale = (part) => (part === 'outline' ? 1 + 2 * CROSSING.outline : 1);
function crossingDash(part) {
  const { stripe, gap, outline } = CROSSING;
  const dash = part === 'outline' ? [stripe + 2 * outline, gap - 2 * outline] : [0, outline, stripe, gap - outline];
  return dash.map((v) => Number((v / crossingScale(part)).toFixed(4)));
}

function roadLayers(t, structure) {
  const filterStructure = structure === 'surface'
    ? ['all', ['!', ['has', 'tunnel']], ['!', ['has', 'bridge']]]
    : ['has', structure];
  const id = (name) => `${structure}-${name}`;
  const isTunnel = structure === 'tunnel';
  // Surface pedestrian streets are drawn under the buildings (pedestrian-street), not here.
  const kinds = structure === 'surface' ? PAVED.filter((k) => k !== 'pedestrian') : PAVED;
  const paved = ['all', filterStructure, ['in', ['get', 'kind'], ['literal', kinds]]];
  const isBridge = structure === 'bridge';
  // Bridges get their own thin outline instead of the road casing. Butt caps keep it off the road
  // that continues past the bridge ends.
  const casingExtra = isBridge ? t.road.bridge.width : t.road.casingExtra;
  const { track, path, pavedPath, cycleway, crossing } = t.road;
  const isPavedPath = ['all', filterStructure, ['any', ['==', ['get', 'kind'], 'steps'],
    ['all', ['in', ['get', 'kind'], ['literal', ['path', 'cycleway']]], ['has', 'paved']]]];
  const cyclewayWide = (w) => ['*', w, ['match', ['get', 'kind'], 'cycleway', 1.4, 1]];

  const layers = [
    {
      id: id('road-casing'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: paved,
      layout: { 'line-cap': isTunnel || isBridge ? 'butt' : 'round', 'line-join': 'round' },
      paint: {
        'line-color': isBridge ? t.road.bridge.color : matchKind(t.road.casing, '#808080'),
        'line-width': roadWidth(t, casingExtra),
        'line-opacity': ['step', ['zoom'], 0, 9, isTunnel ? 0.4 : (isBridge ? t.road.bridge.opacity : 1)],
        ...(isTunnel ? { 'line-dasharray': [1, 0.6] } : {}),
      },
      metadata: group,
    },
    // Bridges of tracks and paths: a light deck with a thin outline under the dashed line,
    // because these ways have no fill that would cover the middle of the outline.
    ...(isBridge ? [['casing', t.road.bridge.color, t.road.bridge.width], ['deck', t.background, 0]]
      .map(([name, color, extra]) => ({
        id: id(`minor-${name}`),
        type: 'line',
        source: SOURCE,
        'source-layer': 'roads',
        filter: ['all', filterStructure, ['in', ['get', 'kind'], ['literal', ['track', 'path', 'cycleway', 'steps']]]],
        minzoom: 14,
        layout: { 'line-cap': 'butt', 'line-join': 'round' },
        paint: {
          'line-color': color,
          // no source
          'line-width': width(14, 3 + extra, 17, 6 + extra, ...grow(6, (w) => w + extra)),
          'line-opacity': name === 'casing' ? t.road.bridge.opacity : 1,
        },
        metadata: group,
      })) : []),
    // Underpasses of tracks and paths: two thin walls along the line, so a short passage under a railway
    // or a road is easy to find.
    ...(isTunnel ? [{
      id: id('minor-casing'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', filterStructure, ['in', ['get', 'kind'], ['literal', ['track', 'path', 'cycleway', 'steps']]]],
      minzoom: 14,
      layout: { 'line-cap': 'butt', 'line-join': 'round' },
      paint: {
        'line-color': t.road.underpass.color,
        // no source
        'line-width': width(14, 0.8, 17, 1.5),
        'line-gap-width': width(14, 3, 17, 7, ...grow(7)),
      },
      metadata: group,
    }] : []),
    {
      id: id('track'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', filterStructure, ['==', ['get', 'kind'], 'track']],
      layout: { 'line-join': 'round' },
      paint: {
        'line-color': track.color,
        'line-width': width(12, 0.7, 14, 1.3, 17, 2.5),
        'line-dasharray': ['match', ['get', 'grade'], [1, 2], ['literal', track.dashGraded], ['literal', track.dash]],
        'line-opacity': isTunnel ? 0.8 : 1,
      },
      metadata: group,
    },
    // Paved paths and cycleways (paved=1, z14+) and steps: white with an edge, like a small street.
    // Paved cycleways are wider and have the cycleway colour as the edge, so they stay visible
    // under the cycling routes. Widths: no source.
    ...[
      ['casing', matchKind({ cycleway: cycleway.color }, pavedPath.casing), 1.2, 2.4, 5.2],
      ['fill', pavedPath.fill, 0.3, 1.2, 3.4],
    ].map(([name, color, w14, w15, w17]) => ({
      id: id(`paved-path-${name}`),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: isPavedPath,
      minzoom: 14,
      layout: { 'line-cap': 'round', 'line-join': 'round' },
      paint: {
        'line-color': color,
        'line-width': width(14, cyclewayWide(w14), 15, cyclewayWide(w15), 17, cyclewayWide(w17),
          ...grow(w17, cyclewayWide)),
        'line-opacity': isTunnel ? 0.5 : 1,
      },
      metadata: group,
    })),
    {
      // Cross bars of steps over the white fill, like a ladder. Dash lengths are in line widths.
      id: id('steps'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', filterStructure, ['==', ['get', 'kind'], 'steps']],
      minzoom: 14,
      layout: { 'line-cap': 'butt', 'line-join': 'round' },
      paint: {
        'line-color': t.road.steps.color,
        'line-width': width(14, 0.3, 15, 1.2, 17, 3.4, ...grow(3.4)),
        'line-dasharray': [0.35, 0.45],
        'line-opacity': isTunnel ? 0.5 : 1,
      },
      metadata: group,
    },
    {
      id: id('path'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', filterStructure, ['in', ['get', 'kind'], ['literal', ['path', 'cycleway']]],
        ['!', ['has', 'paved']]],
      paint: {
        'line-color': matchKind({ cycleway: cycleway.color }, path.color),
        'line-width': width(13, 0.6, 15, 1, 17, 1.6),
        'line-dasharray': ['match', ['get', 'kind'], 'cycleway', ['literal', cycleway.dash], ['literal', path.dash]],
        'line-opacity': isTunnel ? 0.8 : 1,
      },
      metadata: group,
    },
    {
      // Crosses over tracks and paths without access on foot.
      id: id('noaccess'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', filterStructure, ['==', ['get', 'access'], 'no']],
      minzoom: t.road.noAccess.minzoom,
      paint: {
        'line-pattern': noAccessImage(t.road.noAccess.color),
        // The pattern is 8 px high. MapLibre stretches the pattern height to the line width but keeps
        // its length, so the width stays 8 px and the crosses keep their shape.
        'line-width': 8,
        'line-opacity': isTunnel ? 0.5 : 1,
      },
      metadata: group,
    },
    {
      id: id('road'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: paved,
      layout: { 'line-cap': isTunnel ? 'butt' : 'round', 'line-join': 'round' },
      paint: {
        'line-color': matchKind(t.road.fill, '#FFFFFF'),
        'line-width': roadWidth(t),
        'line-opacity': isTunnel ? 0.6 : 1,
      },
      metadata: group,
    },
    // Marked pedestrian crossings: stripes along the road, straight on the road fill. The tiles put the
    // crossing straight across the road (CrossingClip.java).
    // Dash lengths are in line widths, so the stripes keep their real size from zoom 17 (no source).
    ...(isTunnel ? [] : [['crossing-outline', 'outline', crossing.outline], ['crossing', 'stripe', crossing.color]]
      .map(([name, part, color]) => ({
        id: id(name),
        type: 'line',
        source: SOURCE,
        'source-layer': 'roads',
        filter: ['all', filterStructure, ['==', ['get', 'kind'], 'crossing']],
        minzoom: crossing.minzoom,
        layout: { 'line-cap': 'butt' },
        paint: {
          'line-color': color,
          'line-width': width(17, crossingWidth(CROSSING.width * crossingScale(part)),
            ...grow(CROSSING.width * crossingScale(part), crossingWidth)),
          'line-dasharray': crossingDash(part),
        },
        metadata: group,
      }))),
  ];

  if (t.road.centreLine) {
    layers.push({
      id: id('road-centre'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', filterStructure, ['in', ['get', 'kind'], ['literal', ['motorway', 'trunk']]],
        ['!', ['has', 'link']]],
      minzoom: 12,
      paint: {
        'line-color': t.road.centreLine,
        'line-width': linear(12, 0.5, 17, 1.2),
        'line-opacity': isTunnel ? 0.5 : 1,
      },
      metadata: group,
    });
  }

  const isService = ['has', 'service'];
  const kindIs = (kind) => ['==', ['get', 'kind'], kind];
  // Main lines: thin dark line with light dashes. Sidings and yard tracks (service): thinner and
  // lighter, so large stations do not become a dark block. Narrow gauge: thin line.
  const railWidth = ['case', isService, 0.6, kindIs('narrow'), 0.7, 1];
  layers.push(
    {
      id: id('rail'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'rail',
      filter: ['all', filterStructure, ['!=', ['get', 'kind'], 'tram']],
      paint: {
        'line-color': t.rail.color,
        'line-width': width(8, ['*', railWidth, 0.6], 12, ['*', railWidth, 1.2], 16, ['*', railWidth, 2.4]),
        'line-opacity': isTunnel ? 0.35 : ['case', isService, t.rail.serviceOpacity, 1],
        ...(isTunnel ? { 'line-dasharray': [2, 2] } : {}),
      },
      metadata: group,
    },
    {
      id: id('rail-dash'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'rail',
      filter: ['all', filterStructure, kindIs('rail'), ['!', isService]],
      minzoom: 13,
      paint: {
        'line-color': t.rail.ties,
        'line-width': width(13, 0.5, 16, 1.2),
        'line-dasharray': [4, 4],
        'line-opacity': isTunnel ? 0 : 1,
      },
      metadata: group,
    },
    // Tram: a thin line with small cross ties. The ties are short dashes on a wider line.
    {
      id: id('tram'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'rail',
      filter: ['all', filterStructure, kindIs('tram')],
      paint: {
        'line-color': t.rail.tram,
        // Stronger at large zoom, so trams stay visible on the wide white streets (no source).
        'line-width': width(13, 0.5, 15, 0.9, 17, 1.6, 19, 2.2),
        'line-opacity': isTunnel ? 0.35 : 0.9,
      },
      metadata: group,
    },
    {
      id: id('tram-ties'),
      type: 'line',
      source: SOURCE,
      'source-layer': 'rail',
      filter: ['all', filterStructure, kindIs('tram')],
      minzoom: 15,
      paint: {
        'line-color': t.rail.tram,
        'line-width': width(15, 3, 17, 6, 19, 8),
        'line-dasharray': [0.15, 4],
        'line-opacity': isTunnel ? 0 : 0.8,
      },
      metadata: group,
    },
  );
  return layers;
}

export function baseLayers(t) {
  return [
    {
      id: 'background',
      type: 'background',
      paint: { 'background-color': t.background },
      metadata: group,
    },
    {
      id: 'landcover',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'landcover',
      // Pedestrian areas, aprons and platforms are drawn above the relief (surface areas below).
      filter: ['!', ['in', ['get', 'kind'], ['literal', SURFACES]]],
      paint: {
        'fill-color': ['case',
          ['==', ['get', 'leaf'], 'needle'], t.landcover.forestNeedle,
          matchKind(t.landcover, t.background)],
        'fill-antialias': false,
      },
      metadata: group,
    },
    {
      id: 'protected-fill',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'protected',
      paint: {
        'fill-color': protectedValue(t, 'color'),
        'fill-opacity': protectedValue(t, 'fill'),
      },
      metadata: group,
    },
  ];
}

// Water, boundaries, buildings and roads. They are drawn above the relief.
export function baseOverlayLayers(t) {
  const { bandWidth } = t.protected;
  // Band width (or offset, with half = 0.5) by zoom, times the band scale of the kind.
  const bandStops = (half) => ['interpolate', ['exponential', 1.6], ['zoom'],
    ...bandWidth.flatMap((v, i) => (i % 2 ? [['*', v * half, protectedValue(t, 'bandScale')]] : [v]))];
  // Small reserves only from zoom 12, so they do not look like tracks.
  const protectedFilter = ['any', ['!=', ['get', 'kind'], 'reserve'], ['>=', ['zoom'], 12]];
  return [
    // Waterways are drawn under the water areas: where a river has an area, the centre line is hidden.
    {
      id: 'waterway',
      type: 'line',
      source: SOURCE,
      'source-layer': 'waterway',
      filter: ['!', ['has', 'tunnel']],
      layout: { 'line-cap': 'round', 'line-join': 'round' },
      paint: {
        'line-color': river(t.water.line, t.water.lineSmall),
        'line-width': width(
          8, river(0.8, 0),
          12, river(1.8, 0.5),
          14, river(2.6, 0.9),
          17, river(5, 2),
        ),
        'line-dasharray': ['case', ['has', 'intermittent'], ['literal', [3, 2]], ['literal', [1, 0]]],
      },
      metadata: group,
    },
    {
      id: 'water',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'water',
      paint: {
        'fill-color': t.water.fill,
        // The outline is only drawn from zoom 12; at low zoom it makes small lakes look jagged.
        ...(t.water.outline ? { 'fill-outline-color': ['step', ['zoom'], t.water.fill, 12, t.water.outline] } : {}),
      },
      metadata: group,
    },
    // Cliffs and banks (line pattern from the sprite). The ticks point to the lower side.
    {
      id: 'cliffs',
      type: 'line',
      source: SOURCE,
      'source-layer': 'cliffs',
      minzoom: 13,
      layout: { 'line-join': 'round' },
      paint: {
        'line-pattern': matchKind(
          Object.fromEntries(Object.entries(t.cliff).map(([kind, c]) => [kind, cliffImage(c.color)])),
          cliffImage(t.cliff.bank.color),
        ),
        // The pattern is 10 px high; the line width scales it.
        'line-width': ['interpolate', ['linear'], ['zoom'],
          13, ['*', 6, matchKind(widthByKind(t.cliff), 1)],
          16, ['*', 10, matchKind(widthByKind(t.cliff), 1)],
          18, ['*', 14, matchKind(widthByKind(t.cliff), 1)]],
      },
      metadata: group,
    },
    {
      // Band on the inner side. Outer rings of vector tile polygons are clockwise, holes
      // counter-clockwise, so a positive offset (right of the line direction) is always inside.
      id: 'protected-band',
      type: 'line',
      source: SOURCE,
      'source-layer': 'protected',
      filter: protectedFilter,
      paint: {
        'line-color': protectedValue(t, 'color'),
        'line-width': bandStops(1),
        'line-offset': bandStops(0.5),
        'line-opacity': protectedValue(t, 'band'),
      },
      metadata: group,
    },
    {
      id: 'protected-line',
      type: 'line',
      source: SOURCE,
      'source-layer': 'protected',
      filter: protectedFilter,
      paint: {
        'line-color': protectedValue(t, 'color'),
        'line-width': width(7, 0.8, 12, 1.5, 16, 3),
        'line-opacity': protectedValue(t, 'opacity'),
        'line-dasharray': protectedValue(t, 'dash', true),
      },
      metadata: group,
    },
    {
      id: 'boundary-region',
      type: 'line',
      source: SOURCE,
      'source-layer': 'boundaries',
      filter: ['==', ['get', 'level'], 6],
      paint: {
        'line-color': t.boundary.region.color,
        'line-width': width(...t.boundary.region.width),
        'line-dasharray': t.boundary.region.dash,
      },
      metadata: group,
    },
    ...(t.boundary.country.glow ? [{
      id: 'boundary-country-glow',
      type: 'line',
      source: SOURCE,
      'source-layer': 'boundaries',
      filter: ['==', ['get', 'level'], 2],
      paint: {
        'line-color': t.boundary.country.color,
        'line-width': width(5, 3, 12, 8, 16, 14),
        'line-opacity': t.boundary.country.glow,
      },
      metadata: group,
    }] : []),
    {
      id: 'boundary-country',
      type: 'line',
      source: SOURCE,
      'source-layer': 'boundaries',
      filter: ['==', ['get', 'level'], 2],
      paint: {
        'line-color': t.boundary.country.color,
        'line-width': width(...t.boundary.country.width),
        'line-dasharray': t.boundary.country.dash,
      },
      metadata: group,
    },
    {
      id: 'apron',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'landcover',
      filter: ['==', ['get', 'kind'], 'apron'],
      paint: { 'fill-color': t.aeroway.apron },
      metadata: group,
    },
    // Taxiways under runways, both to scale. Paved ones have a thin edge; grass runways are green.
    ...['taxiway', 'runway'].flatMap((kind) => [['casing', 1.2], ['fill', 0]].map(([part, extra]) => ({
      id: part === 'fill' ? kind : `${kind}-casing`,
      type: 'line',
      source: SOURCE,
      'source-layer': 'aeroways',
      filter: ['==', ['get', 'kind'], kind],
      layout: { 'line-cap': 'butt', 'line-join': 'round' },
      paint: {
        'line-color': part === 'casing' ? t.aeroway.casing
          : ['case', ['has', 'unpaved'], t.aeroway.unpaved, t.aeroway[kind]],
        'line-width': metricWidth(kind === 'runway' ? 1.5 : 0.5, extra),
      },
      metadata: group,
    }))),
    {
      id: 'pedestrian-area',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'landcover',
      filter: ['==', ['get', 'kind'], 'pedestrian'],
      paint: { 'fill-color': t.landcover.pedestrian },
      metadata: group,
    },
    // Pedestrian streets on the surface: under the buildings, so building outlines stay sharp.
    {
      id: 'pedestrian-street',
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      filter: ['all', ['==', ['get', 'kind'], 'pedestrian'], ['!', ['has', 'tunnel']], ['!', ['has', 'bridge']]],
      layout: { 'line-cap': 'round', 'line-join': 'round' },
      paint: {
        'line-color': t.road.fill.pedestrian,
        'line-width': roadWidth(t),
      },
      metadata: group,
    },
    // Platforms and bus station islands: areas with an edge, or lines (z14+).
    {
      id: 'platform-area',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'landcover',
      minzoom: 15,
      filter: ['==', ['get', 'kind'], 'platform'],
      paint: { 'fill-color': t.platform.fill, 'fill-outline-color': t.platform.casing },
      metadata: group,
    },
    ...[['casing', t.platform.casing, 1], ['fill', t.platform.fill, 0]].map(([part, color, extra]) => ({
      id: `platform-line-${part}`,
      type: 'line',
      source: SOURCE,
      'source-layer': 'roads',
      minzoom: 15,
      filter: ['==', ['get', 'kind'], 'platform'],
      layout: { 'line-cap': 'butt', 'line-join': 'round' },
      paint: {
        'line-color': color,
        // no source
        'line-width': width(15, 1.2 + extra, 17, 4 + extra, ...grow(4, (w) => w + extra)),
      },
      metadata: group,
    })),
    {
      id: 'buildings',
      type: 'fill',
      source: SOURCE,
      'source-layer': 'buildings',
      minzoom: t.building.minzoom,
      paint: {
        'fill-color': t.building.fill,
        'fill-outline-color': t.building.outline,
        'fill-opacity': linear(t.building.minzoom, 0.6, t.building.minzoom + 2, 1),
      },
      metadata: group,
    },
    ...roadLayers(t, 'tunnel'),
    ...roadLayers(t, 'surface'),
    ...roadLayers(t, 'bridge'),
  ];
}
