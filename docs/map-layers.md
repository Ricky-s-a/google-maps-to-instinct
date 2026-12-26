# Detailed map and layer selection (issue #112)

Layer selection lives on the phone (Android "Map layers"
button). The phone generates only the selected layers and sends
the result; the watch never holds every layer, so changing the
selection takes effect on the next send (a re-send, at most
3 chunks). The default selection is roads & trails only, which
is exactly the pre-#112 display.

## Layers and sources

| Layer | Source | Watch style |
|---|---|---|
| Roads & trails | OSM `highway` (Overpass) | solid 1px |
| Contours | Elevation tiles (below), marching squares on the phone | dotted |
| Railway | OSM `railway` | solid 2px |
| Rivers & streams | OSM `waterway` (seasonal `intermittent` included) | dashed |
| Forest & water outline | OSM `natural=wood/water`, `landuse=forest` ways, outline only, no fill | short dash |
| Peaks, huts & water | OSM nodes `natural=peak`, `tourism=alpine_hut/hut`, `amenity=drinking_water` | triangle / square / ringed dot |
| Cliffs | OSM `natural=cliff` | solid short lines |
| Lifts | OSM `aerialway` | long dash |

Stacking order (bottom first): contours, forest/water
outlines, waterways, roads/trails, railway/lifts/cliffs, point
markers, Google route line, current position. Layers are told
apart by line style and marker shape, never by colour
(176px monochrome).

Google-derived data is limited to the route line and the
destination. Google map data itself (road network, features,
tiles) is never extracted, stored, or redrawn; the underlay is
OSM and the contours come from elevation tiles.

## Contours

Generated on the phone (`ContourGenerator`): elevation tiles
for the display box (1600 m for the surrounding map, issue
#113 wide coverage, so the adaptive interval is 50 m there;
the route bounding box clamped to 800-1600 m for a route), marching
squares, chaining, simplification at 10 m tolerance. Japan
uses the GSI `dem_png` tiles first; elsewhere Terrain Tiles
(terrarium) on AWS are the fallback. Both are key-less; no own
server (ADR-0006). Interval adapts to relief and extent:
20 m by default, 50 m for relief over 400 m or a box over
1200 m, 10 m only for a narrow box with modest relief. Flat
ground correctly yields no contours. A tile failure degrades
to no contours with the reason in the status text; the route
or map is still sent. Debug mock shares use recorded
responses only and do not fetch contour tiles.

Measured basis (issue #111): Takao 800 m box, 20 m interval,
455 points (GSI) / 302 points (terrarium) after simplification.

## Point budget

All layers together share 600 points and at most 3 chunks by
default (issue #111: watch memory is not the limit; transfer
time and 300-400 drawn segments are). Long lines are split
before capping so they thin instead of dropping whole. Point
markers and roads survive before contours/forest. When
contours are selected, the other layers are capped to half the
budget first so contours are not crowded out in dense areas
(roads 300 + contours 300 split). The encoder also drops
lowest-priority lines to keep a layer transfer within
3 chunks when the route leaves room.

## Protocol version 4

A transfer with any non-road layer uses protocol version 4:
the stream gains one layer-kind int per line after the line
lengths (`roadLengths..., roadKinds..., routeXY..., roadXY...`;
kinds 0 road, 1 contour, 2 forest/water outline, 3 waterway,
4 railway, 5 lift, 6 cliff, 7 peak, 8 hut, 9 drinking water;
kinds 7-9 are 1-point markers). Road-only transfers keep the
exact version 3 stream and chunk version, so the pre-#112
display is unchanged. An older watch rejects version 4 chunks
by version, so update the watch app first (as with v3). The
new watch accepts versions 1-4 and echoes the version in
acknowledgements. Nothing here is persisted on the watch
beyond the received stream in memory; if offline storage is
added later (#70), `Application.Storage` values must be split
to 8 KB or less and limited to OSM/elevation-derived data and
route coordinates within their restrictions.

## Attribution

Shown on the phone under the entry buttons and in the README;
the watch shows `(c)OSM` whenever map linework is present.

- OpenStreetMap: © OpenStreetMap contributors, ODbL.
- Contours in Japan: Geospatial Information Authority of
  Japan (GSI) elevation tiles, processed for display
  (https://maps.gsi.go.jp/development/ichiran.html).
- Contours elsewhere: Terrain Tiles on AWS, processed for
  display (https://registry.opendata.aws/terrain-tiles/);
  underlying data attribution follows that dataset.
- Route and destination: Google (see #68 for the policy).

## Real-device checklist (not covered by simulator/unit tests)

- Draw time and battery with 300-400 segments on the watch.
- BLE transfer time for a full 3-chunk layer transfer.
- Android real-device elevation-tile fetch + contour
  generation time (urban and mountain), and GSI/terrarium
  tile availability on the actual network.
- 176px monochrome readability outdoors (simulator screenshot
  is the indoor proxy).
- Layer toggle round trip: select, send, deselect, re-send,
  confirm the layer disappears on the watch.
