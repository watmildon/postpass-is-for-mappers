# Contributing

## Build and test

Build with JDK 21 (the Gradle 8.5 wrapper does not run on newer JDKs, so point `JAVA_HOME` at a 21 install):

```bash
./gradlew build --no-daemon
unzip -p build/dist/postpass-is-for-mappers.jar META-INF/MANIFEST.MF
```

The manifest should show `Plugin-Class: org.openstreetmap.josm.plugins.postpass.PostpassPlugin`,
`Plugin-Mainversion: 19439`, `Plugin-Minimum-Java-Version: 21`, `Plugin-Canloadatruntime: true`
and `Plugin-Version: dev-SNAPSHOT` (correct for an untagged build).

Rules for changes:

- Unit tests never touch the network. Postpass answers come from recorded fixtures in
  `test-data/` (provenance in `test-data/README.md`) or from the local `FakeServer`.
- A test that passed and now fails points at a bug in the code. Don't edit tests to get green.
- Every source file starts with `// SPDX-License-Identifier: MIT`.
- User-facing strings go through `tr()`. SQL text never does: `MessageFormat` mangles braces and apostrophes.
- Use `JsonSupport.JSON`, never `Json.createX()` (a test enforces this).
- Icons: JOSM's bundled SVG renderer does NOT support CSS class selectors. Apply colours with
  inline `fill="..."` and `stroke="..."` attributes, not `<defs><style>.cls-1{fill:#abc}</style></defs>`.

## Publishing checklist

Do this every release, in order:

- [ ] `build.gradle`: all manifest fields filled (description, author, website, icon, mainClass, minJosmVersion, minJavaVersion, canLoadAtRuntime: true)
- [ ] `RELEASE_VERSION` env var wiring is present in `build.gradle` (don't remove it)
- [ ] `.github/workflows/ci.yml` and `release.yml` committed
- [ ] `gradle-wrapper.jar` is tracked by git (run `git ls-files | grep wrapper.jar`; it must return a result)
- [ ] `.gitignore` has the `!gradle/wrapper/gradle-wrapper.jar` negation
- [ ] Icon SVGs use inline `fill="..."` attributes, NOT a `<defs><style>` block
- [ ] Push to main, confirm CI green
- [ ] `git tag vX.Y.Z && git push origin vX.Y.Z`
- [ ] Watch the release workflow; confirm it created the GitHub Release with the jar attached
- [ ] Run `./verify-release.sh vX.Y.Z` (or check manually): `Plugin-Version: X.Y.Z`, NOT a git hash, and `Plugin-Minimum-Java-Version: 21`
- [ ] Verify `https://github.com/watmildon/postpass-is-for-mappers/releases/latest/download/postpass-is-for-mappers.jar` redirects to the jar
- [ ] **First listed release only** (not the first GitHub release; the plugin is listed later, after real use and a heads-up to Geofabrik): add to `https://josm.openstreetmap.de/wiki/PluginsSource` under the owner's `=== by <you> ===` section
- [ ] **Wiki edit gotcha**: the `*` MUST be at column 0. A leading space makes it a sub-bullet and the scraper skips it
- [ ] Wait ~10 min, check `https://josm.openstreetmap.de/plugin` for the entry
- [ ] In JOSM: Preferences → Plugins → Download list → search by name

## Known footguns

- **`*.jar` in `.gitignore`** swallows the gradle wrapper. Keep the negation rule.
- **Leading space before the `*` bullet on `PluginsSource`** turns it into a sub-bullet and the scraper ignores it. No error, just silence.
- **`Plugin-Version: <git-hash>` instead of `Plugin-Version: 1.2.3`** means the release workflow didn't pass `RELEASE_VERSION`. Don't remove the "Derive release version from tag" step.
- **CSS class selectors in SVG** render as black silhouette in JOSM. Use inline attributes.
- **Tagging before merging the workflow files** means the release job doesn't exist at the tag commit. Always merge workflows first, then tag.
