package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.Action;
import ai.pipestream.integration.v1.ActionSupport;
import ai.pipestream.integration.v1.ConnectorDescriptor;
import ai.pipestream.integration.v1.EntityKind;
import ai.pipestream.integration.v1.KindCapabilities;
import ai.pipestream.integration.v1.KindRole;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.DiscoverOptions;
import ai.pipestream.microsoft.v1.ExtractOptions;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The connector's self-description for the connector platform: one kind per
 * variant of {@link MicrosoftEntity}, with the role and scope of each.
 */
final class MicrosoftKinds {

    /** The connector id every entity ref and the catalog registration carry. */
    static final String CONNECTOR_ID = "microsoft";

    /** The kind of a site, the only top-level container. */
    static final String SITE = "site";
    /** The kind of a document library or OneDrive. */
    static final String DRIVE = "drive";
    /** The kind of a SharePoint list. */
    static final String LIST = "list";

    private static final Set<String> CONTENT = Set.of(SITE, DRIVE, "drive_item", LIST, "list_item");
    private static final Set<String> ACCESS_CONTROLS = Set.of("permission", "site_acl");
    private static final Set<String> PRINCIPALS = Set.of(DirectoryPass.USER, DirectoryPass.GROUP);
    private static final Set<String> MEMBERSHIPS = Set.of("site_group", "site_admins",
            DirectoryPass.GROUP_MEMBER);
    /** The kinds that live in the tenant itself and carry no scope. */
    private static final Set<String> TENANT_WIDE = Set.of(SITE, DirectoryPass.USER, DirectoryPass.GROUP);
    /** The kinds Discover returns, at the top level or under a site. */
    static final Set<String> DISCOVERED = Set.of(SITE, DRIVE, LIST);

    /** The kinds a pass with {@code include_security} sets {@code Entity.access} on. */
    private static final Set<String> REPORTS_ACCESS = Set.of(SITE, DRIVE, "drive_item", LIST, "list_item");
    /** The kinds whose incremental sweeps report deletes (Graph delta). */
    private static final Set<String> DELTA_DELETES = Set.of("drive_item", "list_item", DirectoryPass.USER,
            DirectoryPass.GROUP, DirectoryPass.GROUP_MEMBER);

    /** The kinds {@code Entity.parents} of a kind may name. */
    private static final Map<String, List<String>> PARENT_KINDS = Map.ofEntries(
            Map.entry(DRIVE, List.of(SITE)),
            Map.entry(LIST, List.of(SITE)),
            Map.entry("drive_item", List.of(DRIVE, "drive_item")),
            Map.entry("list_item", List.of(LIST)),
            Map.entry("permission", List.of(DRIVE, "drive_item", LIST, "list_item")),
            Map.entry("site_acl", List.of(SITE, LIST, "list_item")),
            Map.entry("site_group", List.of(SITE)),
            Map.entry("site_admins", List.of(SITE)),
            Map.entry(DirectoryPass.GROUP_MEMBER, List.of(DirectoryPass.GROUP)));

    private MicrosoftKinds() {
    }

    /**
     * Whether entities of a kind live in a site, drive, list or group and carry it as their scope.
     *
     * @param kind the kind id
     * @return false for sites, users and groups
     */
    static boolean scoped(String kind) {
        return !TENANT_WIDE.contains(kind);
    }

    /**
     * Builds the connector descriptor.
     *
     * @param version the connector build version; empty when not known
     * @return the descriptor Describe answers with
     */
    static ConnectorDescriptor descriptor(String version) {
        ConnectorDescriptor.Builder descriptor = ConnectorDescriptor.newBuilder()
                .setConnectorId(CONNECTOR_ID)
                .setDisplayName("Microsoft 365 (SharePoint, OneDrive, Entra)")
                .setVersion(version)
                .setSettingsType(ConnectorSettings.getDescriptor().getFullName())
                .setSecretsType(ConnectorSecrets.getDescriptor().getFullName())
                .setTypes(types())
                .addAllCustomActions(MicrosoftActions.declared());
        for (FieldDescriptor variant : MicrosoftEntity.getDescriptor().getOneofs().get(0).getFields()) {
            descriptor.addKinds(kind(variant));
        }
        return descriptor.build();
    }

