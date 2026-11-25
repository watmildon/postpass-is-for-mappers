// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.gui;

import static org.openstreetmap.josm.tools.I18n.tr;

import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.download.AbstractDownloadSourcePanel;
import org.openstreetmap.josm.gui.download.DownloadDialog;
import org.openstreetmap.josm.gui.download.DownloadSettings;
import org.openstreetmap.josm.gui.download.DownloadSource;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.plugins.postpass.task.PostpassQueryTask;

/**
 * The "Download from Postpass" tab of the Download dialog, expert mode only. The query goes to
 * Postpass on {@code MainApplication.worker}; the objects it names are then fetched from the
 * OSM API. Modeled on core's {@code OverpassDownloadSource}.
 */
public class PostpassDownloadSource implements DownloadSource<PostpassQuery> {

    @Override
    public AbstractDownloadSourcePanel<PostpassQuery> createPanel(DownloadDialog dialog) {
        return new PostpassDownloadSourcePanel(this);
    }

    @Override
    public void doDownload(PostpassQuery data, DownloadSettings settings) {
        PostpassQuery query = data.withDownloadSettings(settings.getDownloadBounds().orElse(null),
                settings.asNewLayer(), settings.zoomToData());
        MainApplication.worker.submit(new PostpassQueryTask(query));
    }

    @Override
    public String getLabel() {
        return tr("Download from Postpass");
    }

    @Override
    public boolean onlyExpert() {
        return true;
    }
}
