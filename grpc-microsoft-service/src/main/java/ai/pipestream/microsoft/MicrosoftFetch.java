package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.FetchRequest;
import ai.pipestream.microsoft.v1.ConnectorSettings;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.DriveItemInclude;
import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.SharepointIds;
import ai.pipestream.microsoft.v1.Site;
import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.Timestamp;
import io.grpc.Status;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Set;
import opennlp.tools.util.StringUtil;

import static ai.pipestream.microsoft.ConnectorErrors.invalid;

/**
 * Reads one entity of a connection for Fetch: the same envelope a pass
 * sends for it, read again from Graph by the parts of its native id.
 */
final class MicrosoftFetch {

    /** The kinds Fetch reads. */
    static final Set<String> FETCHED = Set.of(MicrosoftKinds.SITE, MicrosoftKinds.DRIVE, "drive_item",
            MicrosoftKinds.LIST, "list_item", DirectoryPass.USER, "permission", "site_acl", "site_group",
            "site_admins", DirectoryPass.GROUP, DirectoryPass.GROUP_MEMBER);

    private static final MicrosoftValidator VALIDATOR = MicrosoftValidator.create();

    private final MicrosoftSessions.Session session;
    private final ConnectorSettings settings;
    private final MicrosoftCrawler.SiteWebs webs;
    private final InstantSource clock;
    private final MicrosoftMapper mapper = new MicrosoftMapper();
    private MicrosoftAccessFetch access;

    /**
     * Creates the reader of one connection.
     *
     * @param session the connection's Graph session
     * @param settings the connection's settings, whose site and drive ids bound what it reads
     * @param webs the SharePoint REST API of a site, for access control
     * @param clock the time source of {@code Entity.observed_at}
     */
    MicrosoftFetch(MicrosoftSessions.Session session, ConnectorSettings settings, MicrosoftCrawler.SiteWebs webs,
            InstantSource clock) {
        this.session = session;
        this.settings = settings;
        this.webs = webs;
        this.clock = clock;
    }

    /**
     * Reads the entity a request names.
     *
     * @param request the fetch
     * @return the envelope, its content as a reference only
     * @throws IOException when Graph cannot be read (404 when the entity is gone)
     * @throws InterruptedException when the calling thread is interrupted
     * @throws io.grpc.StatusRuntimeException INVALID_ARGUMENT for a ref this connector cannot read;
     *         FAILED_PRECONDITION / CONTENT_UNAVAILABLE for a revision that is not the current one
     */
    Entity read(FetchRequest request) throws IOException, InterruptedException {
        EntityRef ref = request.getRef();
        String connectionId = request.getConnection().getConnectionId();
        if (!ref.getConnectorId().equals(MicrosoftKinds.CONNECTOR_ID) || !ref.getConnectionId().equals(connectionId)) {
            throw invalid("ref must name an entity of this connection (connector " + MicrosoftKinds.CONNECTOR_ID + ")");
        }
        if (!FETCHED.contains(ref.getKind())) {
            throw invalid("Fetch reads " + String.join(", ", FETCHED.stream().sorted().toList()) + ", not "
                    + ref.getKind());
        }
        Entity entity = current(connectionId, ref, request.getIncludeSecurity());
        if (!request.getRevisionId().isEmpty() && !request.getRevisionId().equals(entity.getRevisionId())) {
            throw ConnectorErrors.contentUnavailable(ref.getKind() + " " + ref.getNativeId()
                    + " is no longer at revision " + request.getRevisionId()
                    + "; this connector reads the current revision only");
        }
        return entity;
    }

    /**
     * Reads the current envelope of an entity of a kind Fetch reads.
     *
     * @param connectionId the connection the envelope names
     * @param ref the entity
     * @return the envelope, its content as a reference only
     * @throws IOException when Graph cannot be read (404 when the entity is gone)
     * @throws InterruptedException when the calling thread is interrupted
     */
    Entity current(String connectionId, EntityRef ref) throws IOException, InterruptedException {
        return current(connectionId, ref, false);
    }

    /**
     * Reads the current envelope of an entity of a kind Fetch reads.
     *
     * @param connectionId the connection the envelope names
     * @param ref the entity
     * @param security whether to set {@code Entity.access} as a pass with {@code include_security} does
     * @return the envelope, its content as a reference only
     * @throws IOException when Graph or SharePoint cannot be read (404 when the entity is gone)
     * @throws InterruptedException when the calling thread is interrupted
     */
    Entity current(String connectionId, EntityRef ref, boolean security) throws IOException, InterruptedException {
        Instant observed = clock.instant();
        MicrosoftEntity found = record(ref.getKind(), ref.getNativeId());
        MicrosoftEntity record = (security ? withOwner(found) : found).toBuilder()
                .setIngestedAt(Timestamp.newBuilder().setSeconds(observed.getEpochSecond())
                        .setNanos(observed.getNano()))
                .build();
        VALIDATOR.requireValid(record);
        return MicrosoftEntities.toEntity(connectionId, record, observed, security, false);
    }

