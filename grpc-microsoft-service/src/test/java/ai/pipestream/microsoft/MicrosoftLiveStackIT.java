package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.integration.sinks.v1.FilesystemSinkSettings;
import ai.pipestream.integration.sinks.v1.OkfSinkSettings;
import ai.pipestream.integration.v1.Asset;
import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.Connection;
import ai.pipestream.integration.v1.CreateConnectionRequest;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.PutSinkBindingRequest;
import ai.pipestream.integration.v1.RegisterConnectorRequest;
import ai.pipestream.integration.v1.RegisterSinkRequest;
import ai.pipestream.integration.v1.RunState;
import ai.pipestream.integration.v1.SinkBinding;
import ai.pipestream.integration.v1.SinkDelivery;
import ai.pipestream.integration.v1.StartExtractRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SitePrincipal;
import ai.pipestream.okf.warc.WarcParse;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.Duration;
import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import microsoft.graph.connectors.contracts.grpc.CrawlItem;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Extract passes over the test site through the deployed images: the core,
 * the OKF sink and this connector, each in its container, under TLS and with
 * caller tokens, then crawls of the same connection through the Copilot
 * adapter. It reads the tenant and writes nothing there. Runs in
 * {@code liveStackTest}, which {@code scripts/live-stack.sh} starts with the
 * stack; skips without {@code STACK_DIR} or {@code MICROSOFT_SITE_ID}.
 */
class MicrosoftLiveStackIT {

    /** The directory of the stack: its certificates and its bundles. */
    private static final String ENV_STACK_DIR = "STACK_DIR";
    /** The token the core takes from this test. */
    private static final String ENV_OPERATOR_TOKEN = "OPERATOR_TOKEN";
    /** The port the core is published at. */
    private static final String ENV_CORE_PORT = "CORE_PORT";

    private static final String CONNECTION = "live-stack";
    private static final String BINDING = "live-stack-okf";
    private static final java.time.Duration DELIVERED_WITHIN = java.time.Duration.ofMinutes(10);
    private static final java.time.Duration WRITTEN_WITHIN = java.time.Duration.ofMinutes(2);
    /** Longer than the bundle's quiet time and the sink's check for due bundles together. */
    private static final java.time.Duration SETTLED = java.time.Duration.ofSeconds(5);
    private static final java.time.Duration BETWEEN_LOOKS = java.time.Duration.ofMillis(500);

    private final Map<String, String> env = System.getenv();
    private MicrosoftConnectorConfig config;
    private boolean security;
    private Path bundle;
    private GrpcTransport transport;
    private String target;
    private ManagedChannel channel;
    private CoreClient core;

    @BeforeEach
    void connect() {
        String stack = env.getOrDefault(ENV_STACK_DIR, "");
        assumeTrue(!stack.isBlank(), "no " + ENV_STACK_DIR + "; skipping");
        assumeTrue(!env.getOrDefault(MicrosoftConnectorConfig.ENV_SITE_ID, "").isBlank(),
                "no MICROSOFT_SITE_ID; skipping");
        config = MicrosoftConnectorConfig.fromEnvironment();
        security = !env.getOrDefault(MicrosoftConnectorConfig.ENV_CLIENT_CERT_PEM, "").isBlank();
        bundle = Path.of(stack, "bundles", "microsoft", CONNECTION);
        transport = GrpcTransport.from(Map.of(
                GrpcTransport.ENV_TLS_TRUST_FILE, Path.of(stack, "tls", "ca.pem").toString(),
                GrpcTransport.ENV_CALL_TOKEN, env.getOrDefault(ENV_OPERATOR_TOKEN, "")));
        target = "localhost:" + env.getOrDefault(ENV_CORE_PORT, "9098");
        channel = transport.channel(target).build();
        core = new CoreClient(channel, CONNECTION);
        CatalogServiceGrpc.CatalogServiceBlockingStub catalog = CatalogServiceGrpc.newBlockingStub(channel);
        catalog.registerConnector(RegisterConnectorRequest.newBuilder().setEndpoint("connector:9096").build());
        catalog.registerSink(RegisterSinkRequest.newBuilder().setEndpoint("sinks:9099").build());
        catalog.createConnection(CreateConnectionRequest.newBuilder().setConnection(Connection.newBuilder()
                .setConnectionId(CONNECTION).setConnectorId("microsoft").setDisplayName("Test site")
                .setSettings(Any.pack(settings())).setSecrets(Any.pack(secrets()))).build());
        catalog.putSinkBinding(PutSinkBindingRequest.newBuilder().setBinding(SinkBinding.newBuilder()
                .setBindingId(BINDING).setSinkId("okf").setConnectionId(CONNECTION)
                .setSettings(Any.pack(OkfSinkSettings.newBuilder()
                        .setFilesystem(FilesystemSinkSettings.newBuilder().setDirectory("/bundles"))
                        .setQuiet(Duration.newBuilder().setSeconds(1)).build()))).build());
    }

