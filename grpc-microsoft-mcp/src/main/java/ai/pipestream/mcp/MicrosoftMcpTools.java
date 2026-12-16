package ai.pipestream.mcp;

import ai.pipestream.microsoft.v1.GetMeRequest;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

final class MicrosoftMcpTools {

    private MicrosoftMcpTools() {
    }

    static List<McpServerFeatures.SyncToolSpecification> of(
            MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub) {
        return List.of(me(stub));
    }

    private static McpServerFeatures.SyncToolSpecification me(
            MicrosoftServiceGrpc.MicrosoftServiceBlockingStub stub) {
        return tool("microsoft_get_me", "The signed-in Graph user (cheap connectivity probe)",
                McpJson.objectSchema(Map.of(), List.of()),
                (exchange, request) -> {
                    var user = stub.getMe(GetMeRequest.getDefaultInstance()).getUser();
                    return text(McpJson.write(Map.of(
                            "id", user.getId(),
                            "displayName", user.getDisplayName(),
                            "userPrincipalName", user.getUserPrincipalName())));
                });
    }

    private static McpServerFeatures.SyncToolSpecification tool(String name, String description,
            Map<String, Object> schema,
            BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler) {
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder(name, schema).description(description).build())
                .callHandler(handler)
                .build();
    }

    private static McpSchema.CallToolResult text(String body) {
        return McpSchema.CallToolResult.builder()
                .content(List.of(McpSchema.TextContent.builder(body).build()))
                .build();
    }
}