    /** A record with the entity id of the role assignments that apply to it, as a pass sets it. */
    private MicrosoftEntity withOwner(MicrosoftEntity record) throws IOException, InterruptedException {
        MicrosoftEntity.Builder owned = record.toBuilder();
        switch (record.getEntityCase()) {
            case DRIVE -> {
                Drive drive = record.getDrive();
                owned.setDrive(drive.toBuilder().setAclOwnerId(drive.getListId().isEmpty() ? ""
                        : access().listOwner(drive.getSiteId(), drive.getListId())));
            }
            case LIST -> owned.setList(record.getList().toBuilder()
                    .setAclOwnerId(access().listOwner(record.getList().getSiteId(), record.getList().getId())));
            case DRIVE_ITEM -> owned.setDriveItem(record.getDriveItem().toBuilder()
                    .setAclOwnerId(owner(record.getDriveItem())));
            case LIST_ITEM -> {
                ListItem item = record.getListItem();
                owned.setListItem(item.toBuilder().setAclOwnerId(access().itemOwner(item.getSiteId(),
                        item.getListId(), item.getId())));
            }
            default -> {
                return record;
            }
        }
        return owned.build();
    }

    /** The role assignments of a drive item; empty when its drive is no SharePoint library. */
    private String owner(DriveItem item) throws IOException, InterruptedException {
        SharepointIds ids = item.getSharepointIds();
        String siteId = siteId(ids);
        if (siteId.isEmpty() || ids.getListId().isBlank()) {
            return "";
        }
        allowSite(siteId);
        return item.getIsRoot() ? access().listOwner(siteId, ids.getListId())
                : access().itemOwner(siteId, ids.getListId(), ids.getListItemId());
    }

    private MicrosoftAccessFetch access() {
        if (access == null) {
            access = new MicrosoftAccessFetch(session, this, webs);
        }
        return access;
    }

    /**
     * Reads the record of one kind Fetch reads by its native id.
     *
     * @param kind the kind
     * @param nativeId the native id
     * @return the record
     * @throws IOException when Graph or SharePoint cannot be read (404 when the entity is gone)
     * @throws InterruptedException when the calling thread is interrupted
     */
    MicrosoftEntity record(String kind, String nativeId) throws IOException, InterruptedException {
        MicrosoftEntity.Builder record = MicrosoftEntity.newBuilder();
        switch (kind) {
            case MicrosoftKinds.SITE -> {
                Site site = site(parts(nativeId, 1, kind).get(0));
                record.setEntityId(site.getId()).setSite(site);
            }
            case MicrosoftKinds.DRIVE -> {
                Drive drive = drive(parts(nativeId, 1, kind).get(0));
                record.setEntityId(drive.getId()).setDrive(drive);
            }
            case MicrosoftKinds.LIST -> {
                List<String> ids = parts(nativeId, 2, kind);
                allowSite(ids.get(0));
                String route = GraphPaths.list(ids.get(0), ids.get(1));
                SharePointList list = mapper.toList(get(List.of(route + "?$select=" + GraphPaths.LIST_SELECT, route)),
                        ids.get(0));
                record.setEntityId(list.getId()).setList(list);
            }
            case "drive_item" -> {
                List<String> ids = parts(nativeId, 2, kind);
                DriveItem item = driveItem(ids.get(0), ids.get(1));
                record.setEntityId(item.getId()).setDriveItem(item);
            }
            case "list_item" -> {
                List<String> ids = parts(nativeId, 3, kind);
                allowSite(ids.get(0));
                ListItemReader reader = new ListItemReader(session.pager(), mapper, ids.get(0), ids.get(1), false,
                        false);
                ListItem item = reader.read(get(reader.itemCandidates(ids.get(2))));
                record.setEntityId(MicrosoftEntityIds.listItem(item)).setListItem(item);
            }
            case "permission", "site_acl", "site_group", "site_admins", DirectoryPass.GROUP_MEMBER -> {
                return access().record(kind, nativeId);
            }
            case DirectoryPass.GROUP -> {
                String route = DirectoryWriter.group(parts(nativeId, 1, kind).get(0));
                record.setEntityId(nativeId).setGroup(mapper.toGroup(get(List.of(
                        route + "?$select=" + GraphPaths.GROUP_SELECT, route))));
            }
            default -> {
                String route = "/users/" + GraphPaths.segment(parts(nativeId, 1, kind).get(0), "user id");
                record.setEntityId(nativeId).setUser(mapper.toUser(get(List.of(
                        route + "?$select=" + GraphPaths.USER_SELECT, route))));
            }
        }
        return record.build();
    }

