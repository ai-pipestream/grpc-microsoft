package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.EntityError;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.Run;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.ScopeCursor;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import microsoft.graph.connectors.contracts.grpc.AccessControlEntry;
import microsoft.graph.connectors.contracts.grpc.ConnectionManagementServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorInfoServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorOAuthServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetBasicConnectorInfoRequest;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetDataSourceSchemaRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.HealthCheckRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import microsoft.graph.connectors.contracts.grpc.Principal;
import microsoft.graph.connectors.contracts.grpc.RefreshAccessTokenRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The four GCA services against a fake connector platform core. */
class ConnectorServicesTest {

    private FakeIntegrationCore core;
    private Server connectorServer;
    private ManagedChannel connectorChannel;
    private ConnectorInfoServiceGrpc.ConnectorInfoServiceBlockingStub info;
    private ConnectionManagementServiceGrpc.ConnectionManagementServiceBlockingStub management;
    private ConnectorCrawlerServiceGrpc.ConnectorCrawlerServiceBlockingStub crawler;
    private ConnectorOAuthServiceGrpc.ConnectorOAuthServiceBlockingStub oauth;

    @BeforeEach
    void startStack() throws Exception {
        core = new FakeIntegrationCore();
        core.changes.add(FakeIntegrationCore.upsertFile("file-1", "notes.txt"));
        String connectorName = InProcessServerBuilder.generateName();
        connectorServer = ConnectorServer.withServices(InProcessServerBuilder.forName(connectorName).directExecutor(),
                        FakeIntegrationCore.PLAINTEXT, core.settings())
                .build()
                .start();
        connectorChannel = InProcessChannelBuilder.forName(connectorName).directExecutor().build();
        info = ConnectorInfoServiceGrpc.newBlockingStub(connectorChannel);
        management = ConnectionManagementServiceGrpc.newBlockingStub(connectorChannel);
        crawler = ConnectorCrawlerServiceGrpc.newBlockingStub(connectorChannel);
        oauth = ConnectorOAuthServiceGrpc.newBlockingStub(connectorChannel);
    }

