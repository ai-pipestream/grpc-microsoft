package ai.pipestream.microsoft;

import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone Microsoft Graph gRPC proxy. Client-credentials token is
 * refreshed in memory; handlers run on virtual threads. Every connection sends
 * through one HTTP client, which is shut down when the process stops.
 */
public final class MicrosoftServer {

    /** Environment variable for the gRPC listen port. */
    public static final String ENV_GRPC_PORT = "MICROSOFT_GRPC_PORT";
    /** Environment variable for the inline file byte cap. */
    public static final String ENV_ATTACHMENT_MAX_BYTES = "MICROSOFT_ATTACHMENT_MAX_BYTES";
    /**
     * Environment variable for the {@code DownloadContent} chunk size used when a
     * request leaves {@code chunk_bytes} at 0; default
     * {@link MicrosoftGrpcService#DEFAULT_DOWNLOAD_CHUNK_BYTES}.
     */
    public static final String ENV_DOWNLOAD_CHUNK_BYTES = "MICROSOFT_DOWNLOAD_CHUNK_BYTES";
    /**
     * Environment variable for the largest {@code DownloadContent} chunk the server
     * sends; a request's larger {@code chunk_bytes} is lowered to it. Default
     * {@link MicrosoftGrpcService#DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES}. The server does
     * not start when {@link #ENV_DOWNLOAD_CHUNK_BYTES} is above it.
     */
    public static final String ENV_DOWNLOAD_MAX_CHUNK_BYTES = "MICROSOFT_DOWNLOAD_MAX_CHUNK_BYTES";
    /**
     * Environment variable for the most bytes one {@code UploadItem} call that
     * declares no {@code size} may spool to the server's temporary directory:
     * a whole number of bytes, 0 = no limit. Default
     * {@link MicrosoftGrpcService#DEFAULT_UPLOAD_MAX_SPOOL_BYTES}. The server does
     * not start when the value is not such a number.
     */
    public static final String ENV_UPLOAD_MAX_SPOOL_BYTES = "MICROSOFT_UPLOAD_MAX_SPOOL_BYTES";
    /**
     * Environment variable for the most {@code UploadItem} calls in progress
     * at a time: a whole number, 0 = no limit. Default
     * {@link MicrosoftGrpcService#DEFAULT_MAX_CONCURRENT_UPLOADS}. The server
     * does not start when the value is not such a number.
     */
    public static final String ENV_MAX_CONCURRENT_UPLOADS = "MICROSOFT_MAX_CONCURRENT_UPLOADS";
    /** Default gRPC listen port when {@link #ENV_GRPC_PORT} is unset. */
    public static final int DEFAULT_GRPC_PORT = 9096;

    private static final System.Logger LOG = System.getLogger(MicrosoftServer.class.getName());

    private MicrosoftServer() {
    }

