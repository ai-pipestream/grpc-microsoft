package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DiscoverRequest;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ExtractRequest;
import ai.pipestream.integration.v1.FetchFrame;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.ProbeRequest;
import ai.pipestream.integration.v1.ProbeResponse;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.WatchChangesRequest;
import ai.pipestream.integration.v1.WatchChangesResponse;
import ai.pipestream.integration.v1.WatchOpen;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.GetItemRequest;
import ai.pipestream.microsoft.v1.GetItemResponse;
import ai.pipestream.microsoft.v1.GetSiteRequest;
import ai.pipestream.microsoft.v1.GetSiteResponse;
import ai.pipestream.microsoft.v1.GraphGroupMembers;
import ai.pipestream.microsoft.v1.ListDrivesRequest;
import ai.pipestream.microsoft.v1.ListDrivesResponse;
import ai.pipestream.microsoft.v1.ListGroupsRequest;
import ai.pipestream.microsoft.v1.ListGroupsResponse;
import ai.pipestream.microsoft.v1.ListSitesRequest;
import ai.pipestream.microsoft.v1.ListSitesResponse;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.Site;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Cheap read-only probes against a real Microsoft 365 tenant. Gated on
 * Entra <em>application</em> credentials ({@code MICROSOFT_TENANT_ID},
 * {@code MICROSOFT_CLIENT_ID}, {@code MICROSOFT_CLIENT_SECRET}) — a user
 * mailbox login is not enough. Client-credentials tokens have no {@code /me},
 * so this class never calls {@code GetMe}; it reads the site named by
 * {@code MICROSOFT_SITE_ID} (or lists sites when none is set) and its drives. Excluded from the default {@code test}
 * task; run with {@code ./gradlew :grpc-microsoft-service:liveSmokeTest}.
 * Never prints the secret. Never runs a full {@code Sync} crawl.
 */
class MicrosoftLiveSmokeIT {

    private static final MicrosoftValidator VALIDATOR = MicrosoftValidator.create();

