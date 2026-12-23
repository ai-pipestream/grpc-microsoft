package ai.pipestream.microsoft.connector;

import io.grpc.stub.StreamObserver;
import microsoft.graph.connectors.contracts.grpc.ConnectorOAuthServiceGrpc;
import microsoft.graph.connectors.contracts.grpc.RefreshAccessTokenRequest;
import microsoft.graph.connectors.contracts.grpc.RefreshAccessTokenResponse;

/**
 * GCA OAuth refresh. The agent signs in with a secret and holds no token, and
 * Graph tokens are owned by the Microsoft connector, so there is nothing to
 * refresh: the call succeeds and returns no credential.
 */
public final class ConnectorOAuthServiceImpl
        extends ConnectorOAuthServiceGrpc.ConnectorOAuthServiceImplBase {

    /** Creates the GCA service implementation. */
    public ConnectorOAuthServiceImpl() {
    }

    @Override
    public void refreshAccessToken(RefreshAccessTokenRequest request,
            StreamObserver<RefreshAccessTokenResponse> observer) {
        observer.onNext(RefreshAccessTokenResponse.newBuilder()
                .setStatus(OperationStatuses.success(
                        "the Microsoft connector owns Graph tokens; nothing to refresh here"))
                .build());
        observer.onCompleted();
    }
}
