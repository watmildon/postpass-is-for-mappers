// SPDX-License-Identifier: MIT
package org.openstreetmap.josm.plugins.postpass.task;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import javax.swing.JOptionPane;

import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.gui.MainApplication;
import org.openstreetmap.josm.gui.Notification;
import org.openstreetmap.josm.gui.PleaseWaitRunnable;
import org.openstreetmap.josm.gui.progress.ProgressMonitor;
import org.openstreetmap.josm.gui.util.GuiHelper;
import org.openstreetmap.josm.plugins.postpass.geocode.AreaLookup;
import org.openstreetmap.josm.plugins.postpass.geocode.AreaLookupException;
import org.openstreetmap.josm.plugins.postpass.geocode.Geocoder;
import org.openstreetmap.josm.plugins.postpass.geocode.NominatimGeocoder;
import org.openstreetmap.josm.plugins.postpass.gui.PostpassPreferences;
import org.openstreetmap.josm.plugins.postpass.io.IdResultReader;
import org.openstreetmap.josm.plugins.postpass.io.PostpassClient;
import org.openstreetmap.josm.plugins.postpass.io.PostpassException;
import org.openstreetmap.josm.plugins.postpass.overpass.OverpassQl;
import org.openstreetmap.josm.plugins.postpass.query.IdQuery;
import org.openstreetmap.josm.plugins.postpass.query.ParentQuery;
import org.openstreetmap.josm.plugins.postpass.query.PostpassQuery;
import org.openstreetmap.josm.plugins.postpass.query.QueryText;
import org.openstreetmap.josm.plugins.postpass.query.QueryValidation;
import org.openstreetmap.josm.tools.Logging;
import org.openstreetmap.josm.tools.Utils;

/**
 * Runs one Postpass download on {@code MainApplication.worker}, under one progress dialog:
 * <ol>
 * <li>{@link #realRun()} (worker): the areas of {@code {{geocodeArea:...}}}, if any (Nominatim,
 * then one Postpass request for their polygons' boxes, see {@link AreaLookup}); the id query; the limits;
 * the confirmation for many objects,
 * asked on the EDT while the worker waits (the EDT is never blocked); then, if asked for, the
 * parent-relation query (PLAN.md D16). Each Postpass request gets a fresh {@link PostpassClient}.</li>
 * <li>{@link #finish()} (EDT): errors, notifications, the history item, and handing the ids to
 * {@link RefetchLauncher}, which queues JOSM's object download after this task.</li>
 * </ol>
 * Cancel closes the connection of the request in flight, which stops the query on the server,
 * and aborts the whole download. Modeled on BAC's {@code DownloadSourceAction.DownloadTask}.
 *
 * {@code realRun} never lets an exception out: PleaseWaitRunnable would explain an
 * IOException in OSM API words and send a RuntimeException to the bug-report dialog, and
 * neither fits a Postpass error. Everything is carried to {@code finish()} instead. A failed
 * parent lookup never fails the download: the objects are still fetched, with a notification.
 */
public class PostpassQueryTask extends PleaseWaitRunnable {

    /** The network part, so tests can stand in for it. One instance per request. */
    interface Runner {
        /** Send the complete SQL and return the JSON answer. */
        String run(String sql) throws IOException;

        /** Stop {@link #run} if it is in progress; called from the EDT. */
        void cancel();
    }

    /** Asks the user whether to download many objects; called on the worker thread. */
    interface Confirmer {
        boolean confirm(String question);
    }

    /** What became of the parent-relation lookup. */
    enum ParentStatus {
        /** Not wanted, or nothing to look up (no nodes or ways, or no download). */
        NOT_ASKED,
        /** Looked up; {@link #getParents()} holds them (possibly none). */
        FOUND,
        /** More parent rows than the maximum: parents are left out. */
        TOO_MANY,
        /** The lookup failed; {@link #getParentProblem()} says why. */
        FAILED,
        /**
         * Postpass did not answer the lookup within the read timeout its client had; parents are
         * left out. A connect timeout is {@link #FAILED}.
         */
        TIMED_OUT
    }

