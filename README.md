# Postpass is for mappers

![The Download from Postpass tab in JOSM's Download dialog, with an Overpass QL query and an area selected on the map](download-dialog-screenshot.png)

Are you tired of the public Overpass instances being too full of freeloaders? Try postpass-is-for-mappers!

**You can use the beloved Overpass queries we're all familiar with!**

The idea is to usa a Postpass server to search and filter for object lists that are later downloaded directly from OSM. This lets us skip the queue and avoid the public overpass instances. Unfortunately, Postpass does not have all of the data needed to reconstitute objects directly (ex: it doesn't have untagged nodes and ways in the tables).

## Installing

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

## Quick start

1. Turn on expert mode (**View → Expert mode**). The Postpass tab is only shown in expert mode.
2. Open the Download dialog (**File → Download data**) and pick the **Download from Postpass** tab.
3. Box select an area on the map. The editor starts with an example that finds objects with a
   `highway` tag in that area:

   ```
   // objects tagged with a highway tag in the selected area
   [out:json][timeout:90];
   nwr["highway"]({{bbox}});
   (._;>;);
   out meta;
   ```

   You can replace it with another Overpass QL query or with SQL.
4. Click **Download**. A progress window shows while Postpass works; **Cancel** stops the query on
   the server.
5. The objects are downloaded from the OSM API into your edit layer (or a new layer named after
   the query if you chose **Download as new layer**), together with the relations they belong
   to, and selected.

## Writing queries

You can write queries as either OverpassQL or Postpass. The plugin has a translation layer from a subset of Overpass to Postpass queries. Write a tag query as you would for Overpass. `{{bbox}}` is the area selected in the Download dialog. 

Tag filters, bounding boxes, named areas and unions work. Anything else is refused with a
message that names the feature. What is supported, what is not, how
[named areas](docs/overpass-ql.md#areas-geocodearea) are looked up and what to write instead is
in [docs/overpass-ql.md](docs/overpass-ql.md).

**Show SQL** shows the SQL the plugin sends.

### Examples

```
// pubs and bars without opening hours
nwr["amenity"~"^(pub|bar)$"][!"opening_hours"]({{bbox}});
out body; >; out skel qt;
```

```
// bakeries mapped as nodes, in a box written out as (south,west,north,east)
(
  node["shop"="bakery"](49.00,8.38,49.02,8.42);
);
out;
```

```
// no bounding box, so this searches the whole planet
nwr["mascot"="Badgers"];
out;
```

```
// drinking water and toilets
(
  nwr["amenity"="drinking_water"]({{bbox}});
  nwr["amenity"="toilets"]({{bbox}});
);
out meta;
```

```
// Bus routes passing through the selected area
relation["type"="route"]["route"="bus"]({{bbox}});
out meta;
```

```
// Anything with a name containing "library", using case insensitive compare
nwr["name"~"library",i]({{bbox}});
out meta;
```

```
// "library in Utah", as pasted from Overpass Turbo's wizard;
// put any place name inside the geocodeArea braces to search there instead.
// A selective filter like this is quick even for a whole US state (about 6 seconds).
// A common key over a large area can be slow or hit the object limit.
[out:json][timeout:180];
{{geocodeArea:"Utah, United States"}}->.searchArea;
(
nwr["amenity"=library](area.searchArea);
);
out body;
>;
out skel qt;
```

### SQL

For what Overpass QL cannot say (joins, geometry functions, your own `ORDER BY` and `LIMIT`),
write SQL instead. The query must return the columns `osm_type` and `osm_id`:

```sql
-- Objects with a fixme tag in the selected area
SELECT osm_type, osm_id
FROM postpass_pointlinepolygon
WHERE tags ? 'fixme'
  AND geom && {{bbox}}
```

Tables, placeholders and more examples are in [docs/sql.md](docs/sql.md).

## Options and preferences

The checkboxes under the query choose what is downloaded along with your results: parent
relations, relation members and referrers. The Postpass server, the waiting times and the object
limits are set under **Preferences → Postpass**. Hover over any of them for what it does and
its default.

## Limitations

* **Tag queries only.** Every query needs a filter that requires a tag. Postpass does not store
  untagged nodes and ways, so "everything in this box" is a job for JOSM's normal download.
* **A few rare relations are missed**, mostly broken turn restrictions whose only member in the
  search area is an untagged node. See
  [known differences](docs/overpass-ql.md#known-differences-from-overpass).

## Postpass terms of use and attribution

The public Postpass server is run by [Geofabrik](https://postpass.geofabrik.de/) on a best-effort
basis, for education and community analysis. Please read its
[terms of use](https://postpass.geofabrik.de/).

Be nice.

## License

[MIT](LICENSE). The recorded Postpass answers in [test-data/](test-data/) are OpenStreetMap
data (© OpenStreetMap contributors, ODbL).
