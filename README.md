# Postpass is for mappers

A [JOSM](https://josm.openstreetmap.de/) plugin that lets you find objects with a
[Postpass](https://wiki.openstreetmap.org/wiki/Postpass) query (SQL over a PostGIS copy of
OpenStreetMap) and download them for editing.

Postpass is a search engine; the OSM API stays the source of truth. The plugin asks Postpass
*which* objects match your query, then has JOSM download exactly those objects from the OSM API.
You get real, versioned objects that you can edit and upload like any other download. Postpass's
own answers can never be uploaded: they carry no version information.

Status: early. Not yet in JOSM's built-in plugin list.

## Installing

Requires **JOSM 19439 or newer running on Java 21 or newer**. On an older Java, JOSM refuses to
load the plugin and says it needs Java 21.

The plugin is not in JOSM's plugin list yet, so it is installed by hand:

1. Download
   [`postpass-is-for-mappers.jar`](https://github.com/watmildon/postpass-is-for-mappers/releases/latest/download/postpass-is-for-mappers.jar)
   from the latest release (all versions are on the
   [Releases page](https://github.com/watmildon/postpass-is-for-mappers/releases)).
2. Put it in JOSM's plugins folder. Close JOSM first if it is running.
   * Windows: `%APPDATA%\JOSM\plugins\`
   * macOS: `~/Library/JOSM/plugins/`
   * Linux: `~/.local/share/JOSM/plugins/` (older installs: `~/.josm/plugins/`)
3. In JOSM, open **Preferences → Plugins** and tick **postpass-is-for-mappers**.

The plugin can be switched on without a restart. Removing or updating it needs one.

## Quick start

1. Turn on expert mode (**View → Expert mode**). The Postpass tab is only shown in expert mode.
2. Open the Download dialog (**File → Download data**) and pick the **Download from Postpass** tab.
3. Select an area on the map. The editor starts with an example that finds objects with a
   `fixme` tag in that area.
4. Click **Download**. A progress window shows while Postpass works; **Cancel** stops the query on
   the server.
5. The objects are downloaded from the OSM API into your edit layer (or a new layer named after
   the query if you chose **Download as new layer**), together with the relations they belong
   to, and selected.

## What your query must return

Every query must return the columns `osm_type` and `osm_id`; all other columns are ignored.
`SELECT *` from the Postpass tables works too. If a query does not return them, Postpass answers
`column "osm_type" does not exist` and the plugin adds a reminder.

`osm_type` may be `N`, `W` or `R` (as in the Postpass tables) or `node`, `way` or `relation`.
Rows without a usable type and positive id are skipped; a notification says how many.

## How results are fetched

1. Your query is cleaned up (see below) and wrapped so that only the ids come back:

   ```sql
   SELECT DISTINCT osm_type, osm_id FROM (
   <your query>
   ) AS postpass_ids LIMIT 10001
   ```

   That is sent to Postpass's `interpreter` with `options[geojson]=false`, so only a small list
   of ids travels.
2. If Postpass found nothing, a notification says so. Above 500 objects you are asked first, with
   the count per type and the time of Postpass's data. Above 10,000 the download is refused: add
   a `LIMIT` or narrow the area. Both numbers can be changed in the preferences.
3. With **Download parent relations** ticked (the default) and **Download referrers** not ticked,
   one more Postpass query asks which relations contain the nodes and ways found: routes,
   multipolygons, boundaries, turn restrictions and so on. It sends the list of ids, not your query again, and runs under the same
   progress window and **Cancel**. See [Parent relations](#parent-relations).
4. JOSM's own object download fetches the objects, and their parent relations, from the OSM API
   (in batches, as **File → Download object...** does). The tab's other two choices apply to the
   objects your query found, not to the parent relations:
   * **Download referrers** also fetches the ways and relations that use each object. That costs
     one OSM API request per object, so it is off by default.
   * **Download relation members** fetches relations with all their members. Boundaries and routes
     can be very large, so it is off by default.
5. The objects are merged into the active edit layer, unless you chose **Download as new layer**,
   there is no edit layer, or the edit layer does not allow downloads. Only the objects your query
   found are selected; **Zoom to downloaded data** zooms to them.

Things to know:

* Postpass runs a few minutes behind OSM. An object may have changed since and no longer match,
  or be deleted; JOSM reports objects it could not download.
* The download is not a bounding-box download. **Update data** does not repeat the query; it would
  download the whole area instead, so no download area is recorded for these objects.
* If you set JOSM to fetch objects through Overpass (`download.overpass.for-multi-fetch`), JOSM
  uses Overpass for step 4.

### Parent relations

With only the objects themselves loaded, you could split, reverse, merge or delete a way without
JOSM knowing that it belongs to a bus route or a multipolygon, and break the relation. With
**Download parent relations** on, those relations are downloaded too, so JOSM's usual warnings
and relation updates work.

* Parent relations arrive **without their members** (incomplete), as with JOSM's own
  "download parent ways/relations". Use **Download members** in the Relations panel if you need
  them complete. They are never selected or zoomed to.
* Direct parents only, one level up:
  * For the **nodes and ways** found, one more Postpass query looks them up.
  * For the **relations** found (whose parents are super-relations such as route masters), the
    Postpass database has no index, so JOSM asks the OSM API instead: one request per relation,
    as **Download referrers** does for a relation. Above 50 relations found this step is skipped
    and a notification says so.
* With **Download referrers** ticked, the Postpass parent lookup is skipped: JOSM's referrer
  download already brings every direct parent relation (without members) of every object found,
  at one OSM API request per object.
* A relation your query found that is also a parent is treated as a found object (so
  **Download relation members** applies to it).
* If Postpass finds more parent relations than the maximum number of objects (10,000 by
  default), none of them are downloaded and a notification says so. The objects themselves are
  still downloaded.
* The lookup needs a server with the standard osm2pgsql relation table (`planet_osm_rels` and
  `planet_osm_member_ids`), as the public Postpass has. On a server without it, or if the lookup
  fails for any other reason, the objects are still downloaded and a notification says that
  parent relations could not be looked up.
* The lookup is one request, whatever the number of objects. Its SQL always has the same shape:
  two parts joined by `UNION ALL` (the nodes and the ways, or one type's ids split in two, or a
  single id in both), each matching its ids through a sub-select array
  (`&& (SELECT ARRAY[...]::bigint[])`). That shape keeps Postgres on the member index for any
  number of ids, so the lookup normally takes about a second, even for 10,000 objects.
* The lookup has its own timeout (**Wait for parent relations**, 30 seconds by default), so it
  holds up the download for at most that long: if Postpass does not answer in time, the
  objects are downloaded without their parent relations and a notification says so.
* Unlike **Download referrers**, the Postpass lookup costs one request in total, not one OSM API
  request per object, and it does not add the ways that use a node.
* Parent relations go into the layer that holds the objects found. If that download failed or
  found nothing, they are not fetched.

## Query clean-up and placeholders

Before sending, the plugin:

* strips a first line `{{data:sql,...}}` (Overpass Turbo) or leading `---` YAML front matter
  (Ultra), so queries from those tools can be pasted unchanged. A server named there is
  **ignored**: queries always go to the server in the preferences;
* strips a trailing `;` (Postpass wraps your query, so a `;` would be a syntax error);
* replaces placeholders with the selected download area:

| Placeholder | Becomes | Same as |
|---|---|---|
| `{{bbox}}` | `ST_SetSRID(ST_MakeBox2D(ST_MakePoint(W,S),ST_MakePoint(E,N)),4326)` | Overpass Turbo |
| `{{wsen}}` | `W,S,E,N`, for example in `ST_MakeEnvelope({{wsen}},4326)` | Ultra |
| `{{w}}`, `{{s}}`, `{{e}}`, `{{n}}` and any combination of up to four of these letters | those values in that order, comma-separated (`{{sw}}` is `S,W`) | Ultra |

Numbers have 7 decimals, always with a decimal point. Placeholders are replaced everywhere in the
text, including inside comments and string literals, as in Overpass Turbo.

A query with a placeholder needs a selected area. An area that crosses the 180° meridian is refused.
Any other `{{...}}` is an error ("Unknown placeholder").

## Example queries

Each of these was run once against the public Postpass server while the plugin was built, with
`{{bbox}}` replaced by a small area of central Karlsruhe. The queries are shown exactly as run.

Objects with a `fixme` tag (the example the editor starts with):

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

For the tables and more examples see the [Postpass wiki page](https://wiki.openstreetmap.org/wiki/Postpass)
and [Postpass/Examples](https://wiki.openstreetmap.org/wiki/Postpass/Examples). Untagged nodes
and ways are not in the Postpass tables, so a query can find them only through their parents.
Other Postpass servers may use other table names.

## Saved queries and errors

The arrow beside the editor opens **Your saved queries**: add, edit and delete queries, and
double-click one to load it. Every query that Postpass answered without an error is also added to
the list as a history item. The last query and the three checkboxes are remembered.

When Postpass rejects a query, its PostgreSQL error is shown as sent (repeated lines removed).
When the server or a proxy fails, you see the HTTP status and the page title. Connection
problems and timeouts are described in plain words.

## Preferences

**Preferences → Postpass**:

| Setting | Default | What it does |
|---|---|---|
| Postpass server | `https://postpass.geofabrik.de/api/` | Base address of the Postpass API; `interpreter` is added to it. **Reset to default** restores it. |
| Wait for an answer (seconds) | 300 | How long to wait for Postpass to answer your query. Cancel always works. |
| Wait for parent relations (seconds) | 30 | How long to wait for the parent relation lookup. If it takes longer, the objects are downloaded without their parent relations. |
| Ask before downloading more than | 500 objects | Above this you are asked before the objects are downloaded. |
| Never download more than | 10,000 objects | Queries finding more are refused. At most 100,000. |

Also stored, under JOSM's advanced preferences: `postpass.refetch.parentRelations` (default on),
`postpass.refetch.referrers` and `postpass.refetch.fullRelations` (the tab's three checkboxes),
`postpass.query` (the last query; empty means show the example), `postpass.queries` (saved
queries and history),
`postpass.query-list.opened`, and `download.tabsplit.postpassdownloadpanel` (the tab's height).
The settings in the table are `postpass.server.url`, `postpass.timeout.seconds`,
`postpass.parentRelations.timeout.seconds`, `postpass.refetch.confirmAbove` and
`postpass.refetch.max`.

## Postpass terms of use and attribution

The public Postpass server is run by [Geofabrik](https://postpass.geofabrik.de/) on a best-effort
basis, for education and community analysis. Please read its
[terms of use](https://postpass.geofabrik.de/). The plugin follows them: it identifies itself
with its own User-Agent, sends one query at a time, and is only shown in expert mode. If you run
many or heavy queries, run your own Postpass server and point the preferences at it.

The data is OpenStreetMap data, © OpenStreetMap contributors, available under the
[Open Database License](https://www.openstreetmap.org/copyright).

## Feedback

Bugs and ideas: [GitHub issues](https://github.com/watmildon/postpass-is-for-mappers/issues).

## License

[MIT](LICENSE). The recorded Postpass answers in [test-data/](test-data/) are OpenStreetMap
data (© OpenStreetMap contributors, ODbL).
