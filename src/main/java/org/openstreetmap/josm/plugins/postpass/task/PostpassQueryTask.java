// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;

import javax.swing.JOptionPane;

import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.PleaseWaitRunnable;
import org.openstreetmap.josm.gui.progress.ProgressMonitor;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.io.PostpassException;
import org.openstreetmap.josm.plugins.postpass.query.IdQuery;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.plugins.postpass.query.QueryText;
import org.openstreetmap.josm.tools.Logging;
import org.openstreetmap.josm.tools.Utils;

/**
 * Runs one Postpass query on {@code MainApplication.worker}: sends the id query in
 * {@link #realRun()}, then on the EDT in {@link #finish()} shows errors or hands the ids to
 * {@link RefetchLauncher}. Cancel closes the connection, which stops the query on the server.
 * Modeled on BAC's {@code DownloadSourceAction.DownloadTask}.
 *
 * {@code realRun} never lets an exception out: PleaseWaitRunnable would explain an
 * IOException in OSM API words and send a RuntimeException to the bug-report dialog, and
 * neither fits a Postpass error. Everything is carried to {@code finish()} instead.
 */
public class PostpassQueryTask extends PleaseWaitRunnable {

    /** The network part, so tests can stand in for it. One instance per task. */
    interface Runner {
        /** Send the complete SQL and return the JSON answer. */
        String run(String sql) throws IOException;

        /** Stop {@link #run} if it is in progress; called from the EDT. */
        void cancel();
    }

    private final PostpassQuery query;
    private final Runner runner;
    private volatile boolean cancelled;
    private IdResultReader.Result result;
    private Exception error;

    /** A task for the configured server, with a progress dialog. */
    public PostpassQueryTask(PostpassQuery query) {
        super(tr("Postpass query"));
        this.query = query;
        this.runner = clientRunner(PostpassClient.fromPreferences());
    }

    /** A task with a given progress monitor and network part (tests). */
    PostpassQueryTask(PostpassQuery query, ProgressMonitor monitor, Runner runner) {
        super(tr("Postpass query"), monitor, false);
        this.query = query;
        this.runner = runner;
    }

    /** A new client per task: a cancelled client cannot be reused. */
    static Runner clientRunner(PostpassClient client) {
        return new Runner() {
            @Override
            public String run(String sql) throws IOException {
                return client.interpreter(sql);
            }

            @Override
            public void cancel() {
                client.cancel();
            }
        };
    }

    @Override
    protected void realRun() {
        try {
            if (QueryText.namesServer(query.getSql())) {
                // Never switch servers silently; say so once per download.
                Logging.info("Postpass: the pasted query names a server; it is ignored and the configured server is used");
            }
            String sql = IdQuery.wrap(query.preparedSql(), IdQuery.maxFromPreferences());
            ProgressMonitor pm = getProgressMonitor();
            pm.indeterminateSubTask(tr("Waiting for Postpass. Cancel stops the query on the server."));
            String body = runner.run(sql);
            // A cancel after the answer arrived cannot reach the client any more.
            if (cancelled) {
                return;
            }
            IdResultReader.Result read = IdResultReader.read(body);
            if (!cancelled) {
                result = read;
            }
        } catch (PostpassClient.CancelledException e) {
            Logging.info("Postpass query cancelled");
        } catch (IOException | RuntimeException e) {
            if (cancelled) {
                return;
            }
            Logging.warn("Postpass query failed: " + e.getMessage());
            if (e instanceof RuntimeException && !(e instanceof IllegalArgumentException)) {
                Logging.error(e); // a bug, not a Postpass answer: keep the stack trace in the log
            } else {
                Logging.debug(e);
            }
            error = e;
        }
    }

    @Override
    protected void finish() {
        if (cancelled) {
            return;
        }
        if (error != null) {
            JOptionPane.showMessageDialog(MainApplication.getMainFrame(), errorMessage(error), errorTitle(error),
                    JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (result == null) {
            return;
        }
        if (query.getOnSuccess() != null) {
            query.getOnSuccess().run();
        }
        RefetchLauncher.launch(result, query);
    }

    @Override
    protected void cancel() {
        cancelled = true;
        runner.cancel();
    }

    /** True once cancelled. */
    boolean isCancelled() {
        return cancelled;
    }

    /** The ids read, or null after an error or a cancel. */
    IdResultReader.Result getResult() {
        return result;
    }

    /** The error to show, or null. */
    Exception getError() {
        return error;
    }

    static String errorTitle(Exception e) {
        if (e instanceof PostpassException && ((PostpassException) e).isQueryRejected()) {
            return tr("Postpass rejected the query");
        }
        return tr("Postpass query failed");
    }

    /**
     * The dialog text for an error, as HTML. A rejected query shows the server's text in
     * monospace, escaped, with the hint when the id columns are missing.
     */
    static String errorMessage(Exception e) {
        if (e instanceof PostpassException && ((PostpassException) e).isQueryRejected()) {
            PostpassException pe = (PostpassException) e;
            String text = pe.getServerText() == null || pe.getServerText().isEmpty() ? pe.getMessage() : pe.getServerText();
            StringBuilder sb = new StringBuilder("<html>").append(Utils.escapeReservedCharactersHTML(tr("Postpass rejected the query:")))
                    .append("<pre>").append(Utils.escapeReservedCharactersHTML(text)).append("</pre>");
            if (pe.hint() != null) {
                sb.append(Utils.escapeReservedCharactersHTML(pe.hint()));
            }
            return sb.append("</html>").toString();
        }
        String message = e instanceof IllegalArgumentException || e instanceof IOException ? e.getMessage()
                : tr("Unexpected error: {0}", e.toString());
        if (message == null || message.isEmpty()) {
            message = e.getClass().getSimpleName();
        }
        return "<html>" + Utils.escapeReservedCharactersHTML(message).replace("\n", "<br>") + "</html>";
    }
}
