# Test data

Recorded Postpass answers and hand-written edge cases for the unit tests. No unit test talks to a
real server: the client tests serve these files from a local `FakeServer`, and the reader tests parse
them directly.

The data in `postpass/live/` is OpenStreetMap data, © OpenStreetMap contributors, available under the
Open Database License (ODbL) 1.0, <https://www.openstreetmap.org/copyright>. It is a handful of object
ids, kept only to test parsing.

## `postpass/live/`: recorded from the public Postpass (spike S1)

Recorded 2026-11-25 between 22:32 and 22:33 UTC from `https://postpass.geofabrik.de/api/interpreter`
(path `/api/interpreter`, not `/api/0.2/`). Ten requests in total, strictly one after another:

- `POST`, `Content-Type: application/x-www-form-urlencoded; charset=UTF-8`, `Accept: application/json`
- body `data=<the .sql file, URL-encoded>&options%5Bgeojson%5D=false`, the same format the plugin sends
- `User-Agent: josm-postpass-plugin-dev/0.1`

Each `NN-name.sql` is the exact `data` value sent: the user query wrapped by the plugin's id query
(`SELECT DISTINCT osm_type, osm_id FROM (\n<sql>\n) AS postpass_ids LIMIT 21`), with `{{bbox}}`
already expanded. The answer is next to it as `NN-name.json` (HTTP 200) or `NN-name.txt` (HTTP 400,
`text/plain; charset=utf-8`). Bodies are byte-for-byte as received; none needed trimming (all under 1 KB).

Areas: "Karlsruhe centre" is W 8.395, S 49.005, E 8.415, N 49.015; "Marktplatz" is
W 8.4030, S 49.0085, E 8.4055, N 49.0100 (Karlsruhe, about 180 m x 170 m).

| File | Inner query | Area | Answer |
|---|---|---|---|
| `01-default` | The plan's default query: `tags ? 'fixme'` on `postpass_pointlinepolygon` | Karlsruhe centre | 200, 21 nodes (the LIMIT) |
| `02-plain` | `SELECT osm_type, osm_id, tags, geom FROM postpass_point WHERE tags ? 'amenity'` | Marktplatz | 200, 21 nodes |
| `03-cte` | `WITH named AS MATERIALIZED (...) SELECT osm_type, osm_id, tags->>'name' AS name FROM named` | Marktplatz | 200, 21 nodes |
| `04-orderby-limit` | Amenity nodes with their own `ORDER BY osm_id DESC LIMIT 3` | Marktplatz | 200, 3 nodes (ids above 2^32) |
| `05-trailing-comment` | Buildings on `postpass_polygon`, ending in `-- buildings only` | Marktplatz | 200, 3 relations and 18 ways |
| `06-no-osm-type` | Selects `osm_id, tags` only | Marktplatz | 400 `pq: column "osm_type" does not exist` |
| `07-empty` | `tags ? 'postpass_s1_no_such_key'` | Marktplatz | 200, empty `result` |
| `08-runtime-error` | `(tags->>'amenity')::integer > 0` in the WHERE | Marktplatz | 400, the cast error twice (server duplicates runtime errors) |
| `09-select-star` | `SELECT * FROM postpass_pointlinepolygon WHERE tags ? 'amenity'` | Marktplatz | 200, 21 nodes |
| `10-union` | A parenthesised `UNION ALL` of points and polygons with its own `ORDER BY ... LIMIT 6` | Marktplatz | 200, 6 nodes |

To record again, send the `.sql` file as `data` in the format above, one request at a time, and
replace the `.json`/`.txt` file. The ids will drift as OSM changes; the tests only rely on the shapes
and on the ids that are in the files.

## `postpass/handmade/`: hand-written edge cases

Written by hand in the same layout as a live answer, for cases the live server does not produce on
demand: `node`/`way`/`relation` spelled out in any case, ids as strings, ids above 2^31, null, zero,
negative and garbage rows, duplicates, extra columns, unknown top-level keys, and a missing or empty
`timestamp`. They contain no real OSM data.
