package ai.pipestream.microsoft.connector;

import ai.pipestream.server.GrpcTransport;
import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * GCA-facing Copilot connector process. Listens on port 30303 by default
 * (the Graph Connector Agent template port) and implements the four SDK
 * services. It reads Microsoft Graph through the connector platform's core,
 * which it calls as the {@link GrpcTransport} settings say.
 *
 * <p>The agent's gRPC client runs on the same computer. Its port has no TLS
 * and asks for no token, so it listens on the loopback address unless another
 * is set.</p>
 *
 * <p>Environment:</p>
 * <ul>
 *   <li>{@code CONNECTOR_GRPC_HOST}: listen address, default 127.0.0.1</li>
 *   <li>{@code CONNECTOR_GRPC_PORT}: listen port, default 30303</li>
 *   <li>{@code INTEGRATION_GRPC_TARGET}: default core {@code host:port}
 *   when custom configuration omits {@code target}</li>
 *   <li>the settings of {@link GrpcTransport} for the channel to the core</li>
 * </ul>
 */
public final class ConnectorServer {

    /** Environment variable for the listen address, a host name or an IP address. */
    public static final String ENV_GRPC_HOST = "CONNECTOR_GRPC_HOST";
    /** The address bound when {@link #ENV_GRPC_HOST} is unset: this computer alone reaches it. */
    public static final String DEFAULT_GRPC_HOST = "127.0.0.1";
    /** Environment variable for the listen port. */
    public static final String ENV_GRPC_PORT = "CONNECTOR_GRPC_PORT";
    /** Default GCA template listen port. */
    public static final int DEFAULT_GRPC_PORT = 30303;

    private static final System.Logger LOG = System.getLogger(ConnectorServer.class.getName());

    private ConnectorServer() {
    }

    /**
     * Starts the connector process and blocks until shutdown.
     *
     * @param args unused
     * @throws Exception if the server fails to start or is interrupted
     */
    public static void main(String[] args) throws Exception {
        Server server = start(GrpcTransport.from(System.getenv()),
                firstNonBlank(System.getenv(ENV_GRPC_HOST), DEFAULT_GRPC_HOST).strip(),
                port(System.getenv(ENV_GRPC_PORT)));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.shutdown();
            try {
                if (!server.awaitTermination(10, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                server.shutdownNow();
            }
        }, "connector-shutdown"));
        LOG.log(System.Logger.Level.INFO,
                "copilot-connector {0} listening on {1} (core default {2})",
                ConnectorId.VALUE, server.getListenSockets(),
                firstNonBlank(System.getenv(ConnectorCustomConfig.ENV_TARGET),
                        ConnectorCustomConfig.DEFAULT_TARGET));
        server.awaitTermination();
    }

    /**
     * Starts a plaintext gRPC server with the four GCA services, health, and
     * reflection.
     *
     * @param transport the transport of the channels to the core, whose message limit is the
     *        server's too
     * @param host listen address
     * @param port listen port; {@code 0} picks a free one
     * @return the started server
     * @throws IOException if the address cannot be bound
     * @throws IllegalArgumentException if the host does not resolve
     */
    public static Server start(GrpcTransport transport, String host, int port) throws IOException {
        InetSocketAddress address = new InetSocketAddress(host, port);
        if (address.isUnresolved()) {
            throw new IllegalArgumentException(ENV_GRPC_HOST + " does not resolve: " + host);
        }
        HealthStatusManager health = new HealthStatusManager();
        Server server = NettyServerBuilder.forAddress(address, InsecureServerCredentials.create())
                .maxInboundMessageSize(transport.maxMessageBytes())
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(new ConnectorInfoServiceImpl())
                .addService(new ConnectionManagementServiceImpl(transport))
                .addService(new ConnectorCrawlerServiceImpl(transport))
                .addService(new ConnectorOAuthServiceImpl())
                .addService(health.getHealthService())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build()
                .start();
        health.setStatus("", HealthCheckResponse.ServingStatus.SERVING);
        return server;
    }

    private static String firstNonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * The value of {@link #ENV_GRPC_PORT}.
     *
     * @param value the variable's value; {@code null} or blank when unset
     * @return the port; {@link #DEFAULT_GRPC_PORT} when unset
     * @throws IllegalArgumentException naming the variable when the value is
     *         not a whole number
     */
    static int port(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_GRPC_PORT;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(ENV_GRPC_PORT + " must be a whole number (got \""
                    + value + "\")", e);
        }
    }
}
