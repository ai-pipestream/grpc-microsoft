package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.microsoft.v1.AddGroupMemberRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CreateSharingLinkRequest;
import ai.pipestream.microsoft.v1.CreateSharingLinkResponse;
import ai.pipestream.microsoft.v1.CreateSiteGroupRequest;
import ai.pipestream.microsoft.v1.DeletePermissionRequest;
import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.PermissionTarget;
import ai.pipestream.microsoft.v1.RemoveGroupMemberRequest;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceRequest;
import ai.pipestream.microsoft.v1.SiteSecurable;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Custom actions of the Microsoft ConnectorService that change access control, against a fake Graph and SharePoint. */
class MicrosoftAccessActionTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";
    private static final String SITE = "contoso.sharepoint.com,aaa,111";
    private static final String LIST = "7c9e6679-7425-40de-944b-e07fc1f90ae7";
    private static final String WEB = "/sites/a/_api";

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private Server server;
    private ManagedChannel channel;
    private String pem;

    @BeforeEach
    void start() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/certs/test-only-pkcs8.pem")) {
            pem = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        graph = FakeGraphServer.start();
        graph.stub(TOKEN, "{\"access_token\":\"tok-1\",\"expires_in\":3600}");
        graph.stub("/sites/" + SITE, "{\"id\":\"" + SITE + "\",\"name\":\"a\",\"webUrl\":\"" + graph.baseUrl()
                + "/sites/a\"}");
        service = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                GrpcTransport.from(Map.of()), MicrosoftSessions.newHttpClient(),
                InstantSource.fixed(Instant.parse("2026-12-15T12:00:00Z")));
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        service.close();
        graph.close();
    }

    private List<InvokeActionResponse> invoke(String id, Message request, boolean certificate) {
        ConnectorSecrets secrets = certificate ? ConnectorSecrets.newBuilder().setClientCertificatePem(pem).build()
                : ConnectorSecrets.newBuilder().setClientSecret("s3cret").build();
        ConnectionContext connection = ConnectionContext.newBuilder().setConnectionId("conn-1")
                .setSettings(Any.pack(ConnectorSettings.newBuilder().setTenantId("tenant-1").setClientId("client-1")
                        .setGraphBaseUrl(graph.baseUrl()).setAuthority(graph.baseUrl()).addSiteIds(SITE).build()))
                .setSecrets(Any.pack(secrets)).build();
        List<InvokeActionResponse> frames = new ArrayList<>();
        ConnectorServiceGrpc.newBlockingStub(channel).invokeAction(InvokeActionRequest.newBuilder()
                .setConnection(connection).setCustomActionId(id).setRequest(Any.pack(request))
                .setIdempotencyKey("k1").build()).forEachRemaining(frames::add);
        return frames;
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    private void driveOfSite() {
        graph.stub("/drives/drive-1", """
                {"id":"drive-1","name":"Documents",
                 "sharePointIds":{"siteUrl":"https://contoso.sharepoint.com/sites/a","siteId":"aaa","webId":"111",
                                  "listId":"%s"}}""".formatted(LIST));
    }

    @Test
    void aNewSharingLinkIsReadBackAsAPermissionOfItsItem() throws Exception {
        driveOfSite();
        String link = """
                {"id":"perm-1","roles":["read"],"shareId":"s!1",
                 "link":{"type":"view","scope":"organization","webUrl":"https://contoso.sharepoint.com/:t:/s/a/x"}}""";
        graph.stub("POST", "/drives/drive-1/items/file-1/createLink", FakeGraphServer.json(201, link, Map.of()));
        graph.stub("GET", "/drives/drive-1/items/file-1/permissions/perm-1", FakeGraphServer.Stub.json(link));
        PermissionTarget target = PermissionTarget.newBuilder()
                .setDriveItem(DriveItemRef.newBuilder().setDriveId("drive-1").setItemId("file-1")).build();

        List<InvokeActionResponse> frames = invoke("create_sharing_link", CreateSharingLinkRequest.newBuilder()
                .setTarget(target).setType("view").setScope("organization").build(), false);

        assertThat(frames.get(0).getResult().unpack(CreateSharingLinkResponse.class).getCreated()).isTrue();
        WriteReceipt receipt = frames.get(1).getReceipt();
        assertThat(receipt.getEntity()).isEqualTo(ref("permission", "drive_item/drive-1/file-1/perm-1"));
        assertThat(receipt.getWarningsList()).isEmpty();
        assertThat(graph.requestsTo("/drives/drive-1/items/file-1/permissions/perm-1")).hasSize(1);
    }

    @Test
    void aDeletedPermissionIsNamedAndNotReadBack() {
        driveOfSite();
        graph.stub("DELETE", "/drives/drive-1/items/file-1/permissions/perm-1",
                FakeGraphServer.empty(204, Map.of()));

        List<InvokeActionResponse> frames = invoke("delete_permission", DeletePermissionRequest.newBuilder()
                .setTarget(PermissionTarget.newBuilder().setDriveItem(DriveItemRef.newBuilder()
                        .setDriveId("drive-1").setItemId("file-1")))
                .setPermissionId("perm-1").build(), false);

        assertThat(frames).hasSize(2);
        assertThat(frames.get(1).getReceipt().getEntity())
                .isEqualTo(ref("permission", "drive_item/drive-1/file-1/perm-1"));
        assertThat(frames.get(1).getReceipt().getRevisionId()).isEmpty();
        assertThat(graph.requestsTo("/drives/drive-1/items/file-1/permissions/perm-1"))
                .extracting(FakeGraphServer.RecordedRequest::method).containsExactly("DELETE");
    }

    @Test
    void aNewSiteGroupIsReadBackWithItsMembers() {
        graph.stub("POST", WEB + "/web/sitegroups", FakeGraphServer.Stub.json("""
                {"Id":9,"LoginName":"Reviewers","Title":"Reviewers","PrincipalType":8}"""));
        graph.stub("GET", WEB + "/web/sitegroups/getbyid(9)", FakeGraphServer.Stub.json("""
                {"Id":9,"LoginName":"Reviewers","Title":"Reviewers","PrincipalType":8}"""));
        graph.stub("GET", WEB + "/web/sitegroups/getbyid(9)/users", FakeGraphServer.Stub.json("{\"value\":[]}"));

        List<InvokeActionResponse> frames = invoke("create_site_group", CreateSiteGroupRequest.newBuilder()
                .setSiteId(SITE).setTitle("Reviewers").build(), true);

        WriteReceipt receipt = frames.get(1).getReceipt();
        assertThat(receipt.getEntity()).isEqualTo(ref("site_group", "site_group/" + SITE + "/9"));
        assertThat(receipt.getWarningsList()).isEmpty();
    }

    @Test
    void aListThatInheritsAgainHasNoRoleAssignmentsOfItsOwn() {
        String list = WEB + "/web/lists(guid'" + LIST + "')";
        graph.stub("POST", list + "/resetroleinheritance", FakeGraphServer.empty(200, Map.of()));
        graph.stub("GET", list, FakeGraphServer.Stub.json("{\"HasUniqueRoleAssignments\":false}"));

        List<InvokeActionResponse> frames = invoke("set_site_role_inheritance", SetSiteRoleInheritanceRequest
                .newBuilder().setSecurable(SiteSecurable.newBuilder()
                        .setList(ListRef.newBuilder().setSiteId(SITE).setListId(LIST)))
                .setInherit(true).build(), true);

        assertThat(frames.get(1).getReceipt().getEntity())
                .isEqualTo(ref("site_acl", "site_acl/list/" + SITE + "/" + LIST));
        assertThat(graph.requestsTo(list + "/roleassignments")).isEmpty();
    }

    @Test
    void aNewGroupMemberIsReceiptedOnceTheGroupsListHoldsIt() {
        graph.stub("POST", "/groups/g-1/members/$ref", FakeGraphServer.empty(204, Map.of()));
        graph.stubOnce("/groups/g-1/members", FakeGraphServer.Stub.json("{\"value\":[]}"));
        graph.stub("GET", "/groups/g-1/members", FakeGraphServer.Stub.json("""
                {"value":[{"@odata.type":"#microsoft.graph.user","id":"u1","displayName":"Ada"}]}"""));

        List<InvokeActionResponse> frames = invoke("add_group_member", AddGroupMemberRequest.newBuilder()
                .setGroupId("g-1").setMemberId("u1").build(), false);

        assertThat(frames.get(1).getReceipt().getEntity()).isEqualTo(ref("group_member", "group_member/g-1/u1"));
        assertThat(frames.get(1).getReceipt().getWarningsList()).isEmpty();
        assertThat(graph.requestsTo("/groups/g-1/members/$ref")).hasSize(1);
        assertThat(graph.requestsTo("/groups/g-1/members")).hasSize(2);
    }

    @Test
    void aRemovedGroupMemberIsReceiptedWithoutAReadBack() {
        graph.stub("DELETE", "/groups/g-1/members/u1/$ref", FakeGraphServer.empty(204, Map.of()));

        List<InvokeActionResponse> frames = invoke("remove_group_member", RemoveGroupMemberRequest.newBuilder()
                .setGroupId("g-1").setMemberId("u1").build(), false);

        assertThat(frames.get(1).getReceipt().getEntity()).isEqualTo(ref("group_member", "group_member/g-1/u1"));
        assertThat(graph.requestsTo("/groups/g-1/members")).isEmpty();
    }

    @Test
    void anActionOnASiteOutsideTheConnectionIsRefusedBeforeItRuns() {
        assertThatThrownBy(() -> invoke("create_site_group", CreateSiteGroupRequest.newBuilder()
                .setSiteId("contoso.sharepoint.com,bbb,222").setTitle("Reviewers").build(), true))
                .isInstanceOfSatisfying(StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThat(graph.requestsTo(WEB + "/web/sitegroups")).isEmpty();
    }
}
