# Postpass is for mappers

A [JOSM](https://josm.openstreetmap.de/) plugin that lets you find objects with a
[Postpass](https://wiki.openstreetmap.org/wiki/Postpass) query (SQL over a PostGIS copy of
OpenStreetMap) and download them for editing. If you know Overpass QL rather than SQL, you can
write the query in a [subset of Overpass QL](#overpass-ql) instead; the plugin translates it.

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
3. Select an area on the map. The editor starts with an Overpass QL example that finds objects
   with a `fixme` tag in that area:

   ```
   // Objects with a fixme tag in the selected area
   [out:xml][timeout:90][bbox:{{bbox}}];
   nwr["fixme"];
   (._;>;);
   out meta;
   ```

   You can replace it with another Overpass QL query or with SQL.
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
   of ids travels. For an Overpass QL query with `{{geocodeArea:...}}`, the areas are looked up
   first, under the same progress window (see [Areas](#areas-geocodearea)).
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
   * **Download relation members** fetches relations with all their members, as Overpass's
     `(._;>;);` does. It is on by default. Boundaries and routes can be very large; untick it to
     get relations without their members.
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

Objects with a `fixme` tag (the SQL form of the example the editor starts with):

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

## Overpass QL

If you know Overpass QL, you do not need to learn SQL or the Postpass tables: write a tag query
as you would for Overpass, and the plugin translates it into Postpass SQL that finds the same
objects. Queries from JOSM's own Overpass wizard and from Overpass Turbo can be pasted as they
are, as long as they stay within the subset below. **Show SQL** shows the SQL the plugin sends.

```
[out:xml][timeout:90][bbox:{{bbox}}];
(
  nwr["amenity"="parking"];
);
(._;>;);
out meta;
```

```
// pubs and bars without opening hours
nwr["amenity"~"^(pub|bar)$"][!"opening_hours"]({{bbox}});
out body; >; out skel qt;
```

```
(
  node["shop"="bakery"](49.00,8.38,49.02,8.42);
  way["building"="church"]({{bbox}});
  relation["type"="restriction"]({{bbox}});
);
out;
```

```
nwr["name"="Kronenplatz"];
out;
```

The last one has no bounding box anywhere, so it searches the whole planet; that works but
takes a few seconds, and longer for common tags.

Searching in a named place works as in Overpass Turbo and JOSM's Overpass tab (see
[Areas](#areas-geocodearea)); this one is pasted from Overpass Turbo's wizard:

```
[out:json][timeout:180];
{{geocodeArea:"Utah ,United States"}}->.searchArea;
// gather results
(
nwr["amenity"=library](area.searchArea);
);
out body;
>;
out skel qt;
```

### Which language

The plugin looks at the start of the query, after a pasted `{{data:sql,...}}` line or Ultra
front matter and after any comments (`--`, `//`, `/* */`) and opening parentheses. If the first
word is `SELECT`, `WITH`, `VALUES` or `TABLE` (in any case), the query is SQL and is sent as
written. `/* */` comments nest in SQL but not in Overpass QL, so this is checked both ways:
`/* a /* b */ c */ SELECT ...` is SQL. Anything else is read as Overpass QL, and errors are
reported in Overpass terms with line and column (counted in the editor, pasted header included).
Overpass QL never starts with those words, so a valid query of one language is never taken for
the other. Whether a query is empty is decided by the rules of its language: in Overpass QL,
`/* see /* below */ node[a](...);` is a comment followed by a statement. A `--` comment line in
front of Overpass QL is reported as an SQL comment; use `//` there.

### What is supported

| | |
|---|---|
| Settings | `[out:xml]`, `[out:json]`, `[timeout:N]`, `[maxsize:N]` (accepted, no effect), `[bbox:S,W,N,E]`, `[bbox:{{bbox}}]` |
| Statements | `node`, `way`, `relation` (`rel`), `nwr`, `nw`, `nr`, `wr`; union blocks `( ...; ...; );` (nested too); several statements in a row; `._`; `>`; `out` |
| Tag filters | `[k]`, `[!k]`, `[k=v]`, `[k!=v]`, `[k~"regex"]`, `[k!~"regex"]`, `,i` after a regex, `[~"key regex"~"value regex"]` (with `,i` too) |
| Keys and values | double- or single-quoted with Overpass's escapes, or unquoted when they are only letters, digits and `_` (as in Overpass, `addr:street` needs quotes) |
| Bounding box | `(S,W,N,E)` or `({{bbox}})` after the type; a statement's own box replaces the global `[bbox:...]`; `{{bbox}}` is the area selected in the Download dialog |
| Areas | `{{geocodeArea:name}}->.a;` and `(area.a)` after the type; `{{geocodeArea:name}};` and `(area)`; several areas in one query; see [Areas](#areas-geocodearea) |
| Output | `out` with any of `ids`, `skel`, `body`, `tags`, `meta`, `geom`, `bb`, `center`, `asc`, `qt` |
| Comments | `//` and `/* */` |

What the plugin downloads is always the same: the objects the query prints, from the OSM API,
ways with their nodes and (with **Download relation members**, the default) relations with their
members, as `(._;>;);` would give. So the forms of `out` above, `(._;>;);` and the Turbo style
`out; >; out skel qt;` all give the same result; `out` itself may be left out. The statements
are followed the way Overpass follows them: in `node[a]; way[b]; out;` only the ways are printed
and downloaded, while `node[a]; out; way[b]; out;` and `(node[a]; way[b];); out;` give both.

Every statement needs at least one filter that requires a tag: `[k]`, `[k=v]`, `[k~regex]` or a
key regex. Postpass does not store untagged nodes and ways, and `[!k]`, `[k!=v]` and `[k!~v]`
also match objects without the key, so a statement made only of those cannot be answered.

### What is refused, and why

Anything outside the subset is refused before anything is sent, with a message that names the
feature and its line and column; nothing is silently left out.

* **Areas other than `{{geocodeArea:...}}`**: `area[...]` and `area(...)` statements,
  `(area:3600062518)`, `(pivot)`, `map_to_area`, `is_in`. Postpass has no Overpass areas. Use
  `{{geocodeArea:...}}` or a bounding box.
* **Other geocoding placeholders**: `{{geocodeId:...}}`, `{{geocodeBbox:...}}`,
  `{{geocodeCoords:...}}` and Turbo's older `{{nominatim...}}` ones.
* **Areas combined with a box**: an area filter and a box on the same statement, or an area
  filter under a `[bbox:...]` setting (Overpass would apply both), and two area filters on one
  statement. Use one of them.
* **Areas in unusual places**: `{{geocodeArea:...}}` inside `( ... )`, with filters after it
  (`{{geocodeArea:x}}[admin_level=4]`), or inside a filter (`node({{geocodeArea:x}})`);
  `(area.a)` before `.a` is written; `(area)` where the default set holds no area (in
  `{{geocodeArea:x}}; (node(area); way(area););` the `way` statement reads the nodes, so
  Overpass finds no ways: name the area instead); printing an area with `out`.
* **Other spatial filters**: `(around:...)`, `(poly:...)`. Use a bounding box.
* **Ids, sets and recursion filters**: `(123)`, `(id:...)`, named sets `->.a` and `.a`,
  `(r)`, `(w)`, `(bn)` and the like, the difference `-`.
* **Recursion other than `>`**: `<` and `<<` (use **Download parent relations** or **Download
  referrers**), and `>>` (the plugin does not download members of member relations). A `>` whose
  members are printed without the objects themselves (`way[a]; >; out;`) is refused too, since
  the plugin always downloads the objects.
* **Output that is not objects**: `out count`, `out noids`, a limit (`out 10`), a box after
  `out`, `[out:csv]` and other output formats.
* **History and metadata**: `[date:]`, `[diff:]`, `[adiff:]`, `(newer:)`, `(changed:)`,
  `(user:)`, `(uid:)`. Postpass has only current data and no edit metadata.
* **Everything else**: `foreach`, `if`, `(if:)`, `convert`, `make`, `complete`, `timeline` and
  other statements, `{{center}}` and other Turbo placeholders. A `{{style: ...}}` block (MapCSS for
  Turbo's map) is the exception: it is ignored, so a styled query can be pasted as it is.
* **Filters Overpass handles oddly**: `[k=""]` and `[k!=""]` (Overpass ignores them and matches
  everything) and `[k!~""]` (Overpass treats it as `[k]`). Write `[k]`, `[!k]` or
  `[k~"^$"]` instead.
* **A key regex alone without a bounding box**: Postpass would have to read every object; add a
  box or a filter such as `[k]`.
* **A box across the 180th meridian** (west greater than east), as for `{{bbox}}`.
* **Regexes PostgreSQL reads differently**: a quantifier directly after another (`b+?`,
  `b{2}?`, `b*?`, `b*+` and so on). Overpass reads `ab+?c` as `a(b+)?c`, PostgreSQL as a
  non-greedy `b+`, so `ac` would match in one and not in the other. Write the group yourself:
  `a(b+)?c`. `(?...)` groups are refused too (errors in Overpass); `\(?` and `[(?]` are fine.
* **Odd input**: numbers without a digit before the point (`.5`; write `0.5`), half of a UTF-16
  surrogate pair (also as `\uD83D` alone), `( ... );` blocks nested more than 100 deep.

### Areas ({{geocodeArea}})

`{{geocodeArea:name}}` stands for the area of the place a Nominatim search for `name` finds, as
in Overpass Turbo and JOSM's own Overpass download:

```
{{geocodeArea:Karlsruhe}}->.a;
(
  nwr["amenity"="place_of_worship"](area.a);
  way["waterway"="river"](area.a);
);
out;
```

* **The lookup** is the one JOSM's Overpass tab makes: the search text exactly as written
  between the colon and the braces (quotes, commas and spaces included: `"Utah ,United States"`
  and `Utah ,United States` give the same place), sent to the Nominatim server set in JOSM's
  preferences with JOSM's User-Agent, and the first result that is not a node. The place's
  polygon then comes from Postpass: a boundary or multipolygon relation, or a closed way that is
  an area (a park, a lake).
* **When**: only when you click **Download**, under the progress window (Cancel stops it), never
  while you type or when the Download dialog checks the query. A query that uses only areas
  needs no area selected on the map, like a query without a box.
* **Nominatim once per session**: each name is looked up with Nominatim once per JOSM session
  (and per Nominatim server: changing the server in the preferences asks again); repeating a
  query or using the same name again asks Nominatim nothing. Nominatim requests are made one at
  a time, at most one per second. The polygon's bounding box is fetched from Postpass again on
  every download (one request for all the areas of the query), so an area whose boundary has
  changed is searched in full, and an area deleted since the last download is reported as an
  error.
* **Show SQL** shows the SQL with the areas as the last download in this session found them; an
  area not looked up yet appears as `?` (`osm_id = ?`, `?bbox of area 1?`) with a note saying so.
  Show SQL itself never contacts Nominatim or Postpass.
* **Errors** stop the download before the query runs, with the reason: Nominatim found nothing,
  found only nodes, could not be reached or answered with an HTTP error (the status is shown),
  the Nominatim server set in the preferences (`nominatim-url`) is not a valid URL, or the place
  has no area in Postpass (for example a street with the name, or a relation that
  is not a boundary or multipolygon), in which case Overpass would find nothing in it either.

What counts as in the area, as measured on Overpass (0.7.62):

* **Nodes** in the area or on its border.
* **Ways** with a part strictly inside the area: crossing the border counts; only touching
  the border at a point does not, and neither does a way that encloses the whole area (a big
  forest around a park). Closed ways are tested by their outline, as for boxes.
* **Relations** with a member node or member way in the area by those rules. A relation
  that only encloses the area (the city around a park) is not in it.

Speed: node and way statements take a few seconds, even for a whole US state, when the filter
is selective (`amenity=library` in Utah: about 6 seconds for nodes, ways and relations). A common
key over a large area (every `amenity` in a country) reads many objects and can be slow or hit
the 10,000-object limit. Any relation statement in an area reads all relations with matching
tags first (Postpass has no tag index for relations): a few seconds for rare tags, 30 to 40
seconds for `type=restriction`, in Postpass's slow queue.

### How it matches Overpass

The translation was checked against Overpass on fifteen queries in central Karlsruhe and one
planet-wide (see PLAN.md, S4). The rules it follows:

* `node` searches `postpass_point`; `way` searches both `postpass_line` and `postpass_polygon`
  (a way is in exactly one of them; `area=yes` and closed ways with keys like `building` are in
  the polygon table).
* A way or area matches a box when its outline meets the box, as in Overpass. An area that only
  encloses the box (you are inside a park) does not match.
* Relations: tags are tested on the full tags of the relation (the Postpass geometry tables leave
  out the `type` tag, and hold only routes, multipolygons and boundaries). A relation matches a
  box when one of its member nodes or member ways is in it, found through the relation member
  index, or when its route, multipolygon or boundary outline meets it. That covers site, stop
  area, restriction, building and every other relation type.
* Tag filters mean exactly what they mean in Overpass: `[k!=v]` and `[k!~re]` also match objects
  without `k`, regexes match anywhere in the value unless anchored with `^` and `$`, `,i` ignores
  case (also for letters like `Ö`).
* Overpass resolves backslash escapes in quoted strings twice, so `"\\."` is just `.`; to match a
  literal dot write `"[.]"` or `"\\\\."`, exactly as for Overpass.
* Regular expressions use Overpass's dialect (POSIX, as in glibc): `\w`, `\s`, `\b`, `\<`, `\>`
  work as in Overpass, `\d` is a plain `d` there and here, and `(?i)` or look-ahead are errors in
  both. The plugin rewrites the regex for PostgreSQL so the meaning stays the same.

Known differences from Overpass:

* **Areas from closed ways in JOSM's Overpass tab.** JOSM writes a way's area as
  `area(2400000000 + id)`, which Overpass has no longer used since version 0.7.57, so JOSM's
  own Overpass download finds nothing in a park or a lake. The plugin finds what Overpass Turbo
  (which writes both ids) finds.
* **Ways along the border of an area.** A way that runs exactly along the border, without a
  part inside, is not found by the plugin. Overpass's answer for such ways depends on rounding:
  measured, it left out all of about 60 ways along Karlsruhe's city border but included some of
  the paths along the edge of a park and the park's own outline.
* **Relations whose only member in the area is an untagged node** that is not a vertex of one of
  their member ways (mostly broken turn restrictions that have lost their from and to ways):
  Postpass has no position for untagged nodes, so they are not found (1 of 678 restrictions in
  Karlsruhe, 33 of 3,394 in Utah).
* **Relations whose only member in the area is an untagged way** that is not part of a route,
  multipolygon or boundary outline: Postpass does not store untagged ways, so such a relation is
  not found in an area either.
* **Untagged member nodes on closed ways.** An untagged member node is found through the member
  ways it is a vertex of, but only for line ways; the vertices of a closed member way (an area)
  are not checked, so a relation whose only member in the area is such a node is not found.
* **Area data.** Overpass builds its areas a few hours behind its data; Postpass uses the
  current polygon.
* **Areas crossing the antimeridian are slow.** The search starts from the area's bounding box.
  Postpass stores areas such as Fiji, Russia or Alaska with a box from -180 to 180 degrees
  longitude, a whole band of latitudes, so the box hardly narrows the search. The results are
  still right, but a query in such an area can take much longer than one in an area of the same
  size elsewhere.

* **Untagged nodes and ways.** Postpass does not store them. A relation whose only member in the
  box is an untagged node that is not part of any tagged way, or an untagged way that is not part
  of a route, multipolygon or boundary outline, is not found by a box query.
* **Nodes of areas at the edge.** To find relations by their member nodes, the plugin also uses
  the untagged nodes of tagged ways in the box. For lines it knows exactly which of those nodes
  are inside the box; for areas (whose outline Postpass may store reversed or rotated) it counts
  all of an area's nodes. A relation whose only member near the box is such a node of an area
  just outside the box can therefore be found although Overpass would not find it.
* **Freshness.** Postpass and Overpass update separately; objects edited in the last minutes can
  differ.
* **Speed.** A box query with relations takes about a second for a town centre and 15 to 25
  seconds for a whole city, because every node and way in the box is looked up in the relation
  member index. Planet-wide queries are fast for `[k=v]` and rare keys (they use the tag index),
  slow for regexes on common keys, and a planet-wide relation statement reads every relation (a
  few seconds, in Postpass's slow queue).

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
`postpass.refetch.referrers` (default off) and `postpass.refetch.fullRelations` (default on) (the tab's three checkboxes),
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