    private final PostpassQuery query;
    private final Supplier<Runner> runners;
    /** The network part for the parent lookup, which has its own, shorter timeout. */
    private final Supplier<Runner> parentRunners;
    private final Confirmer confirmer;
    /** A fresh geocoder per download, for {@code {{geocodeArea:...}}}. */
    private final Supplier<Geocoder> geocoders;
    private volatile boolean cancelled;
    private volatile Runner current;
    private volatile Geocoder geocoder;
    private IdResultReader.Result result;
    private RefetchLimits.Decision decision;
    private boolean declined;
    private ParentStatus parentStatus = ParentStatus.NOT_ASKED;
    private List<PrimitiveId> parents = Collections.emptyList();
    private String parentProblem;
    /** With {@link ParentStatus#TIMED_OUT}: the read timeout the lookup's client had, in seconds. */
    private int parentTimeoutSeconds;
    private Exception error;

    /** A task for the configured server, with a progress dialog. */
    public PostpassQueryTask(PostpassQuery query) {
        super(tr("Postpass query"));
        this.query = query;
        this.runners = () -> clientRunner(PostpassClient.fromPreferences());
        this.parentRunners = PARENT_CLIENTS;
        this.confirmer = PostpassQueryTask::askOnEdt;
        this.geocoders = NominatimGeocoder::new;
    }

    /** For tests that do not pass a geocoder: any area lookup fails, so no test can reach Nominatim by accident. */
    static final Supplier<Geocoder> NO_GEOCODER = () -> new Geocoder() {
        @Override
        public Hit geocode(String name) throws IOException {
            throw new AreaLookupException("no geocoder in this test");
        }

        @Override
        public void cancel() {
            // nothing in flight
        }
    };

    /** A fresh client per parent lookup, with the parent lookup's timeout from the preferences. */
    static final Supplier<Runner> PARENT_CLIENTS = () -> clientRunner(PostpassClient.forParentLookup());

    /** Declines every confirmation: tests must never open a modal dialog. */
    static final Confirmer DECLINE = question -> false;

    /** A task with a given progress monitor and one stand-in for every request (tests); declines confirmations. */
    PostpassQueryTask(PostpassQuery query, ProgressMonitor monitor, Runner runner) {
        this(query, monitor, () -> runner, DECLINE);
    }

    /** A task with a given progress monitor, network part per request (parent lookup included) and confirmation (tests). */
    PostpassQueryTask(PostpassQuery query, ProgressMonitor monitor, Supplier<Runner> runners, Confirmer confirmer) {
        this(query, monitor, runners, runners, confirmer);
    }

    /** A task with separate network parts for the query and for the parent lookup (tests). */
    PostpassQueryTask(PostpassQuery query, ProgressMonitor monitor, Supplier<Runner> runners, Supplier<Runner> parentRunners,
            Confirmer confirmer) {
        this(query, monitor, runners, parentRunners, confirmer, NO_GEOCODER);
    }

    /** A task with every network part given (tests, and the live parity harness with the real geocoder). */
    PostpassQueryTask(PostpassQuery query, ProgressMonitor monitor, Supplier<Runner> runners, Supplier<Runner> parentRunners,
            Confirmer confirmer, Supplier<Geocoder> geocoders) {
        super(tr("Postpass query"), monitor, false);
        this.query = query;
        this.runners = runners;
        this.parentRunners = parentRunners;
        this.confirmer = confirmer;
        this.geocoders = geocoders;
    }

    /** The network part for one request: a cancelled client cannot be reused. */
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

    private static boolean askOnEdt(String question) {
        Integer answer = GuiHelper.runInEDTAndWaitAndReturn(() -> JOptionPane.showConfirmDialog(MainApplication.getMainFrame(),
                question, tr("Download many objects?"), JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE));
        return answer != null && answer == JOptionPane.YES_OPTION;
    }

    /** Send one request with a fresh runner from {@code from}; null when cancelled. */
    private String send(String sql, Supplier<Runner> from) throws IOException {
        Runner r = from.get();
        current = r;
        try {
            if (cancelled) {
                return null;
            }
            String body = r.run(sql);
            // A cancel after the answer arrived cannot reach the client any more.
            return cancelled ? null : body;
        } finally {
            current = null;
        }
    }