    /**
     * Starts the proxy from the process environment and blocks until shutdown.
     *
     * @param args unused
     * @throws Exception if the server cannot start or is interrupted
     */
    public static void main(String[] args) throws Exception {
        long uploadMaxSpoolBytes = uploadMaxSpoolBytes(System.getenv(ENV_UPLOAD_MAX_SPOOL_BYTES));
        int maxConcurrentUploads = maxConcurrentUploads(System.getenv(ENV_MAX_CONCURRENT_UPLOADS));
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        MicrosoftLimits limits = MicrosoftLimits.fromEnvironment(System.getenv());
        java.net.http.HttpClient http = MicrosoftSessions.newHttpClient();
        GraphAuth auth = new GraphAuth(config.authConfig(), http);
        AtomicReference<GraphAuth.Token> token = new AtomicReference<>(auth.clientCredentials());
        GraphClient client = new GraphClient(config.graphBaseUrl(), () -> {
            GraphAuth.Token current = token.get();
            if (current.expired()) {
                try {
                    current = auth.clientCredentials();
                    token.set(current);
                } catch (Exception e) {
                    throw new IllegalStateException("token refresh failed", e);
                }
            }
            return current.accessToken();
        }, ai.pipestream.microsoft.v1.AuthMode.AUTH_MODE_APPLICATION, http::send, limits);
        MicrosoftChangeSink downstream = null;
        java.util.List<AutoCloseable> closables = new java.util.ArrayList<>();
        java.util.List<MicrosoftChangeSink> sinks = new java.util.ArrayList<>();
        GraphFiles files = new GraphFiles(client);
        ai.pipestream.sync.v1.ConnectionServiceGrpc.ConnectionServiceBlockingStub connections = null;
        if (SyncTableMicrosoftChangeSink.enabled()) {
            boolean plaintext = !"false".equalsIgnoreCase(java.util.Objects.toString(
                    System.getenv(SyncTableMicrosoftChangeSink.ENV_PLAINTEXT), "true"));
            io.grpc.ManagedChannelBuilder<?> catalogBuilder = io.grpc.ManagedChannelBuilder
                    .forTarget(System.getenv(SyncTableMicrosoftChangeSink.ENV_TARGET).trim());
            if (plaintext) {
                catalogBuilder.usePlaintext();
            }
            io.grpc.ManagedChannel catalog = catalogBuilder.build();
            closables.add(catalog::shutdownNow);
            connections = ai.pipestream.sync.v1.ConnectionServiceGrpc.newBlockingStub(catalog);
            SyncTableMicrosoftChangeSink syncTable = SyncTableMicrosoftChangeSink.fromEnvironment();
            sinks.add(syncTable);
            closables.add(syncTable);
            LOG.log(System.Logger.Level.INFO, "microsoft-proxy sync-table sink active on {0}",
                    System.getenv(SyncTableMicrosoftChangeSink.ENV_TARGET));
        }
        if (OutputMicrosoftChangeSink.enabled()) {
            OutputMicrosoftChangeSink output = OutputMicrosoftChangeSink.fromEnvironment();
            sinks.add(output);
            closables.add(output);
        }
        if (OkfMicrosoftChangeSink.enabled() && SharePointOkfPublisher.enabled()) {
            sinks.add(OkfMicrosoftChangeSink.fromEnvironment(files));
            LOG.log(System.Logger.Level.INFO,
                    "microsoft-proxy SharePoint OKF upload active spoDrive={0}",
                    System.getenv(SharePointOkfPublisher.ENV_DRIVE_ID));
        } else if (!OutputMicrosoftChangeSink.enabled() && OkfMicrosoftChangeSink.enabled()) {
            sinks.add(OkfMicrosoftChangeSink.fromEnvironment(files));
            LOG.log(System.Logger.Level.INFO,
                    "microsoft-proxy OKF sink active dir={0} spoDrive={1}",
                    System.getenv(ai.pipestream.okf.OkfOutput.ENV_DIR),
                    System.getenv(SharePointOkfPublisher.ENV_DRIVE_ID));
        }
        if (!sinks.isEmpty()) {
            downstream = sinks.size() == 1 ? sinks.get(0)
                    : new CompositeMicrosoftChangeSink(sinks);
        }
        MicrosoftGrpcService service = new MicrosoftGrpcService(config, files,
                longSetting(ENV_ATTACHMENT_MAX_BYTES, System.getenv(ENV_ATTACHMENT_MAX_BYTES),
                        MicrosoftGrpcService.DEFAULT_ATTACHMENT_MAX_BYTES),
                downstream, connections,
                intSetting(ENV_DOWNLOAD_CHUNK_BYTES, System.getenv(ENV_DOWNLOAD_CHUNK_BYTES),
                        MicrosoftGrpcService.DEFAULT_DOWNLOAD_CHUNK_BYTES),
                intSetting(ENV_DOWNLOAD_MAX_CHUNK_BYTES, System.getenv(ENV_DOWNLOAD_MAX_CHUNK_BYTES),
                        MicrosoftGrpcService.DEFAULT_DOWNLOAD_MAX_CHUNK_BYTES), http);
        service.uploadMaxSpoolBytes(uploadMaxSpoolBytes);
        service.maxConcurrentUploads(maxConcurrentUploads);
        NotificationBus bus = new NotificationBus();
        String clientState = java.util.Objects.toString(
                System.getenv(NotificationReceiver.ENV_CLIENT_STATE), "");
        String receiverPort = System.getenv(NotificationReceiver.ENV_PORT);
        boolean receiverOn = receiverPort != null && !receiverPort.isBlank();
        if (receiverOn) {
            NotificationReceiver receiver = NotificationReceiver.start(
                    intSetting(NotificationReceiver.ENV_PORT, receiverPort, 0),
                    clientState, bus, java.time.Clock.systemUTC());
            closables.add(receiver);
            LOG.log(System.Logger.Level.INFO, "microsoft-proxy notification receiver on port {0}",
                    receiver.port());
        }
        MicrosoftChangeGrpcService changes = new MicrosoftChangeGrpcService(service, bus,
                receiverOn, clientState, java.time.Clock.systemUTC());
        if (!clientState.isBlank()
                && SubscriptionRenewer.enabled(System.getenv(SubscriptionRenewer.ENV_RENEWAL))) {
            SubscriptionRenewer renewer = new SubscriptionRenewer(changes::subscriptions, bus,
                    clientState, java.time.Clock.systemUTC(), SubscriptionRenewer.renewBefore(
                            System.getenv(SubscriptionRenewer.ENV_RENEW_BEFORE_MINUTES)));
            try {
                LOG.log(System.Logger.Level.INFO, "microsoft-proxy keeps {0} subscription(s) alive",
                        renewer.adopt(""));
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING,
                        "the subscriptions of the default connection were not read: {0}", e.toString());
            }
            changes.renewer(renewer);
            renewer.answerLifecycles();
            renewer.checkEvery(SubscriptionRenewer.CHECK_INTERVAL);
            closables.add(renewer);
        }
        closables.add(service);
        MicrosoftConnectorGrpcService connector = new MicrosoftConnectorGrpcService(limits);
        connector.uploadMaxSpoolBytes(uploadMaxSpoolBytes);
        closables.add(connector);
        Server server = startNetty(
                intSetting(ENV_GRPC_PORT, System.getenv(ENV_GRPC_PORT), DEFAULT_GRPC_PORT),
                service, changes, connector);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.shutdown();
            try {
                if (!server.awaitTermination(10, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
                for (AutoCloseable closable : closables) {
                    closable.close();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                server.shutdownNow();
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "sink close failed: {0}", e.toString());
            }
        }, "microsoft-proxy-shutdown"));
        LOG.log(System.Logger.Level.INFO,
                "microsoft-proxy listening on port {0} (graph {1}, site {2})",
                server.getPort(), config.graphBaseUrl(),
                config.siteId().isBlank() ? "me-drive" : config.siteId());
        server.awaitTermination();
    }

    /**
     * Binds {@code service} on Netty with reflection, health, and a virtual-thread executor.
     *
     * @param service the gRPC service to serve
     * @param port the listen port
     * @return the started server
     * @throws IOException if the port cannot be bound
     */
    public static Server startNetty(BindableService service, int port) throws IOException {
        return startNetty(port, service);
    }

    /**
     * Binds {@code services} on Netty with reflection, health, and a virtual-thread executor.
     *
     * @param port the listen port
     * @param services the gRPC services to serve
     * @return the started server
     * @throws IOException if the port cannot be bound
     */
    public static Server startNetty(int port, BindableService... services) throws IOException {
        HealthStatusManager health = new HealthStatusManager();
        NettyServerBuilder builder = NettyServerBuilder.forPort(port)
                .executor(Executors.newVirtualThreadPerTaskExecutor());
        for (BindableService service : services) {
            builder.addService(service);
        }
        Server server = builder
                .addService(health.getHealthService())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build().start();
        health.setStatus("", HealthCheckResponse.ServingStatus.SERVING);
        return server;
    }

    /**
     * The value of {@link #ENV_UPLOAD_MAX_SPOOL_BYTES}.
     *
     * @param value the variable's value; {@code null} or blank when unset
     * @return the limit in bytes;
     *         {@link MicrosoftGrpcService#DEFAULT_UPLOAD_MAX_SPOOL_BYTES} when unset
     * @throws IllegalArgumentException naming the variable when the value is
     *         not a whole number of bytes or is negative
     */
    static long uploadMaxSpoolBytes(String value) {
        if (value == null || value.isBlank()) {
            return MicrosoftGrpcService.DEFAULT_UPLOAD_MAX_SPOOL_BYTES;
        }
        long bytes;
        try {
            bytes = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(ENV_UPLOAD_MAX_SPOOL_BYTES + " must be a whole number"
                    + " of bytes (0 = no limit), not \"" + value + "\"", e);
        }
        if (bytes < 0) {
            throw new IllegalArgumentException(ENV_UPLOAD_MAX_SPOOL_BYTES
                    + " must not be negative, but is " + bytes);
        }
        return bytes;
    }

    /**
     * The value of {@link #ENV_MAX_CONCURRENT_UPLOADS}.
     *
     * @param value the variable's value; {@code null} or blank when unset
     * @return the limit; {@link MicrosoftGrpcService#DEFAULT_MAX_CONCURRENT_UPLOADS} when unset
     * @throws IllegalArgumentException naming the variable when the value is
     *         not a whole number or is negative
     */
    static int maxConcurrentUploads(String value) {
        int uploads = intSetting(ENV_MAX_CONCURRENT_UPLOADS, value,
                MicrosoftGrpcService.DEFAULT_MAX_CONCURRENT_UPLOADS);
        if (uploads < 0) {
            throw new IllegalArgumentException(ENV_MAX_CONCURRENT_UPLOADS
                    + " must not be negative, but is " + uploads);
        }
        return uploads;
    }

    /**
     * A whole-number setting that fits an {@code int}.
     *
     * @param name the variable's name
     * @param value the variable's value; {@code null} or blank when unset
     * @param fallback the value when the variable is unset
     * @return the setting
     * @throws IllegalArgumentException naming the variable when the value is
     *         not a whole number
     */
    public static int intSetting(String name, String value, int fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number (got \"" + value
                    + "\")", e);
        }
    }

    /**
     * A whole-number setting.
     *
     * @param name the variable's name
     * @param value the variable's value; {@code null} or blank when unset
     * @param fallback the value when the variable is unset
     * @return the setting
     * @throws IllegalArgumentException naming the variable when the value is
     *         not a whole number
     */
    static long longSetting(String name, String value, long fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number (got \"" + value
                    + "\")", e);
        }
    }
}
