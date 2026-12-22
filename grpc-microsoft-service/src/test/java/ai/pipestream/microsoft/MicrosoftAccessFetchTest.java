package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.FetchFrame;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.GraphGroup;
import ai.pipestream.microsoft.v1.GraphGroupMember;
import ai.pipestream.microsoft.v1.Permission;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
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

/** Fetch of access control through the Microsoft ConnectorService against a fake Graph and SharePoint. */
class MicrosoftAccessFetchTest {

    private static final String TOKEN = "/tenant-1/oauth2/v2.0/token";
    private static final String SITE = "contoso.sharepoint.com,aaa,111";
    private static final String LIST = "7c9e6679-7425-40de-944b-e07fc1f90ae7";
    private static final String WEB = "/sites/a/_api";
    private static final String LIST_PATH = WEB + "/web/lists(guid'" + LIST + "')";

    private FakeGraphServer graph;
    private MicrosoftConnectorGrpcService service;
    private Server server;
    private ManagedChannel channel;
    private ConnectorServiceGrpc.ConnectorServiceBlockingStub stub;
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
        stub = ConnectorServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        service.close();
        graph.close();
    }

    private ConnectionContext connection(boolean certificate) {
        ConnectorSecrets.Builder secrets = ConnectorSecrets.newBuilder();
        if (certificate) {
            secrets.setClientCertificatePem(pem);
        } else {
            secrets.setClientSecret("s3cret");
        }
        return ConnectionContext.newBuilder().setConnectionId("conn-1")
                .setSettings(Any.pack(ConnectorSettings.newBuilder().setTenantId("tenant-1").setClientId("client-1")
                        .setGraphBaseUrl(graph.baseUrl()).setAuthority(graph.baseUrl()).build()))
                .setSecrets(Any.pack(secrets.build())).build();
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref("conn-1", kind, nativeId);
    }

    private Entity fetch(FetchRequest.Builder request) {
        List<FetchFrame> frames = new ArrayList<>();
        stub.fetch(request.build()).forEachRemaining(response -> frames.add(response.getFrame()));
        assertThat(frames).hasSize(2);
        return frames.get(0).getEntity();
    }

    private Entity fetch(EntityRef ref) {
        return fetch(FetchRequest.newBuilder().setConnection(connection(true)).setRef(ref));
    }

    private static void refused(Runnable call, Status.Code code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(StatusRuntimeException.class,
                e -> assertThat(e.getStatus().getCode()).isEqualTo(code));
    }

    @Test
    void aSiteGroupComesWithItsMembers() throws Exception {
        graph.stub(WEB + "/web/sitegroups/getbyid(5)", """
                {"Id":5,"LoginName":"Team Owners","Title":"Team Owners","PrincipalType":8}""");
        graph.stub(WEB + "/web/sitegroups/getbyid(5)/users", """
                {"value":[{"Id":11,"LoginName":"i:0#.f|membership|ada@contoso.com","Title":"Ada",
                  "PrincipalType":1}]}""");

        Entity group = fetch(ref("site_group", "site_group/" + SITE + "/5"));

        assertThat(group.getScope()).isEqualTo(ref("site", SITE));
        assertThat(group.getTitle()).isEqualTo("Team Owners");
        SiteGroupMembers members = group.getPayload().unpack(SiteGroupMembers.class);
        assertThat(members.getMembersList()).extracting(member -> member.getTitle()).containsExactly("Ada");
        assertThat(members.getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
    }

    @Test
    void theSiteAdminsAreTheSiteUsersMarkedAdmin() throws Exception {
        graph.stub(WEB + "/web/siteusers", """
                {"value":[{"Id":3,"LoginName":"i:0#.f|membership|root@contoso.com","Title":"Root",
                  "PrincipalType":1,"IsSiteAdmin":true}]}""");

        Entity admins = fetch(ref("site_admins", "site_admins/" + SITE));

        assertThat(admins.getPayload().unpack(SiteAdmins.class).getAdminsList())
                .extracting(admin -> admin.getTitle()).containsExactly("Root");
        assertThat(graph.only(WEB + "/web/siteusers").query()).isEqualTo("$filter=IsSiteAdmin%20eq%20true");
    }

    @Test
    void roleAssignmentsAreReadOnlyWhereTheyAreNotInherited() throws Exception {
        String assignments = """
                {"value":[{"PrincipalId":5,"Member":{"Id":5,"LoginName":"Team Owners","Title":"Team Owners",
                  "PrincipalType":8},"RoleDefinitionBindings":[{"Id":1073741829,"Name":"Full Control",
                  "RoleTypeKind":5}]}]}""";
        graph.stub(WEB + "/web/roleassignments", assignments);
        graph.stub(LIST_PATH + "/roleassignments", assignments);
        graph.stub(LIST_PATH, "{\"HasUniqueRoleAssignments\":true}");
        graph.stub(LIST_PATH + "/items(4)", "{\"HasUniqueRoleAssignments\":false}");

        Entity site = fetch(ref("site_acl", "site_acl/site/" + SITE));
        Entity list = fetch(ref("site_acl", "site_acl/list/" + SITE + "/" + LIST));

        assertThat(site.getPayload().unpack(SiteAcl.class).getAssignmentsCount()).isEqualTo(1);
        assertThat(list.getParentsList()).containsExactly(ref("list", SITE + "/" + LIST));
        assertThat(list.getPayload().unpack(SiteAcl.class).getCompleteness())
                .isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        refused(() -> fetch(ref("site_acl", "site_acl/list_item/" + SITE + "/" + LIST + "/4")),
                Status.Code.NOT_FOUND);
        assertThat(graph.requestsTo(LIST_PATH + "/items(4)/roleassignments")).isEmpty();
    }

    @Test
    void aPermissionOfADriveItemIsReadFromGraphWithASecret() throws Exception {
        graph.stub("/drives/drive-1/items/file-1/permissions/perm-1", """
                {"id":"perm-1","roles":["read"],"grantedToV2":{"user":{"id":"u1","displayName":"Ada"}}}""");

        Entity permission = fetch(FetchRequest.newBuilder().setConnection(connection(false))
                .setRef(ref("permission", "drive_item/drive-1/file-1/perm-1")));

        assertThat(permission.getScope()).isEqualTo(ref("drive", "drive-1"));
        assertThat(permission.getParentsList()).containsExactly(ref("drive_item", "drive-1/file-1"));
        assertThat(permission.getPayload().unpack(Permission.class).getRolesList()).containsExactly("read");
    }

    @Test
    void securityNamesTheRoleAssignmentsOfTheNearestFolderThatHasItsOwn() throws Exception {
        graph.stub("/drives/drive-1/items/file-2", """
                {"id":"file-2","name":"a.txt","size":1,"file":{"mimeType":"text/plain"},
                 "parentReference":{"id":"folder-1","driveId":"drive-1"},
                 "sharepointIds":{"siteUrl":"https://contoso.sharepoint.com/sites/a","siteId":"aaa","webId":"111",
                                  "listId":"%s","listItemId":"2"}}""".formatted(LIST));
        graph.stub(LIST_PATH, "{\"HasUniqueRoleAssignments\":false}");
        graph.stub(LIST_PATH + "/items", """
                {"value":[
                 {"Id":1,"HasUniqueRoleAssignments":true,"FileRef":"/sites/a/Docs/Secret","FileDirRef":"/sites/a/Docs"},
                 {"Id":2,"HasUniqueRoleAssignments":false,"FileRef":"/sites/a/Docs/Secret/in/a.txt",
                  "FileDirRef":"/sites/a/Docs/Secret/in"}]}""");

        Entity item = fetch(FetchRequest.newBuilder().setConnection(connection(true))
                .setRef(ref("drive_item", "drive-1/file-2")).setIncludeSecurity(true));

        assertThat(item.getAccess().getControlsList())
                .containsExactly(ref("site_acl", "site_acl/list_item/" + SITE + "/" + LIST + "/1"));
        assertThat(item.getAccess().getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        assertThat(item.getPayload().unpack(DriveItem.class).getAclOwnerId()).isEmpty();
        assertThat(graph.requestsTo(LIST_PATH + "/items(1)/roleassignments")).isEmpty();
    }

    @Test
    void aListThatInheritsNamesTheSitesRoleAssignments() throws Exception {
        graph.stub("/sites/" + SITE + "/lists/" + LIST, """
                {"id":"%s","name":"Tasks","displayName":"Tasks","list":{"template":"genericList"}}""".formatted(LIST));
        graph.stub(LIST_PATH, "{\"HasUniqueRoleAssignments\":false}");

        Entity list = fetch(FetchRequest.newBuilder().setConnection(connection(true))
                .setRef(ref("list", SITE + "/" + LIST)).setIncludeSecurity(true));

        assertThat(list.getAccess().getControlsList()).containsExactly(ref("site_acl", "site_acl/site/" + SITE));
    }

    @Test
    void anEntraGroupIsReadWithASecret() throws Exception {
        graph.stub("/groups/g-1", "{\"id\":\"g-1\",\"displayName\":\"Engineers\"}");

        Entity group = fetch(FetchRequest.newBuilder().setConnection(connection(false)).setRef(ref("group", "g-1")));

        assertThat(group.hasScope()).isFalse();
        assertThat(group.hasAccess()).isFalse();
        assertThat(group.getTitle()).isEqualTo("Engineers");
        assertThat(group.getPayload().unpack(GraphGroup.class).getId()).isEqualTo("g-1");
    }

    @Test
    void aMemberOfAnEntraGroupIsFoundInTheGroupsList() throws Exception {
        graph.stub("/groups/g-1/members", """
                {"value":[{"@odata.type":"#microsoft.graph.user","id":"u1","displayName":"Ada"},
                          {"@odata.type":"#microsoft.graph.group","id":"g-2","displayName":"Testers"}]}""");
        ConnectionContext secret = connection(false);

        Entity member = fetch(FetchRequest.newBuilder().setConnection(secret)
                .setRef(ref("group_member", "group_member/g-1/g-2")));

        assertThat(member.getScope()).isEqualTo(ref("group", "g-1"));
        assertThat(member.getParentsList()).containsExactly(ref("group", "g-1"));
        assertThat(member.getTitle()).isEqualTo("Testers");
        assertThat(member.getPayload().unpack(GraphGroupMember.class).getMember().getGroup().getId()).isEqualTo("g-2");
        refused(() -> fetch(FetchRequest.newBuilder().setConnection(secret)
                .setRef(ref("group_member", "group_member/g-1/u9"))), Status.Code.NOT_FOUND);
        refused(() -> fetch(FetchRequest.newBuilder().setConnection(secret)
                .setRef(ref("group_member", "g-1/u1"))), Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void refusesAccessControlItCannotRead() {
        ConnectionContext secret = connection(false);
        ConnectionContext certificate = connection(true);
        refused(() -> fetch(FetchRequest.newBuilder().setConnection(secret)
                .setRef(ref("site_acl", "site_acl/site/" + SITE))), Status.Code.FAILED_PRECONDITION);
        refused(() -> fetch(FetchRequest.newBuilder().setConnection(secret)
                .setRef(ref("drive_item", "drive-1/file-1")).setIncludeSecurity(true)),
                Status.Code.FAILED_PRECONDITION);
        for (EntityRef malformed : List.of(ref("site_acl", "site_acl/web/" + SITE),
                ref("site_acl", "site_acl/list/" + SITE), ref("site_group", "site_group/" + SITE + "/owners"),
                ref("site_admins", SITE), ref("permission", "site/" + SITE + "/perm-1"),
                ref("permission", "drive_item/drive-1/file-1"))) {
            refused(() -> fetch(FetchRequest.newBuilder().setConnection(certificate).setRef(malformed)),
                    Status.Code.INVALID_ARGUMENT);
        }
        assertThat(graph.requestsTo(WEB + "/web/roleassignments")).isEmpty();
    }
}
