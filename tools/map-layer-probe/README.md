# Map-layer probe (issue #111)

Measures what detailed-map layers cost on the watch before
implementing them (issue #112): payload ints, chunk count,
estimated watch memory, and drawn segment count, for synthetic
representative cases and for real elevation tiles.

Standard library only; no network access. Downloading a tile is
left to the caller so the tool never loops against a public
endpoint.

```sh
python3 tools/map-layer-probe/probe.py            # synthetic cases
python3 tools/map-layer-probe/probe.py \
  --gsi-png dem_png-14-x-y.png --zoom 14 --lat 35.625 \
  --crop-m 800 --tolerance-m 10                  # contours, 800 m box
python3 tools/map-layer-probe/probe.py \
  --terrarium-png terrarium-14-x-y.png --zoom 14 --lat 35.625
cd tools/map-layer-probe && python3 -m unittest test_probe -v
```

Elevation encodings:

- Terrain Tiles on AWS (terrarium PNG):
  `meters = R*256 + G + B/256 - 32768`, max zoom 15, source
  data is mostly SRTM/GMTED outside the US, so Japan is about
  30 m class even when the tile pixels are finer.
- GSI (国土地理院) `dem_png`: `x = R*65536 + G*256 + B`;
  `x < 2^23` is `x*0.01` m, `x == 2^23` is nodata,
  `x > 2^23` is `(x - 2^24)*0.01` m. Zoom up to 14, about
  10 m mesh in Japan. Attribution: 「国土地理院」/「地理院タイル」
  plus, because contours are processed data, 「加工して利用」.

Findings and the layer design are recorded in issue #111 and
reflected in issue #112. Headline: contours are feasible on the
Android side (marching squares over a cropped elevation grid,
simplify, cap by a shared point budget), but only with an
adaptive interval and a box clipped to what the watch shows;
a whole 2 km tile at 10 m interval is several thousand points
and does not fit the transfer budget.
