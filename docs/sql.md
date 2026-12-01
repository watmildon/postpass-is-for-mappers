# Writing SQL queries

Most queries can be written in Overpass QL, which the plugin translates for you (see the
[README](../README.md#writing-queries)). SQL is for what Overpass QL cannot say: joins, geometry
functions, your own `ORDER BY` and `LIMIT`.

A query that starts with `SELECT`, `WITH`, `VALUES` or `TABLE` is sent to Postpass as SQL.
**Show SQL** on an Overpass QL query shows what the plugin would send, which is a good starting
point for writing your own.

## What your query must return

Every query must return the columns `osm_type` and `osm_id`. All other columns are ignored, so
`SELECT *` from the Postpass tables works too. If a query does not return them, Postpass answers
`column "osm_type" does not exist` and the plugin adds a reminder.

`osm_type` may be `N`, `W` or `R` (as in the Postpass tables) or `node`, `way` or `relation`.
Rows without a usable type and positive id are skipped; a notification says how many.

The objects found are then downloaded from the OSM API, as for an Overpass QL query, and the
checkboxes under the query (parent relations, relation members, referrers) apply in the same way.

## Tables

The public Postpass server has three geometry tables and some combined views:

| Table | Holds |
|---|---|
| `postpass_point` | tagged nodes |
| `postpass_line` | ways that are lines, and route relations |
| `postpass_polygon` | ways that are areas, and multipolygon and boundary relations |
| `postpass_pointlinepolygon`, `postpass_pointline`, `postpass_pointpolygon`, `postpass_linepolygon` | combinations of the above |

Each has `osm_type`, `osm_id`, `tags` (jsonb) and `geom`. Things to know:

* Untagged nodes and ways are not in these tables, so a query can find them only through their
  parents.
* A way is in `postpass_line` or `postpass_polygon`, never both. Search both (or
  `postpass_linepolygon`) unless you know which you want.
* Only route, multipolygon and boundary relations are in the geometry tables. Other relation
  types are in `planet_osm_rels` (`id`, `members`, `tags`), without geometry.

For the full schema and more examples see the
[Postpass wiki page](https://wiki.openstreetmap.org/wiki/Postpass) and
[Postpass/Examples](https://wiki.openstreetmap.org/wiki/Postpass/Examples). Other Postpass
servers may use other table names.

## Placeholders

Placeholders are replaced with the area selected in the Download dialog:

| Placeholder | Becomes | Same as |
|---|---|---|
| `{{bbox}}` | `ST_SetSRID(ST_MakeBox2D(ST_MakePoint(W,S),ST_MakePoint(E,N)),4326)` | Overpass Turbo |
| `{{wsen}}` | `W,S,E,N`, for example in `ST_MakeEnvelope({{wsen}},4326)` | Ultra |
| `{{w}}`, `{{s}}`, `{{e}}`, `{{n}}` and any combination of up to four of these letters | those values in that order, comma-separated (`{{sw}}` is `S,W`) | Ultra |

Numbers have 7 decimals, always with a decimal point. Placeholders are replaced everywhere in the
text, including inside comments and string literals, as in Overpass Turbo.

A query with a placeholder needs a selected area. An area that crosses the 180° meridian is
refused. Any other `{{...}}` is an error ("Unknown placeholder").

## Pasting from other tools

* Queries copied from Overpass Turbo (first line `{{data:sql,...}}`) or Ultra (leading `---`
  front matter) can be pasted unchanged. A server named there is ignored: queries always go to
  the server in the preferences.
* A trailing `;` is removed for you.

## Examples

Objects with a `fixme` tag:

```sql
-- Objects with a fixme tag in the selected area
SELECT osm_type, osm_id
FROM postpass_pointlinepolygon
WHERE tags ? 'fixme'
  AND geom && {{bbox}}
```

Amenity nodes; extra columns are fine:

```sql
SELECT osm_type, osm_id, tags, geom FROM postpass_point WHERE tags ? 'amenity' AND geom && {{bbox}}
```

Buildings mapped as areas (ways and multipolygon relations):

```sql
SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'building' AND geom && {{bbox}} -- buildings only
```

Everything with a name, through a CTE:

```sql
WITH named AS MATERIALIZED (
  SELECT osm_type, osm_id, tags FROM postpass_pointlinepolygon WHERE geom && {{bbox}} AND tags ? 'name'
)
SELECT osm_type, osm_id, tags->>'name' AS name FROM named
```

The three amenity nodes with the highest ids (your own `ORDER BY` and `LIMIT` work):

```sql
SELECT osm_type, osm_id, tags FROM postpass_point WHERE tags ? 'amenity' AND geom && {{bbox}} ORDER BY osm_id DESC LIMIT 3
```

Shops mapped as nodes together with amenities mapped as areas:

```sql
(SELECT osm_type, osm_id FROM postpass_point WHERE tags ? 'shop' AND geom && {{bbox}}
UNION ALL
SELECT osm_type, osm_id FROM postpass_polygon WHERE tags ? 'amenity' AND geom && {{bbox}})
ORDER BY osm_type, osm_id LIMIT 6
```

`SELECT *` works as well:

```sql
SELECT * FROM postpass_pointlinepolygon WHERE tags ? 'amenity' AND geom && {{bbox}}
```
