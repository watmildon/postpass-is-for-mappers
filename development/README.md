# Development

Notes for working on the plugin. The user-facing documentation is the top-level
[README](../README.md); the release checklist is in [CONTRIBUTING.md](../CONTRIBUTING.md).

## Layout

| Path | What is there |
|---|---|
| `src/main/java/.../postpass/PostpassPlugin.java` | Entry point: registers the download source and the preferences tab. Not `Destroyable`, so removal needs a restart. |
| `.../postpass/query/` | Pure query preparation, no Swing or network: `QueryText` (header and trailing `;` clean-up, labels, the default query), `SqlScanner` (quotes, dollar quotes and comments), `BboxPlaceholders`, `IdQuery` (the id wrapper), `QueryValidation` (the checks behind `checkDownload`), `PostpassQuery` (one request), `ParentQuery` (the parent-relation lookup: the only SQL that assumes the osm2pgsql schema). |
| `.../postpass/io/` | `PostpassClient` (the POST to `interpreter`, error mapping, cancel), `PostpassException`, `IdResultReader` (streaming parse of the `geojson=false` answer). |
| `.../postpass/task/` | `PostpassQueryTask` (the `PleaseWaitRunnable`), `RefetchLimits` (proceed, confirm, refuse, empty as a pure function), `FetchPlan` (which ids are fetched with which flags), `RefetchLauncher` (queues JOSM's `DownloadPrimitivesWithReferrersTask`, selects and zooms). |
| `.../postpass/gui/` | `PostpassDownloadSource` and `PostpassDownloadSourcePanel` (the Download-dialog tab), `PostpassPreferences` (the preferences tab and every preference key). |
| `src/main/resources/images/` | The 24x24 icons. Inline `fill`/`stroke` only: JOSM's SVG renderer ignores CSS classes. |
| `src/test/` | JUnit 5 tests. `FakeServer` is a local HTTP server standing in for Postpass. |
| [`test-data/`](../test-data/README.md) | Recorded Postpass answers and hand-written edge cases. Also a test resource root. |

## Building

Use **JDK 21**, the version CI uses, with `JAVA_HOME` pointing at it. The Gradle 8.5 wrapper does
not run on newer JDKs, so set `JAVA_HOME` explicitly if your default `java` is newer.

```bash
./gradlew build          # compile, test, jar in build/dist/
./gradlew build -x test  # jar only
./gradlew test
./gradlew runJosm        # a separate JOSM instance with the plugin loaded
```

The build **fails in a repository with no commits yet**: the JOSM Gradle plugin (0.8.2) reads the
HEAD commit's date for `Plugin-Date` and stops with a jgit `NullPointerException`
(`AnyObjectId.hashCode()` because `id` is null) on an unborn HEAD. Commit once, or build a copy of
the tree without `.git`, where it falls back to the current time.

The code compiles against JOSM 19439 with `options.release = 21`; the manifest says
`Plugin-Mainversion: 19439` and `Plugin-Minimum-Java-Version: 21`. Local builds are versioned
`dev-SNAPSHOT`.

## Trying a build in your own JOSM

1. `./gradlew build -x test`
2. Close JOSM. It rewrites `preferences.xml` on exit.
3. Copy `build/dist/postpass-is-for-mappers.jar` into the JOSM plugins folder (paths are in the
   [README](../README.md#installing)).
4. Start JOSM and enable the plugin under **Preferences → Plugins** the first time.

## Tests

`./gradlew test` runs everything. No test touches the network: the client and task tests talk to
`FakeServer` on 127.0.0.1, and the reader tests parse files from `test-data/`. Live Postpass is
used only for recording fixtures (see [test-data/README.md](../test-data/README.md)) and for the
manual checks below.

Tests initialise just enough of JOSM through `JosmTestSetup`. Register it with
`@RegisterExtension static JosmTestSetup josm = new JosmTestSetup();` in any test that touches
JOSM preferences, projections or HTTP.

`PostpassQueryTask.realRun()` is tested headless through a package-private constructor that takes
a progress monitor and a stand-in for the network part. `finish()` shows dialogs and
notifications, and the Download-dialog tab and the preferences tab need a running JOSM; those are
in the manual checklist.

## How a download runs

1. The tab's `checkDownload` runs `QueryValidation.problem` on the EDT.
2. `PostpassDownloadSource.doDownload` submits a `PostpassQueryTask` to `MainApplication.worker`
   (one thread, so Postpass requests are never parallel).
3. `realRun` (worker thread) prepares the SQL, wraps it with `IdQuery`, sends it with a new
   `PostpassClient` (one per request: a cancelled client refuses further requests), and reads the
   ids. It applies the limits (`RefetchLimits`); above the confirmation threshold it asks the user
   on the EDT with `GuiHelper.runInEDTAndWaitAndReturn` while the worker waits (the EDT itself is
   never blocked). Then, if "Download parent relations" is ticked, it sends the parent query
   (`ParentQuery`, the only schema-specific SQL) with another new client, under the same progress
   dialog; not when "Download referrers" is ticked, since JOSM's referrer download brings the
   parents anyway. That client (`PostpassClient.forParentLookup`) has the parent lookup's own
   read timeout, `postpass.parentRelations.timeout.seconds` (30 s by default), not the 300 s of
   the user's query. A read timeout comes back from the client as
   `PostpassClient.ReadTimeoutException`, which carries the timeout that client had; it is
   recorded as `TIMED_OUT` (the notice names that number) and the objects are downloaded without
   parents. A connect timeout (fixed 15 s) is an ordinary `FAILED` lookup. `ParentQuery` sends
   every id list, whatever its length, in the same shape: always two `UNION ALL` branches (nodes
   and ways; one type's list in two halves; or a single id in both branches) and always a
   sub-select array, `&& (SELECT ARRAY[...]::bigint[])`, which keeps Postgres on the member index
   (see the class comment and PLAN.md S3). A relation comes back at most once per branch, so
   `LIMIT 2 * (max + 1)` keeps the "more than max" decision exact.
   It catches everything, including runtime exceptions, and carries it to `finish()`:
   `PleaseWaitRunnable` would otherwise explain an IOException in OSM API words and send a
   runtime exception to the bug-report dialog. A failed or too large parent lookup is recorded
   and never fails the download.
4. `finish` (EDT) shows the error, the limit dialogs and notifications, saves the history item
   and calls `RefetchLauncher.submit`. `FetchPlan` (pure, tested) decides the OSM API steps:
   first a `DownloadPrimitivesWithReferrersTask` with the results (and the parents, when
   "Download relation members" is off); then, if needed, a `DownloadPrimitivesTask` for the
   parents without members, and a `DownloadReferrersTask` for up to 50 result relations, whose
   parents Postpass cannot look up. After the first fetch, a follow-up on the EDT finds the layer
   that really holds the results (`layerHoldingResults`, pure), selects (and zooms to) the
   query's objects there, and queues the other steps into that layer; if no layer holds a result,
   they are dropped. Nothing waits on a `Future` on the EDT, and no layer is created only to be
   merged away.
5. Cancel sets the task's flag and closes the connection of the request in flight, which makes
   Postpass cancel the query, and aborts the whole download, including during the parent lookup.
   A cancel that lands after an answer arrived is caught by the task's own flag.

## Manual checklist

Run in a real JOSM, on JOSM 19439 and on the current tested build, both on Java 21. Do not upload
test edits.

1. **Install and visibility.** Installing at runtime adds the tab to an already opened Download
   dialog. The tab is hidden without expert mode and shown with it. Removing the plugin asks for a
   restart.
2. **Tab.** Slippy-map bbox; "as new layer"; zoom; saved queries (add, edit, delete, double-click
   to load); a history item appears after a successful run; the split height is remembered; the
   default query shows on first use and again after the editor is emptied; the three checkboxes
   ("Download parent relations" on by default) and the saved-query list's open state are
   remembered; the help and terms links open.
3. **Download.**
   * merges into the active layer by default, or goes to a new layer named "Postpass: <label>"
   * the objects are complete and selected; with zoom on, the view zooms to them
   * the upload button is enabled for them (**do not upload test edits**)
   * the confirmation (with counts per type and the data time) appears above 500 objects
   * the refusal appears above 10,000
   * JOSM's missing-object dialog appears for a deleted id
   * "Download referrers" and "Download relation members" take effect
   * an empty result shows the notification "Postpass returned no objects"
   * rows without usable ids (for example `SELECT 'N' AS osm_type, NULL::bigint AS osm_id`) show
     the "rows were skipped" notification
   * **Parent relations** (default on): after a query for ways that are part of a bus route or a
     multipolygon, the route and multipolygon relations are in the layer, with incomplete members;
     only the query's objects are selected and zoomed to; splitting or deleting such a way updates
     or warns about the relation as usual
   * with "Download relation members" ticked, result relations come complete and parent relations
     still incomplete; in the new-layer case the parents land in the same new layer, not in the
     previous edit layer
   * with "Download referrers" ticked, only one Postpass request is made (no parent lookup) and
     the parents arrive through JOSM's referrer download, for the results only
   * a query that finds relations (for example `route=bus` relations) also brings their parent
     relations (route masters) through the OSM API, incomplete; with more than 50 relations found
     a notification says their parents were not downloaded
   * parents never end up in a stray "Data Layer N": switch the active layer during a slow
     download, or let the first fetch fail (e.g. set the OSM API offline mid-download), and check
     that parents go to the layer holding the results or are not fetched at all
   * the confirmation dialog for many objects appears over the progress window, and the parent
     lookup starts only after "Yes"
   * a server without `planet_osm_rels` (for example a self-hosted Postpass with another schema)
     still downloads the objects and shows "Parent relations could not be looked up: ..."
   * setting the maximum low (Preferences, e.g. 50) and querying ways of a busy area shows "Parent
     relations were not downloaded" while the objects still arrive
   * a query that finds only ways (for example buildings in a city block, several hundred ways)
     gets its parent relations within a second or two, not after minutes
   * with "Wait for parent relations" set to its minimum and a server that is slow to answer (or a
     local stand-in that never answers the parent query), the objects arrive after that many
     seconds with the notification "Parent relations were not downloaded: Postpass did not answer
     the lookup within n seconds"
4. **Errors.** A syntax error, a query without `osm_id`, and a bad server URL each show the right
   text: the rejected query in monospace with the hint for missing id columns, and a plain message
   for the URL. No OSM-API-worded dialog and no bug-report dialog appears for any Postpass error.
   A pasted Turbo header with `server=` is ignored and logged once.
5. **Cancel** during a slow query (for example one with no bbox) returns at once, shows no dialog,
   and does not save a history item. Cancel during the parent lookup (watch the progress text)
   also downloads nothing.
6. **Preferences.** Changing the server URL takes effect on the next run; **Reset to default**
   works; both timeouts and the two limits are used.
7. **Icons** are sharp at 100% and 200% scaling (tab, preferences, plugin list).

## CI and releases

* `.github/workflows/ci.yml` runs `./gradlew build --no-daemon` on Ubuntu with JDK 21 for pushes
  and pull requests to `main`.
* `.github/workflows/release.yml` runs on a `v*` tag. It builds with `RELEASE_VERSION` set from
  the tag (`v0.1.0` becomes `0.1.0`), runs the tests, and attaches
  `build/dist/postpass-is-for-mappers.jar` to a GitHub Release with generated notes.
* `./verify-release.sh vX.Y.Z` checks the published jar's manifest, including
  `Plugin-Minimum-Java-Version`.

### Cutting a release

1. Dry-run the release build locally:
   `RELEASE_VERSION=0.1.0 ./gradlew clean build`, then check `Plugin-Version` in
   `unzip -p build/dist/postpass-is-for-mappers.jar META-INF/MANIFEST.MF`.
2. Push `main` and wait for CI to pass.
3. Tag and push: `git tag v0.1.0 && git push origin v0.1.0`.
4. Run `./verify-release.sh v0.1.0`.

The first releases are GitHub-only. Listing in JOSM's plugin list comes later, after the plugin
has been used for real editing and Geofabrik has had a heads-up (see CONTRIBUTING.md).
