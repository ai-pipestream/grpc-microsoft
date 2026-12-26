package ai.pipestream.microsoft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.AddSiteGroupMemberRequest;
import ai.pipestream.microsoft.v1.AddSiteRoleAssignmentRequest;
import ai.pipestream.microsoft.v1.ConnectorSecrets;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.CreateSiteGroupRequest;
import ai.pipestream.microsoft.v1.DeleteSiteGroupRequest;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListSiteChangesRequest;
import ai.pipestream.microsoft.v1.RemoveSiteGroupMemberRequest;
import ai.pipestream.microsoft.v1.SetSiteRoleInheritanceRequest;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteChangeObject;
import ai.pipestream.microsoft.v1.SiteChangeScope;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SitePrincipal;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import ai.pipestream.microsoft.v1.SiteSecurable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import microsoft.graph.connectors.contracts.grpc.ContentItem;
import microsoft.graph.connectors.contracts.grpc.CrawlCheckpoint;
import microsoft.graph.connectors.contracts.grpc.CrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.IncrementalCrawlStreamBit;
import microsoft.graph.connectors.contracts.grpc.OperationResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Who may read, from the test site to Microsoft's crawl contract: crawls
 * through the Copilot adapter, the core and the connector, around a new file
 * that a new SharePoint group may read, while an Entra group joins and leaves
 * that group, and around a folder that moves into and out of one that group
 * may read. Deletes the folders and the SharePoint groups. Runs in
 * {@code liveWriteTest} with {@code MICROSOFT_LIVE_WRITE=1},
 * {@code MICROSOFT_SITE_ID} and {@code MICROSOFT_CLIENT_CERT_PEM}; skips
 * otherwise. {@link MicrosoftCopilotAccessTest} does the same on recorded
 * answers.
 */
class MicrosoftCopilotAccessIT {

    /** How long a change may take to show in a crawl. */
    private static final Duration SHOWS_WITHIN = Duration.ofMinutes(5);
    private static final Duration BETWEEN_CRAWLS = Duration.ofSeconds(2);
    /** How SharePoint names the claim for a Microsoft 365 group; {@code _o} after the id names its owners. */
    private static final String GROUP_CLAIM = "c:0o.c|federateddirectoryclaimprovider|";
    /** SharePoint's role type of the Read level. */
    private static final int READER = 2;

    private final String name = "pipestream-copilot-access-" + System.currentTimeMillis();
    private String siteId;
    private GraphClient graph;
    private CorePasses core;
    private CopilotAgent agent;
    /** The route of the folder the test made; null before. */
    private String folder;
    /** The SharePoint group the test made; 0 before. */
    private int siteGroup;

    @BeforeEach
    void start() throws Exception {
        assumeTrue("1".equals(System.getenv(MicrosoftLiveWriteIT.ENV_LIVE_WRITE)),
                MicrosoftLiveWriteIT.ENV_LIVE_WRITE + " is not 1; skipping");
        siteId = System.getenv(MicrosoftConnectorConfig.ENV_SITE_ID);
        assumeTrue(siteId != null && !siteId.isBlank(), "no MICROSOFT_SITE_ID; skipping");
        siteId = siteId.trim();
        String certificate = System.getenv(MicrosoftConnectorConfig.ENV_CLIENT_CERT_PEM);
        assumeTrue(certificate != null && !certificate.isBlank(), "no MICROSOFT_CLIENT_CERT_PEM; skipping");
        MicrosoftConnectorConfig config = MicrosoftConnectorConfig.fromEnvironment();
        graph = LiveLeftovers.client();
        core = CorePasses.start(new MicrosoftConnectorGrpcService(MicrosoftLimits.DEFAULTS, TestTransport.PLAINTEXT),
                ConnectionContext.newBuilder().setSettings(Any.pack(ConnectorSettings.newBuilder()
                                .setTenantId(config.tenantId()).setClientId(config.clientId()).addSiteIds(siteId)
                                .build()))
                        .setSecrets(Any.pack(ConnectorSecrets.newBuilder().setClientCertificatePem(certificate)
                                .build())).build());
        agent = new CopilotAgent(TestTransport.PLAINTEXT, core.target(), CorePasses.CONNECTION);
    }

    @AfterEach
    void stop() throws Exception {
        if (graph == null) {
            return;
        }
        try (GraphClient cleaner = graph) {
            if (folder != null) {
                cleaner.delete(folder);
            }
        } finally {
            if (siteGroup != 0) {
                core.invoke("delete_site_group", DeleteSiteGroupRequest.newBuilder().setSiteId(siteId)
                        .setGroupId(siteGroup).build());
            }
            if (agent != null) {
                agent.close();
            }
            if (core != null) {
                core.close();
            }
        }
    }

