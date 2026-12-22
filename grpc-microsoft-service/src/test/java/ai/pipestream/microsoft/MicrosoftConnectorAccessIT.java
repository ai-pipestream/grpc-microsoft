package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.ConnectorServiceGrpc;
import ai.pipestream.integration.v1.DiscoverRequest;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.FetchFrame;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.integration.v1.InvokeActionRequest;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CreateFolderRequest;
import ai.pipestream.microsoft.v1.CreateFolderResponse;
import ai.pipestream.microsoft.v1.CreateSharingLinkRequest;
import ai.pipestream.microsoft.v1.CreateSharingLinkResponse;
import ai.pipestream.microsoft.v1.DeleteDriveItemRequest;
import ai.pipestream.microsoft.v1.DeletePermissionRequest;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.Permission;
import ai.pipestream.microsoft.v1.PermissionTarget;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SitePrincipalType;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import ai.pipestream.server.GrpcTransport;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.util.Map;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Access control through {@code ConnectorService} against the real tenant:
 * Fetch of the site's role assignments, admins and one group; then a new
 * folder of the site's document library, read with {@code include_security}
 * before and after a sharing link is made on it through {@code InvokeAction},
 * the link removed and the folder deleted. Runs in {@code liveWriteTest} with
 * {@code MICROSOFT_LIVE_WRITE=1}, {@code MICROSOFT_SITE_ID} and
 * {@code MICROSOFT_CLIENT_CERT_PEM}; skips otherwise.
 */
class MicrosoftConnectorAccessIT {

    private static final String CONNECTION = "live-access";

    private ConnectorServiceGrpc.ConnectorServiceBlockingStub blocking;
    private ConnectionContext connection;