    @AfterEach
    void stopStack() throws InterruptedException {
        if (connectorChannel != null) {
            connectorChannel.shutdownNow();
        }
        if (connectorServer != null) {
            connectorServer.shutdownNow();
            connectorServer.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (core != null) {
            core.close();
        }
    }

    @Test
    void reportsStableConnectorIdAndHealth() {
        assertThat(info.getBasicConnectorInfo(GetBasicConnectorInfoRequest.getDefaultInstance())
                .getConnectorId()).isEqualTo(ConnectorId.VALUE);
        assertThat(info.healthCheck(HealthCheckRequest.getDefaultInstance())).isNotNull();
    }

    @Test
    void authenticationChecksTheCoreServesTheMicrosoftConnector() {
        var auth = management.validateAuthentication(ValidateAuthenticationRequest.newBuilder()
                .setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .build());
        assertThat(auth.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(auth.getStatus().getStatusMessage()).contains(core.target(), "Microsoft connector");

        core.connectors.clear();
        core.connectors.add("confluence");
        var without = management.validateAuthentication(ValidateAuthenticationRequest.newBuilder()
                .setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .build());
        assertThat(without.getStatus().getResult()).isEqualTo(OperationResult.AuthenticationIssue);
    }

    @Test
    void customConfigurationProbesTheConnectionItNames() {
        var ok = management.validateCustomConfiguration(ValidateCustomConfigurationRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config()).build());
        assertThat(ok.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(ok.getStatus().getStatusMessage()).contains(FakeIntegrationCore.CONNECTION, "bot@contoso.com");
        assertThat(core.probeRequests).singleElement()
                .satisfies(probe -> assertThat(probe.getConnectionId()).isEqualTo(FakeIntegrationCore.CONNECTION));

        core.probe = core.probe.toBuilder().setOk(false).setErrorMessage("secret expired").build();
        var failed = management.validateCustomConfiguration(ValidateCustomConfigurationRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config()).build());
        assertThat(failed.getStatus().getResult()).isEqualTo(OperationResult.ValidationFailure);
        assertThat(failed.getStatus().getStatusMessage()).contains("secret expired");
    }

    @Test
    void aConfigurationWithoutAConnectionFailsValidation() {
        var response = management.validateCustomConfiguration(ValidateCustomConfigurationRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(CustomConfiguration.newBuilder()
                        .setConfiguration("{\"folderPath\":\"/Shared\"}"))
                .build());
        assertThat(response.getStatus().getResult()).isEqualTo(OperationResult.ValidationFailure);
        assertThat(response.getStatus().getStatusMessage()).contains("connectionId");
        assertThat(core.probeRequests).isEmpty();
    }

    @Test
    void aFullCrawlIsOneExtractRunOfTheConnectionsDriveItems() {
        var schema = management.getDataSourceSchema(GetDataSourceSchemaRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config())
                .build());
        assertThat(schema.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(schema.getDataSourceSchema().getPropertyListList())
                .extracting(p -> p.getName())
                .contains(DataSourceSchemas.TITLE, DataSourceSchemas.WEB_URL);

        List<CrawlStreamBit> bits = fullCrawl(CrawlCheckpoint.getDefaultInstance());

        assertThat(core.startRequests).singleElement().satisfies(start -> {
            assertThat(start.getConnectionId()).isEqualTo(FakeIntegrationCore.CONNECTION);
            assertThat(start.getKindsList()).containsExactlyInAnyOrder(CrawlItemMapper.DRIVE_ITEM,
                    AccessLists.SITE_ACL, AccessLists.SITE_GROUP, AccessLists.SITE_ADMINS);
            assertThat(start.getIncludeSecurity()).isTrue();
            assertThat(start.getMetadataOnly()).isTrue();
            assertThat(start.getSinceList()).isEmpty();
            assertThat(start.getOptions().unpack(ExtractOptions.class))
                    .isEqualTo(ExtractOptions.newBuilder().setFollowAccess(true).build());
        });
        assertThat(bits).anyMatch(bit -> bit.hasCrawlItem()
                && bit.getCrawlItem().getItemId().equals("drive-1/file-1"));
        assertThat(cursorsOf(bits.get(bits.size() - 1).getCrawlProgressMarker())).isEqualTo(core.cursors);
        assertThat(bits).allMatch(bit -> bit.getStatus().getResult() == OperationResult.Success);
    }

    @Test
    void aFolderPathBecomesTheRunsExtractOptions() throws Exception {
        crawler.getCrawlStream(GetCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(CustomConfiguration.newBuilder().setConfiguration(
                        "{\"connectionId\":\"" + FakeIntegrationCore.CONNECTION
                                + "\",\"folderPath\":\"/Shared\"}"))
                .build()).forEachRemaining(bit -> { });

        assertThat(core.startRequests.get(0).getOptions().unpack(ExtractOptions.class))
                .isEqualTo(ExtractOptions.newBuilder().setFolderPath("/Shared").setFollowAccess(true).build());
    }

    @Test
    void incrementalCrawlResumesFromTheStoredCursors() {
        core.changes.add(FakeIntegrationCore.upsertFile("file-2", "more-notes.txt"));
        List<ScopeCursor> stored = List.of(FakeIntegrationCore.cursor("cursor-0"));
        core.cursors.clear();
        core.cursors.add(FakeIntegrationCore.cursor("cursor-2"));

        List<IncrementalCrawlStreamBit> bits = incremental(GetIncrementalCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config())
                .setCrawlProgressMarker(marker(stored))
                .build());

        // The stored cursors go back to the core, so the run is a delta pass
        // and carries the deletes since the last one.
        assertThat(core.startRequests).singleElement()
                .satisfies(start -> assertThat(start.getSinceList()).isEqualTo(stored));
        assertThat(bits).allMatch(bit -> bit.getStatus().getResult() == OperationResult.Success);
        // A checkpoint written before the run ends still names the cursors
        // the run started from: a crawl resumed from it replays this pass.
        assertThat(bits.subList(0, bits.size() - 2))
                .isNotEmpty()
                .allMatch(IncrementalCrawlStreamBit::hasCrawlItem)
                .extracting(bit -> cursorsOf(bit.getCrawlProgressMarker()))
                .containsOnly(stored);
        assertThat(bits.subList(bits.size() - 2, bits.size()))
                .extracting(bit -> cursorsOf(bit.getCrawlProgressMarker())).containsOnly(core.cursors);
        assertThat(bits.get(bits.size() - 2).hasCrawlItem())
                .as("the agent stores no checkpoint of a bit without an item").isTrue();
    }