    @Override
    protected void realRun() {
        try {
            if (QueryText.namesServer(query.getSql())) {
                // Never switch servers silently; say so once per download.
                Logging.info("Postpass: the pasted query names a server; it is ignored and the configured server is used");
            }
            int max = IdQuery.maxFromPreferences();
            ProgressMonitor pm = getProgressMonitor();
            Map<String, OverpassQl.Area> areas = lookUpAreas(pm);
            if (cancelled) {
                return;
            }
            String sql = IdQuery.wrap(areas == null ? query.preparedSql() : query.preparedSql(areas::get), max);
            pm.indeterminateSubTask(tr("Waiting for Postpass. Cancel stops the query on the server."));
            String body = send(sql, runners);
            if (body == null) {
                return;
            }
            IdResultReader.Result read = IdResultReader.read(body);
            if (cancelled) {
                return;
            }
            RefetchLimits.Decision d = RefetchLimits.decide(read.getIds().size(), read.getRows(), PostpassPreferences.confirmAbove(), max);
            if (d == RefetchLimits.Decision.CONFIRM && !confirmer.confirm(RefetchLauncher.confirmText(read))) {
                declined = true;
            }
            if (cancelled) {
                return;
            }
            result = read;
            decision = d;
            boolean download = !declined && (d == RefetchLimits.Decision.PROCEED || d == RefetchLimits.Decision.CONFIRM);
            if (download && FetchPlan.wantsParentLookup(query.isParentRelations(), query.isReferrers())) {
                // With "Download referrers" JOSM's referrer download brings every direct parent relation anyway.
                lookUpParents(read.getIds(), max, pm);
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
            result = null;
        }
    }

    /**
     * The areas of the query's {@code {{geocodeArea:...}}}, or null when it has none: Nominatim
     * once per name not known in this session (per Nominatim server), then, on every download,
     * one Postpass request for the boxes of all the query's polygons, so the box the SQL uses is
     * as fresh as the polygon. On the worker thread, before the query; Cancel stops either request.
     */
    private Map<String, OverpassQl.Area> lookUpAreas(ProgressMonitor pm) throws IOException {
        List<String> names = QueryValidation.areaNames(query.getSql());
        if (names.isEmpty()) {
            return null;
        }
        Geocoder g = geocoders.get();
        geocoder = g;
        try {
            if (cancelled) {
                return null;
            }
            AreaLookup lookup = new AreaLookup(g, sql -> {
                String body = send(sql, runners);
                if (body == null) {
                    throw new IOException(tr("Cancelled"));
                }
                return body;
            });
            return lookup.lookUp(names, pm::indeterminateSubTask);
        } finally {
            geocoder = null;
        }
    }

    /**
     * The second request: the relations containing the found nodes and ways, with the parent
     * lookup's own short timeout ({@link PostpassPreferences#parentTimeoutSeconds()}). A cancel
     * propagates (it aborts the whole download); any other failure, a timeout included, only costs
     * the parents: the objects are still downloaded, and {@link #parentNotice()} says so.
     */
    private void lookUpParents(List<PrimitiveId> ids, int max, ProgressMonitor pm) throws PostpassClient.CancelledException {
        String sql = ParentQuery.build(ids, max);
        if (sql == null) {
            return; // only relations were found: nothing to look up
        }
        pm.indeterminateSubTask(tr("Looking up parent relations. Cancel stops the query on the server."));
        try {
            String body = send(sql, parentRunners);
            if (body == null) {
                return;
            }
            IdResultReader.Result found = IdResultReader.read(body);
            // Each relation comes back at most twice (once per member type), and the query asks for
            // 2 * (max + 1) rows, so more than max distinct relations is exactly "too many".
            if (found.getIds().size() > max) {
                parentStatus = ParentStatus.TOO_MANY;
                Logging.info("Postpass: more than " + max + " parent relations; parents are left out");
            } else {
                parents = found.getIds();
                parentStatus = ParentStatus.FOUND;
            }
        } catch (PostpassClient.CancelledException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            if (cancelled) {
                return;
            }
            Logging.debug(e);
            parentProblem = shortReason(e);
            if (e instanceof PostpassClient.ReadTimeoutException) {
                // Only a read timeout: a connect timeout (fixed 15 s) is an ordinary failure.
                parentTimeoutSeconds = ((PostpassClient.ReadTimeoutException) e).getTimeoutSeconds();
                Logging.warn("Postpass parent relation lookup timed out after " + parentTimeoutSeconds
                        + " s; the objects are downloaded without parents");
                parentStatus = ParentStatus.TIMED_OUT;
            } else {
                Logging.warn("Postpass parent relation lookup failed: " + e.getMessage());
                parentStatus = ParentStatus.FAILED;
            }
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
        if (result.getSkipped() > 0 && decision != RefetchLimits.Decision.REFUSE) {
            new Notification(RefetchLauncher.skippedText(result.getSkipped())).setIcon(JOptionPane.WARNING_MESSAGE).show();
        }
        switch (decision) {
        case EMPTY:
            new Notification(tr("Postpass returned no objects")).setIcon(JOptionPane.INFORMATION_MESSAGE).show();
            return;
        case REFUSE:
            JOptionPane.showMessageDialog(MainApplication.getMainFrame(), RefetchLauncher.refuseText(IdQuery.maxFromPreferences()),
                    tr("Too many objects"), JOptionPane.ERROR_MESSAGE);
            return;
        default:
            break;
        }
        if (declined) {
            return;
        }
        FetchPlan plan = fetchPlan();
        for (String notice : new String[] {parentNotice(), relationParentNotice(plan)}) {
            if (notice != null) {
                new Notification(notice).setIcon(JOptionPane.WARNING_MESSAGE).setDuration(Notification.TIME_LONG).show();
            }
        }
        RefetchLauncher.submit(plan, result.getIds(), query);
    }

    @Override
    protected void cancel() {
        cancelled = true;
        Runner r = current;
        if (r != null) {
            r.cancel();
        }
        Geocoder g = geocoder;
        if (g != null) {
            g.cancel();
        }
    }

    /** The notification about parent relations, as HTML-safe text, or null when there is nothing to say. */
    String parentNotice() {
        switch (parentStatus) {
        case TOO_MANY:
            return tr("Parent relations were not downloaded: there were more than {0}.", IdQuery.maxFromPreferences());
        case FAILED:
            return tr("Parent relations could not be looked up: {0}", Utils.escapeReservedCharactersHTML(parentProblem));
        case TIMED_OUT:
            return org.openstreetmap.josm.tools.I18n.trn(
                    "Parent relations were not downloaded: Postpass did not answer the lookup within {0} second. "
                    + "The objects are downloaded without them.",
                    "Parent relations were not downloaded: Postpass did not answer the lookup within {0} seconds. "
                    + "The objects are downloaded without them.", parentTimeoutSeconds, parentTimeoutSeconds);
        default:
            return null;
        }
    }

    /** The OSM API fetches for the result and the parents found; only after a successful query. */
    FetchPlan fetchPlan() {
        return FetchPlan.plan(result.getIds(), parents, query.isParentRelations(), query.isReferrers(), query.isFullRelations());
    }

    /** The notification when there were too many result relations to fetch their parents, or null. */
    static String relationParentNotice(FetchPlan plan) {
        int skipped = plan.getSkippedRelationParents();
        return skipped == 0 ? null
                : tr("Parent relations of the {0} relations found were not downloaded: there were more than {1}.",
                        skipped, FetchPlan.MAX_RELATION_REFERRERS);
    }

    /** The server's or the network's reason in one short line. */
    static String shortReason(Exception e) {
        String text = e instanceof PostpassException && ((PostpassException) e).getServerText() != null
                && !((PostpassException) e).getServerText().isEmpty() ? ((PostpassException) e).getServerText() : e.getMessage();
        if (text == null || text.isBlank()) {
            text = e.getClass().getSimpleName();
        }
        text = text.strip().split("\\R", 2)[0];
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }

    /** True once cancelled. */
    boolean isCancelled() {
        return cancelled;
    }

    /** The ids read, or null after an error or a cancel. */
    IdResultReader.Result getResult() {
        return result;
    }

    /** The limits' decision for the result, or null. */
    RefetchLimits.Decision getDecision() {
        return decision;
    }

    /** True when the user said no to downloading many objects. */
    boolean isDeclined() {
        return declined;
    }

    ParentStatus getParentStatus() {
        return parentStatus;
    }

    /** The parent relations found, without duplicates; empty unless {@link ParentStatus#FOUND}. */
    List<PrimitiveId> getParents() {
        return parents;
    }

    /** Why the parent lookup failed, or null. */
    String getParentProblem() {
        return parentProblem;
    }

    /** The error to show, or null. */
    Exception getError() {
        return error;
    }

    static String errorTitle(Exception e) {
        if (e instanceof AreaLookupException) {
            return tr("Area lookup failed");
        }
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
