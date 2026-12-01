# Overpass QL in the Postpass plugin

The full reference for writing Overpass QL in the **Download from Postpass** tab: what is
supported, what is refused and why, how named areas work, and where results can differ from
Overpass. Examples to start from are in the [README](../README.md#writing-queries).

## Which language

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

## What is supported

| | |
|---|---|
| Settings | `[out:xml]`, `[out:json]`, `[timeout:N]`, `[maxsize:N]` (accepted, no effect), `[bbox:S,W,N,E]`, `[bbox:{{bbox}}]` |
| Statements | `node`, `way`, `relation` (`rel`), `nwr`, `nw`, `nr`, `wr`; union blocks `( ...; ...; );` (nested too); several statements in a row; `._`; `>`; `out` |
| Tag filters | `[k]`, `[!k]`, `[k=v]`, `[k!=v]`, `[k~"regex"]`, `[k!~"regex"]`, `,i` after a regex, `[~"key regex"~"value regex"]` (with `,i` too) |
| Keys and values | double- or single-quoted with Overpass's escapes, or unquoted when they are only letters, digits and `_` (as in Overpass, `addr:street` needs quotes) |
| Bounding box | `(S,W,N,E)` or `({{bbox}})` after the type; a statement's own box replaces the global `[bbox:...]`; `{{bbox}}` is the area selected in the Download dialog; a statement with no box and no area searches the whole planet |
| Areas | `{{geocodeArea:name}}->.a;` and `(area.a)` after the type; `{{geocodeArea:name}};` and `(area)`; several areas in one query; see [Areas](#areas-geocodearea) |
| Output | `out` with any of `ids`, `skel`, `body`, `tags`, `meta`, `geom`, `bb`, `center`, `asc`, `qt` |
| Comments | `//` and `/* */` |
| Ignored | Overpass Turbo's `{{style: ...}}` blocks |

In short, what is not supported: `around` and `poly` filters, `area[...]` statements, named sets
(`->.a`) other than for named areas, member filters such as `(r)` and `(w)`, `<` and `>>`, the
difference `-`, `foreach` and `if`, `out count` and `[out:csv]`, and history filters such as
`(newer:...)`. The full list is [below](#what-is-refused-and-why).

What the plugin downloads is always the same: the objects the query prints, from the OSM API,
ways with their nodes and (with **Download relation members**, the default) relations with their
members, as `(._;>;);` would give. So the forms of `out` above, `(._;>;);` and the Turbo style
`out; >; out skel qt;` all give the same result; `out` itself may be left out. The statements
are followed the way Overpass follows them: in `node[a]; way[b]; out;` only the ways are printed
and downloaded, while `node[a]; out; way[b]; out;` and `(node[a]; way[b];); out;` give both.

Every statement needs at least one filter that requires a tag: `[k]`, `[k=v]`, `[k~regex]` or a
key regex. Postpass does not store untagged nodes and ways, and `[!k]`, `[k!=v]` and `[k!~v]`
also match objects without the key, so a statement made only of those cannot be answered.

## What is refused, and why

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

## Areas ({{geocodeArea}})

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

## How it matches Overpass

The translation was checked against Overpass on fifteen queries in central Karlsruhe and one
planet-wide. The rules it follows:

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

## Known differences from Overpass

### In named areas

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

### In bounding boxes and in general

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