    @Test
    void incrementalCrawlWithoutACursorIsAFullEnumeration() {
        core.changes.add(FakeIntegrationCore.upsertFile("file-2", "more-notes.txt"));
        List<IncrementalCrawlStreamBit> bits = incremental(GetIncrementalCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config())
                .setPreviousCrawlStartTimeInUtc(com.google.protobuf.Timestamp.newBuilder().setSeconds(1_700_000_000))
                .build());

        assertThat(core.startRequests.get(0).getSinceList()).isEmpty();
        // The previous crawl's start time is not a resume cursor and is
        // never stored as one.
        assertThat(bits.subList(0, bits.size() - 2))
                .isNotEmpty()
                .extracting(bit -> bit.getCrawlProgressMarker().getCustomMarkerData())
                .containsOnly("");
        assertThat(bits.subList(bits.size() - 2, bits.size()))
                .extracting(bit -> cursorsOf(bit.getCrawlProgressMarker())).containsOnly(core.cursors);
        assertThat(bits.get(bits.size() - 2).hasCrawlItem())
                .as("the agent stores no checkpoint of a bit without an item").isTrue();
    }

    @Test
    void fullCrawlEnumeratesEverythingAndKeepsTheStoredCursorsUntilItEnds() {
        core.changes.add(FakeIntegrationCore.upsertFile("file-2", "more-notes.txt"));
        CrawlCheckpoint stored = marker(List.of(FakeIntegrationCore.cursor("cursor-0")));

        List<CrawlStreamBit> bits = fullCrawl(stored);

        // A full crawl never asks for a delta pass.
        assertThat(core.startRequests.get(0).getSinceList()).isEmpty();
        assertThat(bits.subList(0, bits.size() - 2))
                .isNotEmpty()
                .extracting(bit -> bit.getCrawlProgressMarker().getCustomMarkerData())
                .containsOnly(stored.getCustomMarkerData());
        assertThat(bits.subList(bits.size() - 2, bits.size()))
                .extracting(bit -> cursorsOf(bit.getCrawlProgressMarker())).containsOnly(core.cursors);
        assertThat(bits.get(bits.size() - 2).hasCrawlItem())
                .as("the agent stores no checkpoint of a bit without an item").isTrue();
    }

    @Test
    void aRunThatDoesNotCompleteFailsTheCrawlWithoutANewCheckpoint() {
        CrawlCheckpoint stored = marker(List.of(FakeIntegrationCore.cursor("cursor-0")));
        core.endState = RunState.RUN_STATE_FAILED;
        core.runError = "include_security needs a certificate";

        List<IncrementalCrawlStreamBit> incremental = incremental(GetIncrementalCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config())
                .setCrawlProgressMarker(stored)
                .build());
        IncrementalCrawlStreamBit last = incremental.get(incremental.size() - 1);
        assertThat(last.getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
        assertThat(last.getStatus().getStatusMessage()).contains("RUN_STATE_FAILED",
                "include_security needs a certificate");
        // No bit of the failed run moves the stored cursors.
        assertThat(incremental)
                .filteredOn(IncrementalCrawlStreamBit::hasCrawlProgressMarker)
                .extracting(bit -> bit.getCrawlProgressMarker().getCustomMarkerData())
                .containsOnly(stored.getCustomMarkerData());

        core.completes = false;
        List<CrawlStreamBit> full = fullCrawl(CrawlCheckpoint.getDefaultInstance());
        assertThat(full.get(full.size() - 1).getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
        assertThat(full.get(full.size() - 1).getStatus().getStatusMessage())
                .contains(ConnectorCrawlerServiceImpl.NO_COMPLETION);
    }

    @Test
    void everyItemOfACrawlCarriesTheListOfItsReaders() {
        List<CrawlStreamBit> full = fullCrawl(CrawlCheckpoint.getDefaultInstance());
        List<IncrementalCrawlStreamBit> changed = incremental(GetIncrementalCrawlStreamRequest.newBuilder()
                .setAuthenticationData(FakeIntegrationCore.CREDENTIALS).setCustomConfiguration(config()).build());

        assertThat(full).hasSize(2);
        assertThat(full.getFirst().getCrawlItem().getContentItem().getAccessList().getEntriesList())
                .singleElement().satisfies(entry -> {
                    assertThat(entry.getAccessType()).isEqualTo(AccessControlEntry.AclAccessType.Grant);
                    assertThat(entry.getPrincipal().getType()).isEqualTo(Principal.PrincipalType.User);
                    assertThat(entry.getPrincipal().getValue()).isEqualTo(SitePermissions.entraId(SitePermissions.READER));
                });
        assertThat(changed).hasSize(2);
        assertThat(changed.getFirst().getCrawlItem().getContentItem())
                .isEqualTo(full.getFirst().getCrawlItem().getContentItem());
    }

    @Test
    void anItemWhoseReadersWereNotReadInFullSaysWhatIsMissing() {
        core.permissions.clear();
        core.permissions.add(SitePermissions.admins(SitePermissions.COMPLETE));
        core.permissions.add(SitePermissions.acl(SitePermissions.UNAVAILABLE));

        List<CrawlStreamBit> bits = fullCrawl(CrawlCheckpoint.getDefaultInstance());

        assertThat(bits.getFirst().getCrawlItem().getContentItem().getAccessList().getEntriesList())
                .singleElement().satisfies(entry -> {
                    assertThat(entry.getAccessType()).isEqualTo(AccessControlEntry.AclAccessType.Deny);
                    assertThat(entry.getPrincipal().getType()).isEqualTo(Principal.PrincipalType.Everyone);
                });
        assertThat(bits.getFirst().getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(bits.getFirst().getStatus().getStatusMessage())
                .contains("readers of drive-1/file-1", SitePermissions.LIBRARY_ACL);
        assertThat(bits.getLast().getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(bits.getLast().getStatus().getStatusMessage()).contains("readers not known in full for 1");
    }

    @Test
    void aStatusNamesOnlyTheFirstPermissionsThatWereNotRead() {
        core.permissions.clear();
        core.permissions.add(SitePermissions.admins(SitePermissions.COMPLETE));
        core.permissions.add(SitePermissions.acl(SitePermissions.COMPLETE, IntStream.range(100, 110)
                .mapToObj(id -> SitePermissions.grant(SitePermissions.siteGroup(id), SitePermissions.READ))
                .toArray(SiteRoleAssignment[]::new)));

        List<CrawlStreamBit> bits = fullCrawl(CrawlCheckpoint.getDefaultInstance());

        assertThat(bits.getFirst().getStatus().getStatusMessage()).contains("group 100 ", "group 104 ", "and 5 more")
                .doesNotContain("group 105 ");
    }

    @Test
    void aRunThatCouldNotReadEverythingIsNoSuccessfulFullCrawl() {
        core.errors = 2;

        List<CrawlStreamBit> full = fullCrawl(CrawlCheckpoint.getDefaultInstance());

        // GCA deletes what a successful full crawl did not return.
        assertThat(full).hasSize(2);
        assertThat(full.getFirst().getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(full.getLast().getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
        assertThat(full.getLast().getStatus().getStatusMessage()).contains("emitted 1", "2 could not be read");
        assertThat(cursorsOf(full.getLast().getCrawlProgressMarker())).isEqualTo(core.cursors);

        List<IncrementalCrawlStreamBit> changed = incremental(GetIncrementalCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config()).build());

        assertThat(changed.getLast().getStatus().getResult()).isEqualTo(OperationResult.PartialSuccess);
        assertThat(changed.getLast().getStatus().getStatusMessage()).contains("2 could not be read");
        assertThat(cursorsOf(changed.getLast().getCrawlProgressMarker())).isEqualTo(core.cursors);
    }

    @Test
    void theEndOfACrawlNamesWhatItCouldNotReadAndWhy() {
        for (int drive = 1; drive <= 5; drive++) {
            core.unread.add(EntityError.newBuilder()
                    .setRef(EntityRef.newBuilder().setKind("drive").setNativeId("drive-" + drive))
                    .setStatus(com.google.rpc.Status.newBuilder().setCode(Status.Code.NOT_FOUND.value())
                            .setMessage("the drive has no folder /Shaerd")).build());
        }

        assertThat(fullCrawl(CrawlCheckpoint.getDefaultInstance()).getLast().getStatus().getStatusMessage())
                .contains("5 could not be read: drive drive-1: the drive has no folder /Shaerd; drive drive-2",
                        "drive-3", "and 2 more")
                .doesNotContain("drive-4");
    }

    @Test
    void aSecondStreamOfTheSameCrawlFollowsTheRunOfTheFirst() {
        List<CrawlStreamBit> first = fullCrawl(CrawlCheckpoint.getDefaultInstance());
        core.active = Run.newBuilder().setRunId("run-1").setRequest(core.startRequests.getFirst()).build();

        assertThat(fullCrawl(CrawlCheckpoint.getDefaultInstance())).isEqualTo(first);
    }

    @Test
    void aCrawlWhileAnotherRunCoversTheConnectionIsTriedAgainLater() {
        core.active = Run.newBuilder().setRunId("run-9")
                .setRequest(StartExtractRequest.newBuilder().setConnectionId(FakeIntegrationCore.CONNECTION)).build();

        // GCA gives a connection up after a ValidationFailure.
        assertThat(fullCrawl(CrawlCheckpoint.getDefaultInstance())).singleElement().satisfies(bit -> {
            assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
            assertThat(bit.getStatus().getStatusMessage()).contains("run-9");
            assertThat(bit.getStatus().getRetryInfo().getNumberOfRetries()).isPositive();
            assertThat(bit.getStatus().getRetryInfo().getPauseBetweenRetriesInMilliseconds()).isPositive();
        });
        assertThat(incremental(GetIncrementalCrawlStreamRequest.newBuilder()
                .setAuthenticationData(FakeIntegrationCore.CREDENTIALS).setCustomConfiguration(config()).build()))
                .singleElement().satisfies(bit -> assertThat(bit.getStatus().getResult())
                        .isEqualTo(OperationResult.DatasourceError));
    }

    @Test
    void aFolderNoDocumentLibraryHasFailsValidation() {
        assertThat(validated("/Shared").getResult()).isEqualTo(OperationResult.Success);
        assertThat(validated("/Shared").getStatusMessage()).contains("/Shared");
        assertThat(validated("/Shaerd").getResult()).isEqualTo(OperationResult.ValidationFailure);
        assertThat(validated("/Shaerd").getStatusMessage()).contains("/Shaerd", FakeIntegrationCore.CONNECTION);
    }

    private OperationStatus validated(String folderPath) {
        return management.validateCustomConfiguration(ValidateCustomConfigurationRequest.newBuilder()
                .setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(CustomConfiguration.newBuilder().setConfiguration("{\"connectionId\":\""
                        + FakeIntegrationCore.CONNECTION + "\",\"folderPath\":\"" + folderPath + "\"}"))
                .build()).getStatus();
    }

    @Test
    void aCheckpointThatWouldNotFitTheNextCrawlsMessagesFailsTheCrawl() {
        core.cursors.clear();
        core.cursors.add(FakeIntegrationCore.cursor("c".repeat(ConnectorCrawlerServiceImpl.MARKER_BYTES)));

        List<CrawlStreamBit> bits = fullCrawl(CrawlCheckpoint.getDefaultInstance());

        assertThat(bits.getLast().getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
        assertThat(bits.getLast().getStatus().getStatusMessage()).contains("checkpoint", "fewer sites");
    }

    @Test
    void aMarkerThisAdapterDidNotWriteFailsTheIncrementalCrawl() {
        List<IncrementalCrawlStreamBit> bits = incremental(GetIncrementalCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config())
                .setCrawlProgressMarker(CrawlCheckpoint.newBuilder().setCustomMarkerData("not base64 !"))
                .build());

        assertThat(bits).singleElement().satisfies(bit -> {
            assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.ValidationFailure);
            assertThat(bit.getStatus().getStatusMessage()).contains("marker");
        });
        assertThat(core.startRequests).isEmpty();
    }

    @Test
    void aRefusedRunIsAnAuthenticationIssue() {
        core.startError = Status.PERMISSION_DENIED.withDescription("nope");

        List<CrawlStreamBit> bits = fullCrawl(CrawlCheckpoint.getDefaultInstance());

        assertThat(bits).singleElement().satisfies(bit -> assertThat(bit.getStatus().getResult())
                .isEqualTo(OperationResult.AuthenticationIssue));
    }

    @Test
    void anOauthRefreshHasNothingToRefresh() {
        var response = oauth.refreshAccessToken(RefreshAccessTokenRequest.newBuilder()
                .setAuthenticationData(FakeIntegrationCore.CREDENTIALS).build());
        assertThat(response.getStatus().getResult()).isEqualTo(OperationResult.Success);
        assertThat(response.hasRefreshedCredentialData()).isFalse();
    }

    @Test
    void invalidCustomConfigurationFailsValidation() {
        var response = management.validateCustomConfiguration(ValidateCustomConfigurationRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(CustomConfiguration.newBuilder().setConfiguration("not-json"))
                .build());
        assertThat(response.getStatus().getResult()).isEqualTo(OperationResult.ValidationFailure);
    }

    private List<CrawlStreamBit> fullCrawl(CrawlCheckpoint stored) {
        List<CrawlStreamBit> bits = new ArrayList<>();
        crawler.getCrawlStream(GetCrawlStreamRequest.newBuilder().setAuthenticationData(FakeIntegrationCore.CREDENTIALS)
                .setCustomConfiguration(config())
                .setCrawlProgressMarker(stored)
                .build()).forEachRemaining(bits::add);
        return bits;
    }

    private List<IncrementalCrawlStreamBit> incremental(GetIncrementalCrawlStreamRequest request) {
        List<IncrementalCrawlStreamBit> bits = new ArrayList<>();
        crawler.getIncrementalCrawlStream(request).forEachRemaining(bits::add);
        return bits;
    }

    private CustomConfiguration config() {
        return CustomConfiguration.newBuilder().setConfiguration(FakeIntegrationCore.config(false)).build();
    }

    private static CrawlCheckpoint marker(List<ScopeCursor> cursors) {
        return CrawlCheckpoint.newBuilder().setCustomMarkerData(ConnectorCrawlerServiceImpl.marker(cursors)).build();
    }

    private static List<ScopeCursor> cursorsOf(CrawlCheckpoint checkpoint) {
        return ConnectorCrawlerServiceImpl.cursors(checkpoint.getCustomMarkerData());
    }
}
