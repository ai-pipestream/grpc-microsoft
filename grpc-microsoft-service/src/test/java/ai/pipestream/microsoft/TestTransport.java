package ai.pipestream.microsoft;

import ai.pipestream.server.GrpcTransport;

import java.util.Map;

/** The transport of the servers and channels the tests start. */
final class TestTransport {

    /** No TLS and no caller check, with any message size. */
    static final GrpcTransport PLAINTEXT = GrpcTransport.from(Map.of(GrpcTransport.ENV_SECURITY, "plaintext"));

    private TestTransport() {
    }
}
