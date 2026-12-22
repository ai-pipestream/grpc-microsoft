package ai.pipestream.microsoft.connector;

import ai.pipestream.integration.v1.CatalogServiceGrpc;
import ai.pipestream.integration.v1.EntityServiceGrpc;
import ai.pipestream.server.GrpcTransport;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.TlsChannelCredentials;

import java.util.concurrent.TimeUnit;

/**
 * Channels and stubs to the connector platform's core. One channel per GCA
 * request: the admin-supplied target can differ per connection.
 */
public final class IntegrationClients {

    private IntegrationClients() {
    }

    /**
     * Opens a channel to {@code config}'s core target.
     *
     * @param transport the process's transport
     * @param config target and plaintext flag
     * @return a new channel; caller must {@link #shutdown(ManagedChannel)}
     */
    public static ManagedChannel channel(GrpcTransport transport, ConnectorCustomConfig config) {
        if (config.plaintext()) {
            return transport.channel(config.target()).build();
        }
        return Grpc.newChannelBuilder(config.target(), TlsChannelCredentials.create())
                .maxInboundMessageSize(transport.maxMessageBytes()).build();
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