    @Test
    void accessControlIsFetchedAndALinkIsMadeAndRemovedThroughActions() throws Exception {
        assumeTrue("1".equals(System.getenv("MICROSOFT_LIVE_WRITE")), "MICROSOFT_LIVE_WRITE is not 1; skipping");
        String siteId = System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID);
        assumeTrue(siteId != null && !siteId.isBlank(), "no MICROSOFT_SITE_ID; skipping");
        String pem = System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_CERT_PEM);
        assumeTrue(pem != null && !pem.isBlank(), "no MICROSOFT_CLIENT_CERT_PEM; skipping");
        connection = ConnectionContext.newBuilder().setConnectionId(CONNECTION)
                .setSettings(Any.pack(ConnectorSettings.newBuilder()
                        .setTenantId(System.getenv(MicrosoftConnectorConfig.ENV_TENANT_ID).trim())
                        .setClientId(System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_ID).trim())
                        .addSiteIds(siteId.trim()).build()))
                .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientCertificatePem(pem).build()))
                .build();
        String name = InProcessServerBuilder.generateName();
        try (MicrosoftConnectorGrpcService connector = new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS,
                GrpcTransport.from(Map.of()))) {
            Server server = InProcessServerBuilder.forName(name).executor(Executors.newVirtualThreadPerTaskExecutor())
                    .addService(connector).build().start();
            ManagedChannel channel = InProcessChannelBuilder.forName(name).build();
            try {
                blocking = ConnectorServiceGrpc.newBlockingStub(channel);
                site(siteId.trim());
                link(documents(siteId.trim()));
            } finally {
                channel.shutdownNow();
                server.shutdownNow();
            }
        }
    }

    /** The site's role assignments, its admins and the members of one group it assigns a role to. */
    private void site(String siteId) {
        SiteAcl acl = unpack(fetched(ref("site_acl", "site_acl/site/" + siteId), false), SiteAcl.class);
        assertThat(acl.getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        assertThat(acl.getAssignmentsList()).isNotEmpty();
        SiteAdmins admins = unpack(fetched(ref("site_admins", "site_admins/" + siteId), false), SiteAdmins.class);
        assertThat(admins.getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        SiteRoleAssignment grouped = acl.getAssignmentsList().stream().filter(assignment -> assignment.getMember()
                .getPrincipalType() == SitePrincipalType.SITE_PRINCIPAL_TYPE_SHAREPOINT_GROUP).findFirst()
                .orElseThrow(() -> new AssertionError("the site assigns no role to a SharePoint group"));
        SiteGroupMembers group = unpack(fetched(ref("site_group", "site_group/" + siteId + "/"
                + grouped.getPrincipalId()), false), SiteGroupMembers.class);
        assertThat(group.getGroup().getId()).isEqualTo(grouped.getPrincipalId());
        report("Fetch site_acl, site_admins, site_group", acl.getAssignmentsCount() + " assignment(s), "
                + admins.getAdminsCount() + " admin(s), group " + group.getGroup().getId() + " with "
                + group.getMembersCount() + " member(s), " + group.getCompleteness());
    }

    /**
     * A new folder read with security, an organization view link made on it,
     * the folder read again, the link removed and the folder deleted.
     */
    private void link(String driveId) throws Exception {
        String name = "pipestream-connector-access-" + System.currentTimeMillis();
        String itemId = invoke("create_folder", CreateFolderRequest.newBuilder().setDriveId(driveId)
                .setParentId("root").setName(name).build()).getFirst().getResult()
                .unpack(CreateFolderResponse.class).getItem().getId();
        EntityRef folder = ref("drive_item", driveId + "/" + itemId);
        DriveItemRef item = DriveItemRef.newBuilder().setDriveId(driveId).setItemId(itemId).build();
        try {
            String inherited = control(fetched(folder, true));
            assertThat(inherited).doesNotStartWith("site_acl/list_item/");
            List<InvokeActionResponse> made = invoke("create_sharing_link", CreateSharingLinkRequest.newBuilder()
                    .setTarget(PermissionTarget.newBuilder().setDriveItem(item)).setType("view")
                    .setScope("organization").build());
            Permission link = made.getFirst().getResult().unpack(CreateSharingLinkResponse.class).getPermission();
            try {
                WriteReceipt receipt = made.getLast().getReceipt();
                assertThat(receipt.getEntity()).isEqualTo(ref("permission", "drive_item/" + driveId + "/" + itemId
                        + "/" + link.getId()));
                assertThat(receipt.getWarningsList()).isEmpty();
                String own = control(fetched(folder, true));
                SiteAcl acl = unpack(fetched(ref("site_acl", own), false), SiteAcl.class);
                report("Fetch include_security before and after create_sharing_link", inherited + " -> " + own
                        + " (" + acl.getAssignmentsCount() + " assignment(s))");
            } finally {
                WriteReceipt removed = invoke("delete_permission", DeletePermissionRequest.newBuilder()
                        .setTarget(PermissionTarget.newBuilder().setDriveItem(item))
                        .setPermissionId(link.getId()).build()).getLast().getReceipt();
                report("InvokeAction delete_permission", removed.getReceipt());
            }
        } finally {
            invoke("delete_drive_item", DeleteDriveItemRequest.newBuilder().setItem(item).setPermanent(true)
                    .build());
        }
    }

    /** The one role assignments record an entity read with security names. */
    private static String control(Entity entity) {
        assertThat(entity.getAccess().getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        assertThat(entity.getAccess().getControlsList()).hasSize(1);
        return entity.getAccess().getControls(0).getNativeId();
    }

    private String documents(String siteId) {
        List<Entity> containers = new ArrayList<>();
        blocking.discover(DiscoverRequest.newBuilder().setConnection(connection)
                .setParent(ref("site", siteId)).build()).forEachRemaining(response -> containers.add(response.getEntity()));
        return containers.stream().filter(entity -> entity.getRef().getKind().equals("drive"))
                .filter(entity -> !unpack(entity, Drive.class).getIsSystem())
                .min(Comparator.comparing(entity -> !unpack(entity, Drive.class).getName().equals("Documents")))
                .orElseThrow().getRef().getNativeId();
    }

    /** Runs one custom action; the result frame first, then the receipts. */
    private List<InvokeActionResponse> invoke(String id, Message request) {
        List<InvokeActionResponse> frames = new ArrayList<>();
        blocking.invokeAction(InvokeActionRequest.newBuilder().setConnection(connection).setCustomActionId(id)
                .setRequest(Any.pack(request)).build()).forEachRemaining(frames::add);
        assertThat(frames.getFirst().hasResult()).as(id).isTrue();
        assertThat(frames.getLast().hasReceipt()).as(id).isTrue();
        return frames;
    }

    private Entity fetched(EntityRef ref, boolean security) {
        List<FetchFrame> frames = new ArrayList<>();
        blocking.fetch(FetchRequest.newBuilder().setConnection(connection).setRef(ref).setIncludeSecurity(security)
                .build()).forEachRemaining(response -> frames.add(response.getFrame()));
        return frames.getFirst().getEntity();
    }

    private static EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref(CONNECTION, kind, nativeId);
    }

    private static <T extends Message> T unpack(Entity entity, Class<T> type) {
        try {
            return entity.getPayload().unpack(type);
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftConnectorAccessIT] " + step + " -> " + result);
    }
}