    @Test
    void whoMayReadAFileReachesTheNextCrawls() throws Exception {
        String driveId = graph.get("/sites/" + GraphPaths.site(siteId) + "/drive?$select=id").path("id").asString();
        JsonNode file = new GraphFiles(graph).upload(driveId, "/" + name, "read.txt",
                ("who may read " + name).getBytes(StandardCharsets.UTF_8), "text/plain");
        String fileId = file.path("id").asString();
        folder = "/drives/" + driveId + "/items/" + file.path("parentReference").path("id").asString();
        String itemId = driveId + "/" + fileId;
        List<String> admins = payload("site_admins", "site_admins/" + siteId, SiteAdmins.class).getAdminsList()
                .stream().map(SitePrincipal::getDirectoryObjectId).filter(user -> !user.isEmpty())
                .map(user -> "Grant User " + user).toList();
        assertThat(admins).as("the administrators of the test site").isNotEmpty();

        List<CrawlStreamBit> full = agent.crawl(CopilotAgent.SECRET, CorePasses.CONNECTION);
        assertThat(full.getLast().getStatus().getResult()).as("%s", full.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        assertThat(full.getLast().getStatus().getStatusMessage()).doesNotContain("readers");
        List<ContentItem> items = full.stream().filter(CrawlStreamBit::hasCrawlItem)
                .map(bit -> bit.getCrawlItem().getContentItem()).toList();
        assertThat(items).isNotEmpty().allSatisfy(item -> assertThat(CopilotAgent.readers(item)).containsAll(admins)
                .allMatch(entry -> entry.startsWith("Grant ")));
        assertThat(full).anyMatch(bit -> bit.getCrawlItem().getItemId().equals(itemId));
        report("a full crawl", items.size() + " items, each with its readers, the " + admins.size()
                + " administrator(s) among them");

        letOneGroupRead(listItem(driveId, fileId));
        Crawled alone = crawlUntil(CopilotAgent.stored(full), itemId,
                readers -> List.copyOf(readers).equals(admins));
        report("the file with role assignments of its own, for an empty group", "administrators alone, crawl "
                + alone.crawls());

        String entraGroup = entraGroup();
        List<String> owners = StreamSupport.stream(graph.get("/groups/" + entraGroup
                        + "/owners?$select=id,userPrincipalName").path("value").spliterator(), false)
                .filter(owner -> !owner.path("userPrincipalName").asString("").isEmpty())
                .map(owner -> "Grant User " + owner.path("id").asString()).toList();
        SitePrincipal members = join(GROUP_CLAIM + entraGroup);
        SitePrincipal claim = join(GROUP_CLAIM + entraGroup + "_o");
        assertThat(claim.getDirectoryGroupOwners()).isTrue();
        assertThat(claim.getGroupOwners().getCompleteness()).isEqualTo(AclCompleteness.ACL_COMPLETENESS_COMPLETE);
        assertThat(claim.getGroupOwners().getOwnersCount()).isGreaterThanOrEqualTo(owners.size());
        Crawled joined = crawlUntil(alone.checkpoint(), itemId,
                readers -> readers.contains("Grant Group " + entraGroup));
        assertThat(joined.readers()).containsAll(admins).containsAll(owners);
        report("an Entra group and its owners joined the group", "in the list, with " + owners.size()
                + " owner(s), crawl " + joined.crawls());

        for (SitePrincipal member : List.of(members, claim)) {
            core.invoke("remove_site_group_member", RemoveSiteGroupMemberRequest.newBuilder().setSiteId(siteId)
                    .setGroupId(siteGroup).setMemberId(member.getId()).build());
        }
        Crawled left = crawlUntil(joined.checkpoint(), itemId, readers -> readers.equals(admins));
        report("both left the group", "administrators alone, crawl " + left.crawls());

        graph.delete(folder);
        folder = null;
        Instant end = Instant.now().plus(SHOWS_WITHIN);
        CrawlCheckpoint checkpoint = left.checkpoint();
        for (int crawls = 1;; crawls++) {
            List<IncrementalCrawlStreamBit> bits = since(checkpoint);
            if (bits.stream().anyMatch(bit -> bit.getCrawlItem().hasDeletedItem()
                    && bit.getCrawlItem().getItemId().equals(itemId))) {
                report("the folder deleted", "the file as a deleted item, crawl " + crawls);
                return;
            }
            assertThat(Instant.now()).as("the delete does not show").isBefore(end);
            checkpoint = CopilotAgent.stored(bits, checkpoint);
            Thread.sleep(BETWEEN_CRAWLS);
        }
    }

    @Test
    void whatIsInAMovedFolderTakesTheReadersOfItsNewPlace() throws Exception {
        String driveId = graph.get("/sites/" + GraphPaths.site(siteId) + "/drive?$select=id").path("id").asString();
        GraphFiles files = new GraphFiles(graph);
        String closed = upload(files, driveId, "closed", "kept.txt").path("parentReference").path("id").asString();
        String top = graph.get("/drives/" + driveId + "/items/" + closed + "?$select=parentReference")
                .path("parentReference").path("id").asString();
        folder = "/drives/" + driveId + "/items/" + top;
        JsonNode file = upload(files, driveId, "open", "inner.txt");
        String open = file.path("parentReference").path("id").asString();
        String itemId = driveId + "/" + file.path("id").asString();
        letOneGroupRead(listItem(driveId, closed));
        String entraGroup = entraGroup();
        join(GROUP_CLAIM + entraGroup);
        String entry = "Grant Group " + entraGroup;

        List<CrawlStreamBit> full = agent.crawl(CopilotAgent.SECRET, CorePasses.CONNECTION);
        assertThat(full.getLast().getStatus().getResult()).as("%s", full.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        // Graph's delta may name an item more than once; the last one counts.
        Map<String, List<String>> readers = full.stream().filter(CrawlStreamBit::hasCrawlItem)
                .collect(Collectors.toMap(bit -> bit.getCrawlItem().getItemId(),
                        bit -> CopilotAgent.readers(bit.getCrawlItem().getContentItem()),
                        (earlier, later) -> later));
        assertThat(readers.get(driveId + "/" + closed)).contains(entry);
        assertThat(readers.get(itemId)).isNotEmpty().doesNotContain(entry);

        Crawled moved = crawlUntil(move(driveId, open, closed, CopilotAgent.stored(full)), itemId,
                list -> list.contains(entry));
        report("a folder moved into one the group may read", "the file in it has the group, crawl "
                + moved.crawls());

        Crawled back = crawlUntil(move(driveId, open, top, moved.checkpoint()), itemId,
                list -> !list.contains(entry));
        assertThat(back.readers()).isEqualTo(readers.get(itemId));
        report("the folder moved back", "the file has its readers from before, crawl " + back.crawls());
    }

    private JsonNode upload(GraphFiles files, String driveId, String below, String file)
            throws IOException, InterruptedException {
        return files.upload(driveId, "/" + name + "/" + below, file,
                (file + " of " + name).getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    /** Moves a folder, and reports what Graph's delta and the site's change log say of it. */
    private CrawlCheckpoint move(String driveId, String itemId, String into, CrawlCheckpoint checkpoint)
            throws Exception {
        String link = graph.get("/drives/" + driveId + "/root/delta?token=latest").path("@odata.deltaLink").asString();
        try (MicrosoftGrpcService service = new MicrosoftGrpcService(MicrosoftConnectorConfig.fromEnvironment(),
                new GraphFiles(LiveLeftovers.client()))) {
            SharePointRest.Web web = service.siteWebs(service.sessions().session()).web(siteId);
            ListSiteChangesRequest log = ListSiteChangesRequest.newBuilder().setSiteId(siteId)
                    .setScope(SiteChangeScope.SITE_CHANGE_SCOPE_WEB)
                    .addObjects(SiteChangeObject.SITE_CHANGE_OBJECT_ITEM).build();
            String token = SiteChanges.read(web, log.toBuilder().setChangeToken(SiteChanges.LATEST).build(),
                    change -> { });
            ObjectNode parent = Recordings.JSON.createObjectNode();
            parent.putObject("parentReference").put("id", into);
            graph.patch("/drives/" + driveId + "/items/" + itemId, parent);
            List<String> logged = new ArrayList<>();
            SiteChanges.read(web, log.toBuilder().setChangeToken(token).build(),
                    change -> logged.add(change.getType() + " of item " + change.getItemId()));
            List<String> delta = StreamSupport.stream(graph.get(link).path("value").spliterator(), false)
                    .map(item -> item.path("name").asString()).toList();
            report("a move of folder " + listItem(driveId, itemId).getListItem().getItemId(),
                    "the change log has " + logged + ", the delta " + delta);
        }
        return checkpoint;
    }

    /** Gives a file or folder role assignments of its own: a new SharePoint group may read it. */
    private void letOneGroupRead(SiteSecurable securable) {
        core.invoke("set_site_role_inheritance", SetSiteRoleInheritanceRequest.newBuilder()
                .setSecurable(securable).build());
        core.invoke("create_site_group", CreateSiteGroupRequest.newBuilder().setSiteId(siteId).setTitle(name)
                .setDescription(name + LiveLeftovers.NOTE).build()).forEach(receipt -> siteGroup =
                        Integer.parseInt(receipt.getEntity().getNativeId()
                                .substring(receipt.getEntity().getNativeId().lastIndexOf('/') + 1)));
        core.invoke("add_site_role_assignment", AddSiteRoleAssignmentRequest.newBuilder().setSecurable(securable)
                .setPrincipalId(siteGroup).setRoleDefinitionId(readLevel()).build());
    }

    /**
     * A crawl that sent the file with the readers a test waits for.
     *
     * @param readers its access list
     * @param checkpoint where the next crawl resumes
     * @param crawls how many crawls it took
     */
    private record Crawled(List<String> readers, CrawlCheckpoint checkpoint, int crawls) {
    }

    /** Crawls what changed until the file comes with the readers expected. */
    private Crawled crawlUntil(CrawlCheckpoint checkpoint, String itemId, Predicate<List<String>> expected)
            throws InterruptedException {
        Instant end = Instant.now().plus(SHOWS_WITHIN);
        CrawlCheckpoint from = checkpoint;
        for (int crawls = 1;; crawls++) {
            List<IncrementalCrawlStreamBit> bits = since(from);
            Optional<List<String>> readers = bits.stream()
                    .filter(bit -> bit.getCrawlItem().getItemId().equals(itemId))
                    .map(bit -> CopilotAgent.readers(bit.getCrawlItem().getContentItem())).findFirst();
            from = CopilotAgent.stored(bits, from);
            if (readers.isPresent() && expected.test(readers.get())) {
                return new Crawled(readers.get(), from, crawls);
            }
            assertThat(Instant.now()).as("the readers do not show; the last crawl had %s", readers).isBefore(end);
            Thread.sleep(BETWEEN_CRAWLS);
        }
    }

    private List<IncrementalCrawlStreamBit> since(CrawlCheckpoint checkpoint) {
        List<IncrementalCrawlStreamBit> bits = agent.crawlSince(checkpoint, CorePasses.CONNECTION);
        assertThat(bits.getLast().getStatus().getResult()).as("%s", bits.getLast().getStatus())
                .isEqualTo(OperationResult.Success);
        assertThat(bits.getLast().getStatus().getStatusMessage()).doesNotContain("readers");
        return bits;
    }

    /** Adds a member to the group of the test, and returns it as Fetch reads the group. */
    private SitePrincipal join(String loginName) {
        core.invoke("add_site_group_member", AddSiteGroupMemberRequest.newBuilder().setSiteId(siteId)
                .setGroupId(siteGroup).setLoginName(loginName).build());
        return payload("site_group", "site_group/" + siteId + "/" + siteGroup, SiteGroupMembers.class)
                .getMembersList().stream().filter(member -> member.getLoginName().equals(loginName)).findFirst()
                .orElseThrow();
    }

    private SiteSecurable listItem(String driveId, String fileId) throws IOException, InterruptedException {
        JsonNode ids = graph.get("/drives/" + driveId + "/items/" + fileId + "?$select=sharepointIds")
                .path("sharepointIds");
        return SiteSecurable.newBuilder().setListItem(ListItemRef.newBuilder().setSiteId(siteId)
                .setListId(ids.path("listId").asString()).setItemId(ids.path("listItemId").asString())).build();
    }

    /** The id of the Read level, which the site gives its visitors. */
    private long readLevel() {
        return assignments().stream().flatMap(assignment -> assignment.getRolesList().stream())
                .filter(role -> role.getRoleTypeKind() == READER).findFirst().orElseThrow().getId();
    }

    /** The Microsoft 365 group the site knows already. */
    private String entraGroup() {
        return assignments().stream().map(SiteRoleAssignment::getMember)
                .filter(member -> member.getLoginName().startsWith(GROUP_CLAIM))
                .map(SitePrincipal::getDirectoryObjectId).findFirst().orElseThrow();
    }

    private List<SiteRoleAssignment> assignments() {
        return payload("site_acl", "site_acl/site/" + siteId, SiteAcl.class).getAssignmentsList();
    }

    private <T extends Message> T payload(String kind, String nativeId, Class<T> type) {
        EntityRef ref = MicrosoftEntities.ref(CorePasses.CONNECTION, kind, nativeId);
        try {
            return core.fetch(ref).getPayload().unpack(type);
        } catch (InvalidProtocolBufferException e) {
            throw new AssertionError(e);
        }
    }

    private static void report(String step, String result) {
        System.out.println("[MicrosoftCopilotAccessIT] " + step + " -> " + result);
    }
}
