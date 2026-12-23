package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.server.GrpcTransport;
import io.grpc.ManagedChannel;

import java.util.concurrent.TimeUnit;

/**
 * Channels and stubs to the connector platform's core. Each GCA request has
 * a channel of its own, closed when it ends.
 */
public final class IntegrationClients {

    private IntegrationClients() {
    }

    /**
     * Opens a channel to the core.
     *
     * @param transport the process's transport
     * @param settings names the core
     * @return a new channel; caller must {@link #shutdown(ManagedChannel)}
     */
    public static ManagedChannel channel(GrpcTransport transport, AdapterSettings settings) {
        return transport.channel(settings.coreTarget()).build();
    }

    /**
     * A blocking {@code EntityService} stub on {@code channel}.
     *
     * @param channel an open core channel
     * @return a blocking stub
     */
    public static EntityServiceGrpc.EntityServiceBlockingStub entities(ManagedChannel channel) {
        return EntityServiceGrpc.newBlockingStub(channel);
    }

    /**
     * A blocking {@code CatalogService} stub on {@code channel}.
     *
     * @param channel an open core channel
     * @return a blocking stub
     */
    public static CatalogServiceGrpc.CatalogServiceBlockingStub catalog(ManagedChannel channel) {
        return CatalogServiceGrpc.newBlockingStub(channel);
    }

    /**
     * Shuts {@code channel} down, interrupting if it does not terminate promptly.
     *
     * @param channel the channel to close; {@code null} is ignored
     */
    public static void shutdown(ManagedChannel channel) {
        if (channel == null) {
            return;
        }
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
    }
}
