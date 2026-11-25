# Development

Notes for working on the plugin. The user-facing documentation is the top-level
[README](../README.md); the release checklist is in [CONTRIBUTING.md](../CONTRIBUTING.md).

## Layout

| Path | What is there |
|---|---|
| `src/main/java/.../postpass/PostpassPlugin.java` | Entry point: registers the download source and the preferences tab. Not `Destroyable`, so removal needs a restart. |
| `.../postpass/query/` | Pure query preparation, no Swing or network: `QueryText` (header and trailing `;` clean-up, labels, the default query), `SqlScanner` (quotes, dollar quotes and comments), `BboxPlaceholders`, `IdQuery` (the id wrapper), `QueryValidation` (the checks behind `checkDownload`), `PostpassQuery` (one request). |
| `.../postpass/io/` | `PostpassClient` (the POST to `interpreter`, error mapping, cancel), `PostpassException`, `IdResultReader` (streaming parse of the `geojson=false` answer). |
| `.../postpass/task/` | `PostpassQueryTask` (the `PleaseWaitRunnable`), `RefetchLimits` (proceed, confirm, refuse, empty as a pure function), `RefetchLauncher` (dialogs, then JOSM's `DownloadPrimitivesWithReferrersTask`). |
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
3. `realRun` (worker thread) prepares the SQL, wraps it with `IdQuery`, calls a new
   `PostpassClient` (one per task: a cancelled client refuses further requests), and reads the ids.
   It catches everything, including runtime exceptions, and carries it to `finish()`:
   `PleaseWaitRunnable` would otherwise explain an IOException in OSM API words and send a
   runtime exception to the bug-report dialog.
4. `finish` (EDT) shows the error, or saves the history item and calls `RefetchLauncher`, which
   applies the limits and submits `DownloadPrimitivesWithReferrersTask`, then a follow-up that
   selects (and zooms to) the downloaded objects. Nothing waits on a `Future` on the EDT.
5. Cancel sets the task's flag and closes the client's connection, which makes Postpass cancel
   the query. A cancel that lands after the answer arrived is caught by the task's own flag.

## Manual checklist

Run in a real JOSM, on JOSM 19439 and on the current tested build, both on Java 21. Do not upload
test edits.

1. **Install and visibility.** Installing at runtime adds the tab to an already opened Download
   dialog. The tab is hidden without expert mode and shown with it. Removing the plugin asks for a
   restart.
2. **Tab.** Slippy-map bbox; "as new layer"; zoom; saved queries (add, edit, delete, double-click
   to load); a history item appears after a successful run; the split height is remembered; the
   default query shows on first use and again after the editor is emptied; the two checkboxes and
   the saved-query list's open state are remembered; the help and terms links open.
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
4. **Errors.** A syntax error, a query without `osm_id`, and a bad server URL each show the right
   text: the rejected query in monospace with the hint for missing id columns, and a plain message
   for the URL. No OSM-API-worded dialog and no bug-report dialog appears for any Postpass error.
   A pasted Turbo header with `server=` is ignored and logged once.
5. **Cancel** during a slow query (for example one with no bbox) returns at once, shows no dialog,
   and does not save a history item.
6. **Preferences.** Changing the server URL takes effect on the next run; **Reset to default**
   works; the timeout and the two limits are used.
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