    private Site site(String siteId) throws IOException, InterruptedException {
        allowSite(siteId);
        String route = "/sites/" + GraphPaths.site(siteId);
        return mapper.toSite(get(List.of(route + "?$select=" + GraphPaths.SITE_SELECT, route)));
    }

    /** A drive with the site its SharePoint ids name; the drive must be one the connection covers. */
    private Drive drive(String driveId) throws IOException, InterruptedException {
        allowDrive(driveId);
        String route = GraphPaths.drive(driveId);
        Drive drive = mapper.toDrive(get(List.of(route + "?$select=" + GraphPaths.DRIVE_SELECT, route)));
        String siteId = siteId(drive.getSharepointIds());
        if (siteId.isEmpty()) {
            throw Status.FAILED_PRECONDITION.withDescription("drive " + driveId
                    + " names no SharePoint site; this connector reads the drives of sites").asRuntimeException();
        }
        session.driveSite(driveId, siteId);
        allowSite(siteId);
        return drive.toBuilder().setSiteId(siteId).build();
    }

    /**
     * Fails unless the connection covers a drive: one of its drive_ids, and of its site_ids. The
     * drive is read from Graph only when the session does not know its site yet.
     *
     * @param driveId the drive id
     * @throws IOException when Graph cannot be read
     * @throws InterruptedException when the calling thread is interrupted
     */
    void requireDrive(String driveId) throws IOException, InterruptedException {
        allowDrive(driveId);
        if (settings.getSiteIdsList().isEmpty()) {
            return;
        }
        String siteId = session.driveSite(driveId);
        if (siteId == null) {
            drive(driveId);
        } else {
            allowSite(siteId);
        }
    }

    /** A drive item as a pass reads it, list columns included. */
    private DriveItem driveItem(String driveId, String itemId) throws IOException, InterruptedException {
        requireDrive(driveId);
        DriveItemExpander expander = new DriveItemExpander(session.files(), mapper,
                DriveItemExpander.Flags.of(false, DriveItemInclude.getDefaultInstance(), true));
        DriveItem item = mapper.toDriveItem(get(expander.candidates(GraphPaths.item(driveId, itemId))), driveId);
        return expander.expand(item);
    }

    private JsonNode get(List<String> candidates)
            throws IOException, InterruptedException {
        return session.pager().get(candidates, Map.of());
    }

    /**
     * Fails unless the connection covers a site.
     *
     * @param siteId the Graph site id
     */
    void allowSite(String siteId) {
        if (!settings.getSiteIdsList().isEmpty() && !settings.getSiteIdsList().contains(siteId)) {
            throw invalid("site " + siteId + " is outside the connection's site_ids");
        }
    }

    private void allowDrive(String driveId) {
        if (!settings.getDriveIdsList().isEmpty() && !settings.getDriveIdsList().contains(driveId)) {
            throw invalid("drive " + driveId + " is outside the connection's drive_ids");
        }
    }

    /**
     * The Graph id of the site SharePoint ids name: {@code host,site collection id,web id}.
     *
     * @param ids the SharePoint ids of a drive or list
     * @return the site id; empty when the ids do not name a site
     */
    static String siteId(SharepointIds ids) {
        if (ids.getSiteUrl().isBlank() || ids.getSiteId().isBlank() || ids.getWebId().isBlank()) {
            return "";
        }
        String host = URI.create(ids.getSiteUrl()).getHost();
        return host == null ? "" : host + "," + ids.getSiteId() + "," + ids.getWebId();
    }

    /**
     * The parts of a native id joined by {@code /}.
     *
     * @param nativeId the id
     * @param count how many parts there must be, none blank
     * @param kind the kind, for the error
     * @return the parts
     */
    static List<String> parts(String nativeId, int count, String kind) {
        List<String> parts = List.of(StringUtil.split(nativeId, '/', -1));
        if (parts.size() != count || parts.stream().anyMatch(String::isBlank)) {
            throw invalid("ref.native_id of a " + kind + " is " + switch (count) {
                case 1 -> "its Graph id";
                case 2 -> kind.equals(MicrosoftKinds.LIST) ? "site/list" : "drive/item";
                default -> "site/list/item";
            });
        }
        return parts;
    }
}