    private static EntityKind kind(FieldDescriptor variant) {
        String id = variant.getName();
        EntityKind.Builder kind = EntityKind.newBuilder()
                .setKind(id)
                .setDisplayName(variant.getMessageType().getName())
                .setPayloadType(variant.getMessageType().getFullName())
                .setRole(role(id))
                .setScoped(scoped(id))
                .addAllParentKinds(PARENT_KINDS.getOrDefault(id, List.of()))
                .setCapabilities(capabilities(id))
                .setTopLevel(id.equals(SITE))
                .setBinary(id.equals("drive_item"));
        if (DISCOVERED.contains(id)) {
            kind.addActions(ActionSupport.newBuilder().setAction(Action.ACTION_DISCOVER)
                    .setOptionsType(DiscoverOptions.getDescriptor().getFullName()));
        }
        if (MicrosoftFetch.FETCHED.contains(id)) {
            kind.addActions(ActionSupport.newBuilder().setAction(Action.ACTION_FETCH));
        }
        if (MicrosoftExtract.EXTRACTED.contains(id)) {
            kind.addActions(ActionSupport.newBuilder().setAction(Action.ACTION_EXTRACT)
                    .setOptionsType(ExtractOptions.getDescriptor().getFullName()));
        }
        if (MicrosoftExtract.EXTRACTED.contains(id)) {
            kind.addActions(ActionSupport.newBuilder().setAction(Action.ACTION_WATCH)
                    .setOptionsType(ExtractOptions.getDescriptor().getFullName()));
        }
        if (MicrosoftWrite.WRITTEN.containsKey(id)) {
            kind.addActions(ActionSupport.newBuilder().setAction(Action.ACTION_WRITE));
        }
        return kind.build();
    }

    private static KindCapabilities capabilities(String kind) {
        KindCapabilities.Builder capabilities = KindCapabilities.newBuilder()
                .setReportsAccess(REPORTS_ACCESS.contains(kind))
                .setIncrementalReportsDeletes(DELTA_DELETES.contains(kind));
        MicrosoftWrite.Written written = MicrosoftWrite.WRITTEN.get(kind);
        if (written != null) {
            capabilities.setSupportsCreate(true).setSupportsDelete(true)
                    .setSupportsContentWrite(written.content())
                    .setCreateType(written.create().getDescriptorForType().getFullName())
                    .setWriteType(written.update().getDescriptorForType().getFullName());
        }
        return capabilities.build();
    }

    /**
     * The role of a kind.
     *
     * @param kind the kind id
     * @return its role
     * @throws IllegalStateException when the kind has none
     */
    static KindRole role(String kind) {
        if (ACCESS_CONTROLS.contains(kind)) {
            return KindRole.KIND_ROLE_ACCESS_CONTROL;
        }
        if (PRINCIPALS.contains(kind)) {
            return KindRole.KIND_ROLE_PRINCIPAL;
        }
        if (MEMBERSHIPS.contains(kind)) {
            return KindRole.KIND_ROLE_MEMBERSHIP;
        }
        if (CONTENT.contains(kind)) {
            return KindRole.KIND_ROLE_CONTENT;
        }
        throw new IllegalStateException("MicrosoftEntity variant " + kind + " has no role in MicrosoftKinds");
    }

    private static FileDescriptorSet types() {
        Map<String, FileDescriptor> files = new LinkedHashMap<>();
        collect(MicrosoftEntity.getDescriptor().getFile(), files);
        collect(ConnectorSettings.getDescriptor().getFile(), files);
        MicrosoftActions.types().forEach(type -> collect(type.getFile(), files));
        FileDescriptorSet.Builder set = FileDescriptorSet.newBuilder();
        files.values().forEach(file -> set.addFile(file.toProto()));
        return set.build();
    }

    private static void collect(FileDescriptor file, Map<String, FileDescriptor> files) {
        if (files.containsKey(file.getName())) {
            return;
        }
        for (FileDescriptor dependency : file.getDependencies()) {
            collect(dependency, files);
        }
        files.put(file.getName(), file);
    }
}