    private ConnectorSettings settings() {
        return ConnectorSettings.newBuilder().setTenantId(config.tenantId()).setClientId(config.clientId())
                .addSiteIds(config.siteId()).setGraphBaseUrl(config.graphBaseUrl())
                .setAuthority(env.getOrDefault(MicrosoftConnectorConfig.ENV_AUTHORITY, "")).build();
    }

    private ConnectorSecrets secrets() {
        return security
                ? ConnectorSecrets.newBuilder()
                        .setClientCertificatePem(env.get(MicrosoftConnectorConfig.ENV_CLIENT_CERT_PEM)).build()
                : ConnectorSecrets.newBuilder().setClientSecret(config.clientSecret()).build();
    }

    @AfterEach
    void disconnect() {
        if (channel != null) {
            channel.shutdownNow();
        }
    }

    @Test
    void aPassReachesTheBundleWithTheBytesOfItsFilesAndTheNextOnesDeliverNothing() throws Exception {
        pass(false);
        Map<String, Asset> first = delivered();
        report("a full pass" + (security ? " with security" : " without security"), kinds(first)
                + ", every row delivered to the OKF sink");

        List<WarcParse.Record> archive = archiveOf(first.size());
        int files = compareFiles(first, archive);
        report("the bundle", first.size() + " concepts; the bytes of " + files
                + " file(s) are those Graph serves");
        FileTime written = Files.getLastModifiedTime(bundle.resolve("bundle.zip"));

        pass(true);
        assertNothingNew(first, written);
        report("a pass from the stored cursors", "no new row, no delivery, the bundle not written again");

        pass(false);
        assertNothingNew(first, written);
        report("a second full pass", "no new row, no delivery, the bundle not written again");

        crawlForCopilot(first);
        assertNothingNew(first, written);
        report("after the Copilot crawls", "no new row, no delivery, the bundle not written again");
    }

