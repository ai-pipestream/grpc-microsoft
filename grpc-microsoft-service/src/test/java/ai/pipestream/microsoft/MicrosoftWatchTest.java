package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;

import ai.pipestream.integration.v1.Action;
import ai.pipestream.integration.v1.ActionSupport;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DescribeRequest;
import ai.pipestream.integration.v1.EntityKind;
import ai.pipestream.integration.v1.PassCompleted;
import ai.pipestream.integration.v1.WatchAck;
import ai.pipestream.integration.v1.WatchChangesRequest;
import ai.pipestream.integration.v1.WatchChangesResponse;
import ai.pipestream.integration.v1.WatchOpen;
import ai.pipestream.microsoft.v1.ChangeNotification;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.LifecycleEvent;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.Duration;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** WatchChanges of the Microsoft ConnectorService against a fake Graph and Entra. */
class MicrosoftWatchTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private final NotificationBus bus = new NotificationBus();
    private Server server;
    private ManagedChannel channel;

    /** Frames of one call, and how it ended. */
    private static final class Frames implements StreamObserver<WatchChangesResponse> {
        final List<WatchChangesResponse> sent = new CopyOnWriteArrayList<>();
        final CountDownLatch ended = new CountDownLatch(1);
        volatile Throwable error;

        @Override
        public void onNext(WatchChangesResponse response) {
            sent.add(response);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
            ended.countDown();
        }

        @Override
        public void onCompleted() {
            ended.countDown();
        }

        List<PassCompleted> passes() {
            return sent.stream().filter(r -> r.getEvent().hasPassCompleted())
                    .map(r -> r.getEvent().getPassCompleted()).toList();
        }
    }

    @BeforeEach
    void start() throws Exception {
        graph = FakeGraphServer.start();
        graph.stub(TOKEN, "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        service = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                GrpcTransport.from(Map.of()), MicrosoftSessions.newHttpClient(),
                InstantSource.system());
        service.notifications(bus, "process-tenant");
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        service.close();
        graph.close();
    }

    private ConnectionContext siteA() {
        return ConnectionContext.newBuilder().setConnectionId("conn-1")
                .setSettings(Any.pack(ConnectorSettings.newBuilder().setTenantId("tenant-1").setClientId("client-1")
                        .setGraphBaseUrl(graph.baseUrl()).setAuthority(graph.baseUrl()).addSiteIds("site-a").build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientSecret("s3cret").build())).build();
    }

    private String link(String token) {
        return graph.baseUrl() + "/drives/drive-1/root/delta?token=" + token;
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 1000 && !condition.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void describeDeclaresWatchWithExtractOptionsOnEveryKindAPassEmits() {
        List<EntityKind> kinds = ConnectorServiceGrpc.newBlockingStub(channel)
                .describe(DescribeRequest.getDefaultInstance()).getConnector().getKindsList();

        for (EntityKind kind : kinds) {
            List<String> options = kind.getActionsList().stream()
                    .filter(action -> action.getAction() == Action.ACTION_WATCH)
                    .map(ActionSupport::getOptionsType).toList();
            assertThat(options).as(kind.getKind()).isEqualTo(MicrosoftExtract.EXTRACTED.contains(kind.getKind())
                    ? List.of(ExtractOptions.getDescriptor().getFullName()) : List.of());
        }
    }

    @Test
    void aFullPassAtStartThenAPassFromItsCursorsEachPollInterval() throws Exception {
        graph.stub("/sites/site-a", MicrosoftFixtures.siteJson("site-a", "a"));
        graph.stub("/sites/site-a/drives", MicrosoftFixtures.drivesJson(MicrosoftFixtures.driveJson("drive-1",
                "Docs")));
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("d1"),
                MicrosoftFixtures.rootJson("drive-1"), MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        graph.stub("/drives/drive-1/root/delta?token=d1", MicrosoftFixtures.deltaJson(link("d1"),
                MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        Frames frames = new Frames();
        StreamObserver<WatchChangesRequest> requests = ConnectorServiceGrpc.newStub(channel).watchChanges(frames);

        requests.onNext(WatchChangesRequest.newBuilder().setOpen(WatchOpen.newBuilder().setConnection(siteA())
                .setPollInterval(Duration.newBuilder().setNanos(50_000_000))).build());
        await(() -> frames.passes().size() >= 2);
        requests.onNext(WatchChangesRequest.newBuilder().setAck(WatchAck.newBuilder()
                .setThroughSequence(frames.sent.getLast().getSequence())).build());
        requests.onCompleted();

        assertThat(frames.ended.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(frames.error).isNull();
        PassCompleted first = frames.passes().get(0);
        PassCompleted second = frames.passes().get(1);
        assertThat(first.getPass()).isEqualTo(1);
        assertThat(first.getFull()).isTrue();
        assertThat(second.getPass()).isEqualTo(2);
        assertThat(second.getFull()).isFalse();
        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).extracting(FakeGraphServer.RecordedRequest::query)
                .contains("token=d1");
        for (int i = 0; i < frames.sent.size(); i++) {
            assertThat(frames.sent.get(i).getSequence()).isEqualTo(i + 1L);
        }
    }

    @Test
    void anOpenTheConnectorCannotRunEndsTheCall() throws Exception {
        Frames frames = new Frames();
        StreamObserver<WatchChangesRequest> requests = ConnectorServiceGrpc.newStub(channel).watchChanges(frames);

        requests.onNext(WatchChangesRequest.newBuilder().setOpen(WatchOpen.newBuilder().setConnection(siteA())
                .setIncludeSecurity(true)).build());

        assertThat(frames.ended.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(Status.fromThrowable(frames.error).getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(frames.sent).isEmpty();
        requests.onCompleted();
    }

    @Test
    void aNotificationForTheWatchedTenantStartsTheNextPassAtOnce() throws Exception {
        graph.stub("/sites/site-a", MicrosoftFixtures.siteJson("site-a", "a"));
        graph.stub("/sites/site-a/drives", MicrosoftFixtures.drivesJson(MicrosoftFixtures.driveJson("drive-1",
                "Docs")));
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("d1"),
                MicrosoftFixtures.rootJson("drive-1"), MicrosoftFixtures.fileJson("file-1", "notes.txt", "drive-1")));
        graph.stub("/drives/drive-1/root/delta?token=d1", MicrosoftFixtures.deltaJson(link("d2"),
                MicrosoftFixtures.fileJson("file-1", "renamed.txt", "drive-1")));
        Frames frames = new Frames();
        StreamObserver<WatchChangesRequest> requests = ConnectorServiceGrpc.newStub(channel).watchChanges(frames);

        requests.onNext(WatchChangesRequest.newBuilder().setOpen(WatchOpen.newBuilder().setConnection(siteA())
                .setPollInterval(Duration.newBuilder().setSeconds(3_600))).build());
        await(() -> frames.passes().size() == 1);
        bus.publish(ChangeNotification.newBuilder().setTenantId("other-tenant").setResource("drives/x/root")
                .build());
        bus.publish(ChangeNotification.newBuilder().setTenantId("tenant-1")
                .setLifecycleEvent(LifecycleEvent.LIFECYCLE_EVENT_REAUTHORIZATION_REQUIRED).build());
        Thread.sleep(2_500);
        int afterIgnored = frames.passes().size();
        bus.publish(ChangeNotification.newBuilder().setTenantId("TENANT-1").setResource("drives/drive-1/root")
                .build());
        await(() -> frames.passes().size() == 2);
        requests.onCompleted();

        assertThat(frames.ended.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(frames.error).isNull();
        assertThat(afterIgnored).isEqualTo(1);
        assertThat(frames.passes().get(1).getFull()).isFalse();
        assertThat(graph.requestsTo("/drives/drive-1/root/delta")).extracting(FakeGraphServer.RecordedRequest::query)
                .contains("token=d1");
    }

    @Test
    void aNotificationOfTheProcessConnectionStartsAPassOfAWatchOnItsTenant() throws Exception {
        graph.stub("/sites/site-a", MicrosoftFixtures.siteJson("site-a", "a"));
        graph.stub("/sites/site-a/drives", MicrosoftFixtures.drivesJson(MicrosoftFixtures.driveJson("drive-1",
                "Docs")));
        graph.stub("/drives/drive-1/root/delta", MicrosoftFixtures.deltaJson(link("d1"),
                MicrosoftFixtures.rootJson("drive-1")));
        graph.stub("/drives/drive-1/root/delta?token=d1", MicrosoftFixtures.deltaJson(link("d1")));
        service.notifications(bus, "tenant-1");
        Frames frames = new Frames();
        StreamObserver<WatchChangesRequest> requests = ConnectorServiceGrpc.newStub(channel).watchChanges(frames);

        requests.onNext(WatchChangesRequest.newBuilder().setOpen(WatchOpen.newBuilder().setConnection(siteA())
                .setPollInterval(Duration.newBuilder().setSeconds(3_600))).build());
        await(() -> frames.passes().size() == 1);
        bus.publish(ChangeNotification.newBuilder().setTenantId("9b1c-guid").setResource("drives/drive-1/root")
                .setLifecycleEvent(LifecycleEvent.LIFECYCLE_EVENT_MISSED).build());
        await(() -> frames.passes().size() == 2);
        requests.onCompleted();

        assertThat(frames.ended.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(frames.error).isNull();
    }
}
