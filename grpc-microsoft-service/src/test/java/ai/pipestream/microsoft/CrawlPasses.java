package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DeltaPreferences;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ListItemInclude;
import ai.pipestream.microsoft.v1.MicrosoftChange;
import ai.pipestream.microsoft.v1.MicrosoftSnapshot;
import ai.pipestream.microsoft.v1.CrawlCursor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/** Crawler passes on a service's process connection, the way Extract runs them. */
final class CrawlPasses {

    private CrawlPasses() {
    }

    /** What a pass covers. */
    static final class Request {
        private final List<String> drives = new ArrayList<>();
        private final List<String> sites = new ArrayList<>();
        private String folder = "";
        private boolean lists;
        private boolean security;
        private boolean system;
        private DriveItemInclude include;
        private ListItemInclude listItemInclude = ListItemInclude.getDefaultInstance();
        private DeltaPreferences preferences = DeltaPreferences.getDefaultInstance();
        private String since = "";

        Request drives(String... ids) {
            drives.addAll(List.of(ids));
            return this;
        }

        Request sites(String... ids) {
            sites.addAll(List.of(ids));
            return this;
        }

        Request folder(String path) {
            folder = path;
            return this;
        }

        Request lists() {
            lists = true;
            return this;
        }

        Request security() {
            security = true;
            return this;
        }

        Request system() {
            system = true;
            return this;
        }

        Request include(DriveItemInclude value) {
            include = value;
            return this;
        }

        Request listItemInclude(ListItemInclude value) {
            listItemInclude = value;
            return this;
        }

        Request preferences(DeltaPreferences value) {
            preferences = value;
            return this;
        }

        Request since(String cursor) {
            since = cursor;
            return this;
        }

        MicrosoftCrawler.Options options(MicrosoftSessions.Session session) {
            DriveItemExpander.Flags flags = DriveItemExpander.Flags.of(include != null,
                    include == null ? DriveItemInclude.getDefaultInstance() : include, true);
            CrawlCursor cursor = CrawlCursors.decode(since, session.graph().baseUrl());
            return new MicrosoftCrawler.Options(drives, sites,
                    folder.isBlank() ? session.config().folderPath() : folder, flags.listColumns(),
                    flags.permissions(), flags.retentionLabel(), flags.publication(), lists,
                    listItemInclude.getDriveItem(), listItemInclude.getPermissions(), preferences, system,
                    security, false, cursor);
        }
    }

    /**
     * One pass's output.
     *
     * @param changes the changes, in order
     * @param snapshots the sweep snapshots, in order
     * @param failures what could not be read, in order
     * @param result what the pass produced
     */
    record Pass(List<MicrosoftChange> changes, List<MicrosoftSnapshot> snapshots,
            List<InMemoryMicrosoftChangeSink.Failure> failures, MicrosoftCrawler.Result result) {

        /** The encoded cursor the next pass resumes from. */
        String cursor() {
            return CrawlCursors.encode(result.cursor());
        }
    }

    /** A request for the connection's whole scope. */
    static Request request() {
        return new Request();
    }

    /**
     * Runs one pass that must read everything it covers.
     *
     * @param service the service whose process connection and SharePoint tokens are used
     * @param request what the pass covers
     * @return the pass's output
     */
    static Pass run(MicrosoftGrpcService service, Request request) {
        Pass pass = runAsFarAsReadable(service, request);
        for (InMemoryMicrosoftChangeSink.Failure failure : pass.failures()) {
            String unread = "the pass could not read " + failure.record();
            if (failure.cause() instanceof IOException cause) {
                throw new UncheckedIOException(unread, cause);
            }
            throw new AssertionError(unread, failure.cause());
        }
        return pass;
    }

    /**
     * Runs one pass whatever it cannot read.
     *
     * @param service the service whose process connection and SharePoint tokens are used
     * @param request what the pass covers
     * @return the pass's output
     */
    static Pass runAsFarAsReadable(MicrosoftGrpcService service, Request request) {
        MicrosoftSessions.Session session = service.sessions().session();
        InMemoryMicrosoftChangeSink sink = new InMemoryMicrosoftChangeSink();
        try {
            MicrosoftCrawler.Result result = new MicrosoftCrawler(session.config(), session.files(), sink,
                    request.options(session), service.siteWebs(session)).crawl();
            return new Pass(sink.changes(), sink.snapshots(), sink.failures(), result);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
