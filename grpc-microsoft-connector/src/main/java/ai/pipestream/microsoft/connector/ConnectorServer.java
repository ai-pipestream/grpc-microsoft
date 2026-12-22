package ai.pipestream.microsoft.connector;

import ai.pipestream.server.GrpcTransport;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * GCA-facing Copilot connector process. Listens on port 30303 by default
 * (the Graph Connector Agent template port) and implements the four SDK
 * services. It reads Microsoft Graph through the connector platform's core.
 *
 * <p>Environment:</p>
 * <ul>
 *   <li>{@code CONNECTOR_GRPC_PORT}: listen port, default 30303</li>
 *   <li>{@code INTEGRATION_GRPC_TARGET}: default core {@code host:port}
 *   when custom configuration omits {@code target}</li>
 *   <li>{@code INTEGRATION_GRPC_PLAINTEXT}: default true</li>
 *   <li>{@link GrpcTransport#ENV_MAX_MESSAGE_BYTES}: the largest gRPC
 *   message, default 2147483647</li>
 * </ul>
 */
public final class ConnectorServer {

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
        Server server = start(GrpcTransport.from(System.getenv()), port(System.getenv(ENV_GRPC_PORT)));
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
                "copilot-connector {0} listening on port {1} (core default {2})",
                ConnectorId.VALUE, server.getPort(),
                firstNonBlank(System.getenv(ConnectorCustomConfig.ENV_TARGET),
                        ConnectorCustomConfig.DEFAULT_TARGET));
        server.awaitTermination();
    }

    /**
     * Starts a gRPC server on {@code port} with the four GCA services,
     * health, and reflection.
     *
     * @param transport the process's transport
     * @param port listen port; {@code 0} picks a free one
     * @return the started server
     * @throws IOException if the port cannot be bound
     */
    public static Server start(GrpcTransport transport, int port) throws IOException {
        HealthStatusManager health = new HealthStatusManager();
        Server server = transport.server(port)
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
