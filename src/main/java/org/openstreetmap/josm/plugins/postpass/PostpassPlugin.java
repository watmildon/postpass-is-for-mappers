// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass;

import org.openstreetmap.josm.gui.download.DownloadDialog;
import org.openstreetmap.josm.gui.preferences.PreferenceSetting;
import org.openstreetmap.josm.plugins.Plugin;
import org.openstreetmap.josm.plugins.PluginInformation;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassDownloadSource;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.tools.Logging;

/**
 * Postpass is for mappers: find objects with a Postpass (PostGIS/SQL over OSM) query and
 * download the real objects from the OSM API for editing.
 *
 * Postpass answers which objects match; JOSM's own object download fetches them, so the
 * result is versioned, uploadable OSM data.
 *
 * Not {@code Destroyable} (PLAN.md D3): removing or updating the plugin needs a restart.
 * Loading at runtime works, because adding the download source also adds the tab to a
 * Download dialog that already exists.
 */
public class PostpassPlugin extends Plugin {

    /** Version used before the plugin is loaded (unit tests) or when the manifest has none. */
    static final String UNKNOWN_VERSION = "dev";

    private static volatile String version = UNKNOWN_VERSION;

    public PostpassPlugin(PluginInformation info) {
        super(info);
        if (info.version != null && !info.version.isEmpty()) {
            version = info.version;
        }
        Logging.info("postpass-is-for-mappers " + version + " loaded");
        DownloadDialog.addDownloadSource(new PostpassDownloadSource());
    }

    /** The plugin version from the manifest, for the User-Agent; "dev" outside JOSM. */
    public static String getVersion() {
        return version;
    }

    @Override
    public PreferenceSetting getPreferenceSetting() {
        return new PostpassPreferences();
    }
}
