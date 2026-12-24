package ai.pipestream.microsoft;

import ai.pipestream.microsoft.connector.AdapterSettings;
import ai.pipestream.microsoft.connector.ConnectorServer;
import ai.pipestream.server.GrpcTransport;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import microsoft.graph.connectors.contracts.grpc.AuthenticationData;
import microsoft.graph.connectors.contracts.grpc.BasicCredential;
import microsoft.graph.connectors.contracts.grpc.ConnectionManagementServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ConnectorCrawlerServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.ContentItem;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.CustomConfiguration;
import microsoft.graph.connectors.contracts.grpc.GetCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.GetIncrementalCrawlStreamRequest;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationStatus;
import microsoft.graph.connectors.contracts.grpc.ValidateAuthenticationRequest;
import microsoft.graph.connectors.contracts.grpc.ValidateCustomConfigurationRequest;

/**
 * A Copilot adapter on a free loopback port, and a client that calls it with
 * Microsoft's contracts as the Graph Connector Agent does: in plaintext, with
 * a secret as the password of its Basic credentials.
 */
final class CopilotAgent implements AutoCloseable {

    /** The secret the adapter takes. */
    static final String SECRET = "live-stack-agent";

    private final Server adapter;
    private final ManagedChannel channel;

    /**
     * Starts the adapter.
     *
     * @param transport calls the core
     * @param core the core's {@code host:port}
     * @param connection the one connection it may crawl
     */
    CopilotAgent(GrpcTransport transport, String core, String connection) throws IOException {
        adapter = ConnectorServer.start(transport, AdapterSettings.from(Map.of(
                AdapterSettings.ENV_TARGET, core, AdapterSettings.ENV_CONNECTION_IDS, connection,
                AdapterSettings.ENV_AGENT_SECRETS, SECRET)), ConnectorServer.DEFAULT_GRPC_HOST, 0);
        channel = GrpcTransport.from(Map.of(GrpcTransport.ENV_SECURITY, "plaintext"))
                .channel(ConnectorServer.DEFAULT_GRPC_HOST + ":" + adapter.getPort()).build();
    }

    OperationStatus validateAuthentication(String secret) {
        return ConnectionManagementServiceGrpc.newBlockingStub(channel).validateAuthentication(
                ValidateAuthenticationRequest.newBuilder().setAuthenticationData(basic(secret)).build()).getStatus();
    }

    OperationStatus validateConfiguration(String connection) {
        return ConnectionManagementServiceGrpc.newBlockingStub(channel).validateCustomConfiguration(
                ValidateCustomConfigurationRequest.newBuilder().setAuthenticationData(basic(SECRET))
                        .setCustomConfiguration(withContent(connection)).build()).getStatus();
    }

    /** A full crawl that asks for the text of the files. */
    List<CrawlStreamBit> crawl(String secret, String connection) {
        List<CrawlStreamBit> bits = new ArrayList<>();
        ConnectorCrawlerServiceGrpc.newBlockingStub(channel).getCrawlStream(GetCrawlStreamRequest.newBuilder()
                .setAuthenticationData(basic(secret)).setCustomConfiguration(withContent(connection)).build())
                .forEachRemaining(bits::add);
        return bits;
    }

    /** A crawl of what changed since a checkpoint. */
    List<IncrementalCrawlStreamBit> crawlSince(CrawlCheckpoint checkpoint, String connection) {
        List<IncrementalCrawlStreamBit> bits = new ArrayList<>();
        ConnectorCrawlerServiceGrpc.newBlockingStub(channel).getIncrementalCrawlStream(
                GetIncrementalCrawlStreamRequest.newBuilder().setAuthenticationData(basic(SECRET))
                        .setCustomConfiguration(withContent(connection)).setCrawlProgressMarker(checkpoint).build())
                .forEachRemaining(bits::add);
        return bits;
    }

    /**
     * The checkpoint the agent stores after a full crawl: that of the last bit with an item.
     *
     * @param bits the crawl
     * @return the checkpoint; empty after a crawl without items
     */
    static CrawlCheckpoint stored(List<CrawlStreamBit> bits) {
        return bits.stream().filter(CrawlStreamBit::hasCrawlItem).map(CrawlStreamBit::getCrawlProgressMarker)
                .reduce(CrawlCheckpoint.getDefaultInstance(), (first, second) -> second);
    }

    /**
     * The checkpoint the agent stores after an incremental crawl: that of the last bit with an item.
     *
     * @param bits the crawl
     * @param before the checkpoint it started from
     * @return the checkpoint; {@code before} after a crawl without items
     */
    static CrawlCheckpoint stored(List<IncrementalCrawlStreamBit> bits, CrawlCheckpoint before) {
        return bits.stream().filter(IncrementalCrawlStreamBit::hasCrawlItem)
                .map(IncrementalCrawlStreamBit::getCrawlProgressMarker).reduce(before, (first, second) -> second);
    }

    /**
     * The access list of an item.
     *
     * @param item the item
     * @return each entry as its access type, principal type and value, such as {@code Grant User ada@contoso.com}
     */
    static List<String> readers(ContentItem item) {
        return item.getAccessList().getEntriesList().stream().map(entry -> entry.getAccessType() + " "
                + entry.getPrincipal().getType() + " " + entry.getPrincipal().getValue()).toList();
    }

    private static CustomConfiguration withContent(String connection) {
        return CustomConfiguration.newBuilder()
                .setConfiguration("{\"connectionId\":\"" + connection + "\",\"includeContent\":true}").build();
    }

    private static AuthenticationData basic(String secret) {
        return AuthenticationData.newBuilder().setAuthType(AuthenticationData.AuthenticationType.Basic)
                .setBasicCredential(BasicCredential.newBuilder().setUsername("copilot").setSecret(secret)).build();
    }

    @Override
    public void close() {
        channel.shutdownNow();
        adapter.shutdownNow();
    }
}