    /**
     * Crawls the connection through the Copilot adapter: refused without its
     * secret or for another connection, else every drive item of the ledger
     * with its readers and the fixture file with its text, then not that file
     * in a crawl of what changed since. A connection without a certificate
     * cannot read who may read, so its crawl fails.
     */
    private void crawlForCopilot(Map<String, Asset> rows) throws IOException, InterruptedException {
        try (CopilotAgent agent = new CopilotAgent(transport, target, CONNECTION)) {
            assertThat(agent.validateAuthentication("another secret").getResult())
                    .isEqualTo(OperationResult.AuthenticationIssue);
            assertThat(agent.crawl("another secret", CONNECTION)).singleElement().satisfies(bit ->
                    assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.AuthenticationIssue));
            assertThat(agent.crawl(CopilotAgent.SECRET, "another")).singleElement().satisfies(bit ->
                    assertThat(bit.getStatus().getResult()).isEqualTo(OperationResult.ValidationFailure));
            report("the Copilot adapter", "refuses another secret and another connection");

            assertThat(agent.validateAuthentication(CopilotAgent.SECRET).getResult())
                    .isEqualTo(OperationResult.Success);
            assertThat(agent.validateConfiguration(CONNECTION).getResult()).isEqualTo(OperationResult.Success);
            List<CrawlStreamBit> bits = agent.crawl(CopilotAgent.SECRET, CONNECTION);
            CrawlStreamBit last = bits.getLast();
            if (!security) {
                assertThat(bits).noneMatch(CrawlStreamBit::hasCrawlItem);
                assertThat(last.getStatus().getResult()).isEqualTo(OperationResult.DatasourceError);
                assertThat(last.getStatus().getStatusMessage()).contains("certificate");
                report("a full crawl without a certificate", "refused: " + last.getStatus().getStatusMessage());
                return;
            }
            assertThat(last.getStatus().getResult()).as("%s", last.getStatus()).isEqualTo(OperationResult.Success);
            Map<String, CrawlItem> items = bits.stream().filter(CrawlStreamBit::hasCrawlItem)
                    .map(CrawlStreamBit::getCrawlItem)
                    .collect(Collectors.toMap(CrawlItem::getItemId, Function.identity()));
            List<Asset> driveItems = rows.values().stream()
                    .filter(row -> row.getRef().getKind().equals("drive_item")).toList();
            assertThat(items.keySet()).containsExactlyInAnyOrderElementsOf(
                    driveItems.stream().map(row -> row.getRef().getNativeId()).toList());
            Asset fixture = driveItems.stream().filter(row -> row.getTitle().equals(MicrosoftLiveFixtureIT.FILE_NAME))
                    .findFirst().orElseThrow();
            assertThat(items.get(fixture.getRef().getNativeId()).getContentItem().getContent().getContentValue())
                    .isEqualTo(new String(download(fixture), StandardCharsets.UTF_8));
            assertThat(last.getStatus().getStatusMessage()).doesNotContain("readers");
            List<String> admins = rows.values().stream().map(Asset::getRef)
                    .filter(ref -> ref.getKind().equals("site_admins")).flatMap(ref -> admins(ref).stream()).toList();
            assertThat(admins).as("the administrators of the site").isNotEmpty();
            assertThat(items.values()).allSatisfy(item -> assertThat(CopilotAgent.readers(item.getContentItem()))
                    .containsAll(admins).allMatch(entry -> entry.startsWith("Grant ")));
            report("a full crawl with the secret", items.size() + " items, each with its readers, the fixture file"
                    + " with its text");

            List<IncrementalCrawlStreamBit> since = agent.crawlSince(last.getCrawlProgressMarker(), CONNECTION);
            assertThat(since.getLast().getStatus().getResult()).as("%s", since.getLast().getStatus())
                    .isEqualTo(OperationResult.Success);
            List<String> again = since.stream().filter(IncrementalCrawlStreamBit::hasCrawlItem)
                    .map(bit -> bit.getCrawlItem().getItemId()).toList();
            assertThat(again).as("Graph lists the root of a drive in every delta")
                    .hasSizeLessThanOrEqualTo(Math.toIntExact(kinds(rows).get("drive")))
                    .doesNotContain(fixture.getRef().getNativeId());
            report("a crawl of what changed since", again.size() + " item(s), not the fixture file");
        }
    }

    /** The entries of an access list for a site's administrators. */
    private List<String> admins(EntityRef site) {
        try {
            return core.fetch(site).getPayload().unpack(SiteAdmins.class).getAdminsList().stream()
                    .map(SitePrincipal::getUserPrincipalName).filter(user -> !user.isEmpty())
                    .map(user -> "Grant User " + user).toList();
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private void pass(boolean resume) {
        CoreClient.Finished pass = core.extract(StartExtractRequest.newBuilder().setResume(resume)
                .setReconcile(!resume).setIncludeSecurity(security)
                .setOptions(Any.pack(ExtractOptions.newBuilder().setIncludeLists(true).build())).build());
        assertThat(pass.errors()).isEmpty();
        assertThat(pass.run().getState()).as("%s", pass.run().getError()).isEqualTo(RunState.RUN_STATE_COMPLETED);
        report(resume ? "Extract from the cursors" : "Extract in full", "sent " + pass.run().getEntityCountsMap());
    }

    /**
     * Waits until the sink acknowledged the last change of every row, and
     * fails when it refused one. A refresh of a row's access is not sent to
     * this binding, which does not resolve access.
     */
    private Map<String, Asset> delivered() throws InterruptedException {
        Instant end = Instant.now().plus(DELIVERED_WITHIN);
        while (true) {
            Map<String, Asset> rows = core.assets();
            assertThat(rows.keySet()).isNotEmpty();
            assertThat(rows.entrySet().stream().filter(row -> delivery(row.getValue()).getFailedRowVersion() != 0)
                    .collect(Collectors.toMap(Map.Entry::getKey,
                            row -> delivery(row.getValue()).getErrorMessage()))).as("refused rows").isEmpty();
            List<String> due = rows.entrySet().stream()
                    .filter(row -> delivery(row.getValue()).getDeliveredRowVersion()
                            < row.getValue().getChangePosition())
                    .map(Map.Entry::getKey).toList();
            if (due.isEmpty()) {
                return rows;
            }
            assertThat(Instant.now()).as("%s rows are not delivered, such as %s", due.size(), due.getFirst())
                    .isBefore(end);
            Thread.sleep(BETWEEN_LOOKS);
        }
    }

    private static SinkDelivery delivery(Asset row) {
        return row.getDeliveriesList().stream().filter(delivery -> delivery.getBindingId().equals(BINDING))
                .findFirst().orElse(SinkDelivery.getDefaultInstance());
    }

    /** Waits until the archive of the bundle holds as many concepts as there are rows. */
    private List<WarcParse.Record> archiveOf(int rows) throws IOException, InterruptedException {
        Path archive = bundle.resolve("bundle.warc.gz");
        Instant end = Instant.now().plus(WRITTEN_WITHIN);
        while (true) {
            long concepts = 0;
            if (Files.exists(archive)) {
                List<WarcParse.Record> records;
                try (InputStream in = new GZIPInputStream(Files.newInputStream(archive))) {
                    records = WarcParse.parse(in.readAllBytes());
                }
                concepts = records.stream().filter(record -> record.type().equals("conversion")).count();
                if (concepts == rows) {
                    return records;
                }
            }
            assertThat(Instant.now()).as("the archive holds %s concepts of %s rows", concepts, rows).isBefore(end);
            Thread.sleep(BETWEEN_LOOKS);
        }
    }

    /**
     * Compares the archived bytes of every file with a download from Graph.
     *
     * @return how many files there are, at least one
     */
    private int compareFiles(Map<String, Asset> rows, List<WarcParse.Record> archive)
            throws IOException, InterruptedException {
        Map<String, byte[]> archived = archive.stream().filter(record -> record.type().equals("resource"))
                .collect(Collectors.toMap(WarcParse.Record::targetUri, WarcParse.Record::block));
        List<Asset> files = rows.values().stream().filter(row -> row.getRef().getKind().equals("drive_item"))
                .filter(row -> row.getContent().getSizeBytes() > 0).toList();
        assertThat(files).extracting(Asset::getTitle).contains(MicrosoftLiveFixtureIT.FILE_NAME);
        for (Asset file : files) {
            String id = file.getRef().getNativeId();
            assertThat(file.getContent().hasReference()).as("%s is read by its claim check", id).isTrue();
            assertThat(archived.get(file.getSourceUri())).as("the archived bytes of %s", id)
                    .isEqualTo(download(file));
        }
        return files.size();
    }

    /** The bytes Graph serves for a drive item. */
    private static byte[] download(Asset file) throws IOException, InterruptedException {
        String id = file.getRef().getNativeId();
        int slash = id.indexOf('/');
        try (GraphClient graph = LiveLeftovers.client()) {
            return new GraphFiles(graph).download(id.substring(0, slash), id.substring(slash + 1));
        }
    }

    private void assertNothingNew(Map<String, Asset> before, FileTime written)
            throws IOException, InterruptedException {
        Thread.sleep(SETTLED);
        Map<String, Asset> after = core.assets();
        assertThat(after.keySet()).isEqualTo(before.keySet());
        for (String key : after.keySet()) {
            assertThat(after.get(key).getRowVersion()).as("the row version of %s", key)
                    .isEqualTo(before.get(key).getRowVersion());
            assertThat(delivery(after.get(key))).as("the delivery of %s", key).isEqualTo(delivery(before.get(key)));
        }
        assertThat(Files.getLastModifiedTime(bundle.resolve("bundle.zip"))).isEqualTo(written);
    }

    private static Map<String, Long> kinds(Map<String, Asset> rows) {
        return rows.values().stream().collect(Collectors.groupingBy(
                row -> row.getRef().getKind(), TreeMap::new, Collectors.counting()));
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftLiveStackIT] " + step + " -> " + result);
    }
}