    @Test
    void clientCredentialsThenSiteAndDrives() throws Exception {
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_TENANT_ID)));
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_ID)));
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_SECRET)),
                "no live Microsoft application credentials; skipping");

        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        GraphAuth auth = new GraphAuth(config.authConfig());
        GraphAuth.Token token = auth.clientCredentials();
        assertThat(token.accessToken()).isNotBlank();
        assertThat(token.expired()).isFalse();

        GraphFiles files = new GraphFiles(new GraphClient(config.graphBaseUrl(), token::accessToken));
        String name = InProcessServerBuilder.generateName();
        Server server = InProcessServerBuilder.forName(name)
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(new MicrosoftGrpcService(config, files,
                        MicrosoftGrpcService.DEFAULT_ATTACHMENT_MAX_BYTES))
                .build()
                .start();
        ManagedChannel channel = InProcessChannelBuilder.forName(name).build();
        try {
            MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub =
                    MicrosoftServiceGrpc.newBlockingStub(channel);
            String siteId = first(System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID), "");
            if (siteId.isBlank()) {
                // Needs tenant-wide site access; an app with Sites.Selected sets the site id.
                ListSitesResponse sites = stub.listSites(ListSitesRequest.newBuilder()
                        .setLimit(5)
                        .build());
                assertThat(sites.getSitesList()).allSatisfy(site -> {
                    assertThat(site.getId()).isNotBlank();
                    assertThat(VALIDATOR.validate(site).violations()).isEmpty();
                });
                System.out.println("[MicrosoftLiveSmokeIT] ListSites -> " + sites.getSitesCount()
                        + " site(s)");
                if (sites.getSitesCount() == 0) {
                    return;
                }
                siteId = sites.getSites(0).getId();
            } else {
                Site site = stub.getSite(GetSiteRequest.newBuilder().setSiteId(siteId).build()).getSite();
                assertThat(site.getId()).isNotBlank();
                assertThat(VALIDATOR.validate(site).violations()).isEmpty();
                System.out.println("[MicrosoftLiveSmokeIT] GetSite -> the configured site");
            }
            var drives = stub.listDrives(ListDrivesRequest.newBuilder()
                    .setSiteId(siteId)
                    .build());
            assertThat(drives.getDrivesList()).isNotEmpty().allSatisfy(drive -> {
                assertThat(drive.getId()).isNotBlank();
                assertThat(VALIDATOR.validate(drive).violations()).isEmpty();
            });
            System.out.println("[MicrosoftLiveSmokeIT] ListDrives -> " + drives.getDrivesCount()
                    + " drive(s)");
        } finally {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }

    @Test
    void connectorServiceProbesDiscoversExtractsAndFetchesTheSite() throws Exception {
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_TENANT_ID)));
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_ID)));
        assumeTrue(notBlank(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_SECRET)),
                "no live Microsoft application credentials; skipping");
        String siteId = first(System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID), "");
        assumeTrue(notBlank(siteId), "no MICROSOFT_SITE_ID; skipping");

        ConnectionContext connection = ConnectionContext.newBuilder()
                .setConnectionId("live-smoke")
                .setSettings(Any.pack(ConnectorSettings.newBuilder()
                        .setTenantId(System.getenv(MicrosoftConnectorConfig.ENV_TENANT_ID).trim())
                        .setClientId(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_ID).trim())
                        .addSiteIds(siteId)
                        .build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder()
                        .setClientSecret(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_SECRET))
                        .build()))
                .build();
        String name = InProcessServerBuilder.generateName();
        try (MicrosoftConnectorGrpcService connector = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS)) {
            Server server = InProcessServerBuilder.forName(name)
                    .executor(Executors.newVirtualThreadPerTaskExecutor())
                    .addService(connector)
                    .build()
                    .start();
            ManagedChannel channel = InProcessChannelBuilder.forName(name).build();
            try {
                ConnectorServiceGrpc.ConnectorServiceBlockingStub stub = ConnectorServiceGrpc.newBlockingStub(channel);
                ProbeResponse probe = stub.probe(ProbeRequest.newBuilder().setConnection(connection).build());
                assertThat(probe.getOk()).as(probe.getErrorMessage()).isTrue();
                assertThat(probe.getEvidenceList()).extracting(EntityRef::getNativeId).containsExactly(siteId);

                List<Entity> sites = new ArrayList<>();
                stub.discover(DiscoverRequest.newBuilder().setConnection(connection).build())
                        .forEachRemaining(response -> sites.add(response.getEntity()));
                assertThat(sites).singleElement().satisfies(site -> {
                    assertThat(site.getRef().getNativeId()).isEqualTo(siteId);
                    assertThat(site.getPayload().is(Site.class)).isTrue();
                });

                List<Entity> children = new ArrayList<>();
                stub.discover(DiscoverRequest.newBuilder().setConnection(connection)
                        .setParent(sites.get(0).getRef()).build())
                        .forEachRemaining(response -> children.add(response.getEntity()));
                assertThat(children).extracting(child -> child.getRef().getKind()).contains("drive", "list");
                assertThat(children).allSatisfy(child -> assertThat(child.getScope())
                        .isEqualTo(sites.get(0).getRef()));
                System.out.println("[MicrosoftLiveSmokeIT] ConnectorService Probe, Discover -> 1 site, "
                        + children.size() + " drive(s) and list(s)");

                ExtractRequest full = ExtractRequest.newBuilder().setConnection(connection)
                        .setOptions(Any.pack(ExtractOptions.newBuilder().setIncludeLists(true).build())).build();
                List<ExtractEvent> first = new ArrayList<>();
                stub.extract(full).forEachRemaining(response -> first.add(response.getEvent()));
                PassCompleted firstPass = first.getLast().getPassCompleted();
                assertThat(firstPass.getFull()).isTrue();
                assertThat(firstPass.getCursorsList()).isNotEmpty();
                assertThat(first).filteredOn(ExtractEvent::hasScopeCompleted)
                        .filteredOn(event -> event.getScopeCompleted().getScope().getKind().equals("drive"))
                        .allSatisfy(event -> assertThat(event.getScopeCompleted().getEnumeratedKindsList())
                                .containsExactly("drive_item"));
                List<ExtractEvent> second = new ArrayList<>();
                stub.extract(full.toBuilder().addAllSince(firstPass.getCursorsList()).build())
                        .forEachRemaining(response -> second.add(response.getEvent()));
                PassCompleted secondPass = second.getLast().getPassCompleted();
                assertThat(secondPass.getFull()).isFalse();
                assertThat(secondPass.getCursorsList()).extracting(ScopeCursor::getScope)
                        .containsExactlyInAnyOrderElementsOf(firstPass.getCursorsList().stream()
                                .map(ScopeCursor::getScope).toList());
                System.out.println("[MicrosoftLiveSmokeIT] ConnectorService Extract -> full pass "
                        + firstPass.getEntityCountsMap() + ", pass from its cursors "
                        + secondPass.getEntityCountsMap());

                Entity drive = children.stream().filter(child -> child.getRef().getKind().equals("drive"))
                        .findFirst().orElseThrow();
                List<FetchFrame> driveFrames = new ArrayList<>();
                stub.fetch(FetchRequest.newBuilder().setConnection(connection).setRef(drive.getRef()).build())
                        .forEachRemaining(response -> driveFrames.add(response.getFrame()));
                assertThat(driveFrames.get(0).getEntity().getScope()).isEqualTo(sites.get(0).getRef());
                Entity file = first.stream().filter(ExtractEvent::hasChange).map(event -> event.getChange().getEntity())
                        .filter(entity -> entity.getContent().hasReference()
                                && entity.getContent().getSizeBytes() < 5L * 1024 * 1024)
                        .findFirst().orElseThrow();
                List<FetchFrame> fileFrames = new ArrayList<>();
                stub.fetch(FetchRequest.newBuilder().setConnection(connection).setRef(file.getRef())
                        .setIncludeContent(true).build())
                        .forEachRemaining(response -> fileFrames.add(response.getFrame()));
                assertThat(fileFrames.get(0).getEntity().getRevisionId()).isEqualTo(file.getRevisionId());
                assertThat(fileFrames.getLast().getCompleted().getContentBytes())
                        .isEqualTo(file.getContent().getSizeBytes());
                System.out.println("[MicrosoftLiveSmokeIT] ConnectorService Fetch -> drive scoped to its site, "
                        + fileFrames.getLast().getCompleted().getContentBytes() + " bytes of one file");

                readActions(stub, connection, siteId, drive, file);
                entraGroup(stub, connection);

                PassCompleted watched = firstWatchPass(channel, connection, firstPass.getCursorsList());
                assertThat(watched.getPass()).isEqualTo(1);
                assertThat(watched.getFull()).isFalse();
                System.out.println("[MicrosoftLiveSmokeIT] ConnectorService WatchChanges -> first pass from the "
                        + "Extract cursors " + watched.getEntityCountsMap());
            } finally {
                channel.shutdownNow();
                server.shutdownNow();
            }
        }
    }

    /** Reads the site, its drives and one file again through custom actions. */
    private static void readActions(ConnectorServiceGrpc.ConnectorServiceBlockingStub stub,
            ConnectionContext connection, String siteId, Entity drive, Entity file) throws Exception {
        GetSiteResponse site = action(stub, connection, "get_site",
                GetSiteRequest.newBuilder().setSiteId(siteId).build()).unpack(GetSiteResponse.class);
        assertThat(site.getSite().getId()).isEqualTo(siteId);
        ListDrivesResponse drives = action(stub, connection, "list_drives",
                ListDrivesRequest.newBuilder().setSiteId(siteId).build()).unpack(ListDrivesResponse.class);
        assertThat(drives.getDrivesList()).extracting(Drive::getId).contains(drive.getRef().getNativeId());
        List<String> ids = MicrosoftFetch.parts(file.getRef().getNativeId(), 2, "drive_item");
        GetItemResponse item = action(stub, connection, "get_item", GetItemRequest.newBuilder()
                .setDriveId(ids.get(0)).setItemId(ids.get(1)).build()).unpack(GetItemResponse.class);
        assertThat(item.getItem().getId()).isEqualTo(ids.get(1));
        System.out.println("[MicrosoftLiveSmokeIT] ConnectorService InvokeAction -> get_site, list_drives ("
                + drives.getDrivesCount() + " drive(s)), get_item of one file");
    }

    /** Finds one Entra group through the list_groups action and reads it through Fetch with its members. */
    private static void entraGroup(ConnectorServiceGrpc.ConnectorServiceBlockingStub stub,
            ConnectionContext connection) throws Exception {
        Iterator<InvokeActionResponse> groups = stub.invokeAction(InvokeActionRequest.newBuilder()
                .setConnection(connection).setCustomActionId("list_groups")
                .setRequest(Any.pack(ListGroupsRequest.getDefaultInstance())).build());
        if (!groups.hasNext()) {
            System.out.println("[MicrosoftLiveSmokeIT] ConnectorService Fetch group -> the tenant lists no group");
            return;
        }
        String groupId = groups.next().getResult().unpack(ListGroupsResponse.class).getGroup().getId();
        groups.forEachRemaining(response -> { });
        List<FetchFrame> frames = new ArrayList<>();
        stub.fetch(FetchRequest.newBuilder().setConnection(connection)
                .setRef(MicrosoftEntities.ref(connection.getConnectionId(), "group", groupId)).build())
                .forEachRemaining(response -> frames.add(response.getFrame()));
        Entity group = frames.getFirst().getEntity();
        GraphGroupMembers members = group.getPayload().unpack(GraphGroupMembers.class);
        assertThat(members.getGroup().getId()).isEqualTo(groupId);
        assertThat(group.getAccess().getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        System.out.println("[MicrosoftLiveSmokeIT] ConnectorService Fetch group -> one Entra group with "
                + members.getMembersCount() + " direct member(s)");
    }

    /** Runs one custom action that answers one result. */
    private static Any action(ConnectorServiceGrpc.ConnectorServiceBlockingStub stub, ConnectionContext connection,
            String id, Message request) {
        List<InvokeActionResponse> frames = new ArrayList<>();
        stub.invokeAction(InvokeActionRequest.newBuilder().setConnection(connection).setCustomActionId(id)
                .setRequest(Any.pack(request)).build()).forEachRemaining(frames::add);
        assertThat(frames).as(id).hasSize(1);
        return frames.getFirst().getResult();
    }

    /** Opens a watch from cursors, waits for its first pass and ends the call. */
    private static PassCompleted firstWatchPass(ManagedChannel channel, ConnectionContext connection,
            List<ScopeCursor> since) throws InterruptedException {
        BlockingQueue<PassCompleted> passes = new LinkedBlockingQueue<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        StreamObserver<WatchChangesRequest> requests = ConnectorServiceGrpc.newStub(channel).watchChanges(
                new StreamObserver<>() {
                    @Override
                    public void onNext(WatchChangesResponse response) {
                        if (response.getEvent().hasPassCompleted()) {
                            passes.add(response.getEvent().getPassCompleted());
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                        failed.set(t);
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
        requests.onNext(WatchChangesRequest.newBuilder().setOpen(WatchOpen.newBuilder().setConnection(connection)
                .addAllSince(since).setPollInterval(com.google.protobuf.Duration.newBuilder().setSeconds(3600)))
                .build());
        PassCompleted first = passes.poll(5, TimeUnit.MINUTES);
        requests.onCompleted();
        assertThat(failed.get()).isNull();
        assertThat(first).as("the watch's first pass").isNotNull();
        return first;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String first(String preferred, String fallback) {
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        return fallback == null ? "" : fallback;
    }
}
