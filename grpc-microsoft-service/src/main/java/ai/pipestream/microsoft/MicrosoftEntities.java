package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.AclCompleteness;
import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.Content;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityAccess;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.DirectoryMember;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.DriveItem;
import ai.pipestream.microsoft.v1.GraphGroupMember;
import ai.pipestream.microsoft.v1.GraphUser;
import ai.pipestream.microsoft.v1.ListItem;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import ai.pipestream.microsoft.v1.Permission;
import ai.pipestream.microsoft.v1.PermissionTarget;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SiteSecurable;
import com.google.protobuf.Any;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import java.time.Instant;

/** Microsoft records as the connector platform's entity envelopes. */
final class MicrosoftEntities {

    private MicrosoftEntities() {
    }

    /**
     * The identity of an entity of this connector.
     *
     * @param connectionId the catalog connection; empty for an unsaved one
     * @param kind the kind id
     * @param nativeId the Graph id, or the connector's id of a record Graph gives none
     * @return the ref
     */
    static EntityRef ref(String connectionId, String kind, String nativeId) {
        return EntityRef.newBuilder()
                .setConnectorId(MicrosoftKinds.CONNECTOR_ID)
                .setConnectionId(connectionId)
                .setKind(kind)
                .setNativeId(nativeId)
                .build();
    }

    /**
     * A site as Discover returns it.
     *
     * @param connection the connection it was read through
     * @param site the site
     * @param observed when it was read
     * @return the envelope
     */
    static Entity site(ConnectionContext connection, Site site, Instant observed) {
        return toEntity(connection.getConnectionId(), MicrosoftEntity.newBuilder().setEntityId(site.getId())
                .setSite(site).build(), observed, false, false);
    }

    /**
     * A drive as Discover returns it.
     *
     * @param connection the connection it was read through
     * @param drive the drive; its {@code site_id} names the site
     * @param observed when it was read
     * @return the envelope
     */
    static Entity drive(ConnectionContext connection, Drive drive, Instant observed) {
        return toEntity(connection.getConnectionId(), MicrosoftEntity.newBuilder().setEntityId(drive.getId())
                .setDrive(drive).build(), observed, false, false);
    }

    /**
     * A list as Discover returns it.
     *
     * @param connection the connection it was read through
     * @param list the list; its {@code site_id} names the site
     * @param observed when it was read
     * @return the envelope
     */
    static Entity list(ConnectionContext connection, SharePointList list, Instant observed) {
        return toEntity(connection.getConnectionId(), MicrosoftEntity.newBuilder().setEntityId(list.getId())
                .setList(list).build(), observed, false, false);
    }

    /**
     * One record of the crawler as an envelope: the payload is the record's
     * entity, scoped to the site, drive or list it lives in. With security the
     * ACL owner a drive, list or item names moves out of the payload into
     * {@code Entity.access}.
     *
     * @param connectionId the catalog connection
     * @param record the crawler's record
     * @param observed when it was read
     * @param security whether the pass read security
     * @param partial whether the envelope is not the canonical one
     * @return the envelope
     */
    static Entity toEntity(String connectionId, MicrosoftEntity record, Instant observed, boolean security,
            boolean partial) {
        Entity.Builder entity = Entity.newBuilder()
                .setRef(ref(connectionId, kind(record), nativeId(record)))
                .setObservedAt(timestamp(observed))
                .setPartial(partial);
        switch (record.getEntityCase()) {
            case SITE -> site(entity, connectionId, record.getSite(), security);
            case DRIVE -> drive(entity, connectionId, record.getDrive(), security);
            case DRIVE_ITEM -> driveItem(entity, connectionId, record.getDriveItem(), security);
            case LIST -> list(entity, connectionId, record.getList(), security);
            case LIST_ITEM -> listItem(entity, connectionId, record.getListItem(), security);
            case USER -> user(entity, record.getUser());
            case PERMISSION -> permission(entity, connectionId, record.getPermission());
            case SITE_GROUP -> siteGroup(entity, connectionId, record.getSiteGroup());
            case SITE_ACL -> siteAcl(entity, connectionId, record.getSiteAcl());
            case SITE_ADMINS -> siteAdmins(entity, connectionId, record.getSiteAdmins());
            case GROUP -> common(entity, record.getGroup(), "", record.getGroup().getDisplayName(), "", null);
            case GROUP_MEMBER -> groupMember(entity, connectionId, record.getGroupMember());
            case ENTITY_NOT_SET -> throw new IllegalStateException("record " + record.getEntityId() + " has no entity");
        }
        return entity.build();
    }

    /**
     * The identity-only envelope of a record a pass found deleted.
     *
     * @param connectionId the catalog connection
     * @param record the deleted record
     * @param observed when the delete was read
     * @return the envelope: ref, scope and parents only
     */
    static Entity deleted(String connectionId, MicrosoftEntity record, Instant observed) {
        Entity full = toEntity(connectionId, record, observed, false, false);
        Entity.Builder entity = Entity.newBuilder().setRef(full.getRef()).setObservedAt(full.getObservedAt())
                .addAllParents(full.getParentsList());
        if (full.hasScope()) {
            entity.setScope(full.getScope());
        }
        return entity.build();
    }

    /**
     * The kind id of a record: the name of its {@code MicrosoftEntity} arm.
     *
     * @param record the record
     * @return the kind
     */
    static String kind(MicrosoftEntity record) {
        if (record.getEntityCase() == MicrosoftEntity.EntityCase.ENTITY_NOT_SET) {
            throw new IllegalStateException("record " + record.getEntityId() + " has no entity");
        }
        return MicrosoftEntity.getDescriptor().findFieldByNumber(record.getEntityCase().getNumber()).getName();
    }

    /**
     * The native id of a record's envelope: everything a Graph route needs to
     * read it again. A site and a drive are their Graph id; a list is
     * {@code site/list}; a drive item {@code drive/item}; a list item
     * {@code site/list/item}; every other kind is its entity id.
     *
     * @param record the record
     * @return the native id
     */
    static String nativeId(MicrosoftEntity record) {
        return switch (record.getEntityCase()) {
            case LIST -> listId(record.getList().getSiteId(), record.getList().getId());
            case DRIVE_ITEM -> driveItemId(record.getDriveItem().getDriveId(), record.getDriveItem().getId());
            case LIST_ITEM -> listItemId(record.getListItem().getSiteId(), record.getListItem().getListId(),
                    record.getListItem().getId());
            default -> record.getEntityId();
        };
    }

    /**
     * The native id of a list.
     *
     * @param siteId the site
     * @param listId the list
     * @return {@code site/list}
     */
    static String listId(String siteId, String listId) {
        return siteId + "/" + listId;
    }

    /**
     * The native id of a drive item.
     *
     * @param driveId the drive
     * @param itemId the item
     * @return {@code drive/item}
     */
    static String driveItemId(String driveId, String itemId) {
        return driveId + "/" + itemId;
    }

    /**
     * The native id of a list item.
     *
     * @param siteId the site
     * @param listId the list
     * @param itemId the item
     * @return {@code site/list/item}
     */
    static String listItemId(String siteId, String listId, String itemId) {
        return siteId + "/" + listId + "/" + itemId;
    }

    private static void site(Entity.Builder entity, String connectionId, Site site, boolean security) {
        common(entity, site, site.getEtag(), site.getDisplayName().isBlank() ? site.getName() : site.getDisplayName(),
                site.getWebUrl(), site.hasLastModifiedAt() ? site.getLastModifiedAt() : null);
        if (security) {
            entity.setAccess(access(connectionId, MicrosoftEntityIds.siteAcl(
                    SiteSecurable.newBuilder().setSiteId(site.getId()).build())));
        }
    }

    private static void drive(Entity.Builder entity, String connectionId, Drive drive, boolean security) {
        underSite(entity, connectionId, drive.getSiteId());
        String owner = drive.getAclOwnerId();
        common(entity, drive.toBuilder().clearAclOwnerId().build(), drive.getEtag(), drive.getName(),
                drive.getWebUrl(), drive.hasLastModifiedAt() ? drive.getLastModifiedAt() : null);
        if (security) {
            entity.setAccess(access(connectionId, owner));
        }
    }

    private static void list(Entity.Builder entity, String connectionId, SharePointList list, boolean security) {
        underSite(entity, connectionId, list.getSiteId());
        String owner = list.getAclOwnerId();
        common(entity, list.toBuilder().clearAclOwnerId().build(), list.getEtag(),
                list.getDisplayName().isBlank() ? list.getName() : list.getDisplayName(), list.getWebUrl(),
                list.hasLastModifiedAt() ? list.getLastModifiedAt() : null);
        if (security) {
            entity.setAccess(access(connectionId, owner));
        }
    }

    private static void driveItem(Entity.Builder entity, String connectionId, DriveItem item, boolean security) {
        require(item.getDriveId(), entity, "drive");
        EntityRef drive = ref(connectionId, MicrosoftKinds.DRIVE, item.getDriveId());
        entity.setScope(drive);
        entity.addParents(item.getIsRoot() || item.getParentId().isBlank() ? drive
                : ref(connectionId, "drive_item", driveItemId(item.getDriveId(), item.getParentId())));
        String owner = item.getAclOwnerId();
        DriveItem payload = payload(item);
        common(entity, payload, item.getEtag(), item.getName(), item.getWebUrl(),
                item.hasLastModifiedAt() ? item.getLastModifiedAt() : null);
        entity.setRevisionId(MicrosoftRevisions.of(item.getEtag(), unexpanded(payload)));
        entity.setContentRevisionId(item.getCtag());
        if (item.hasFile()) {
            entity.setContent(Content.newBuilder()
                    .setMediaType(item.getFile().getMimeType())
                    .setSizeBytes(item.getSize())
                    .setReference(GraphPaths.drive(item.getDriveId()) + "/items/" + item.getId()));
        }
        if (security) {
            entity.setAccess(access(connectionId, owner));
        }
    }

    private static void listItem(Entity.Builder entity, String connectionId, ListItem item, boolean security) {
        require(item.getListId(), entity, "list");
        require(item.getSiteId(), entity, "site");
        EntityRef list = ref(connectionId, MicrosoftKinds.LIST, listId(item.getSiteId(), item.getListId()));
        entity.setScope(list).addParents(list);
        String owner = item.getAclOwnerId();
        ListItem payload = payload(item);
        common(entity, payload, item.getEtag(), item.getName(), item.getWebUrl(),
                item.hasLastModifiedAt() ? item.getLastModifiedAt() : null);
        entity.setRevisionId(MicrosoftRevisions.of(item.getEtag(),
                payload.toBuilder().clearPermissions().clearDriveItem().build()));
        if (security) {
            entity.setAccess(access(connectionId, owner));
        }
    }

    /**
     * A drive item as its entity carries it: without its ACL owner, which is
     * in {@code Entity.access}, and without what differs between two reads
     * of one state of the item. Those are the short-lived download URL, the
     * mark of a delta that lists an item for its sharing, and what an item
     * read returns and a delta does not: the ids of the applications that
     * created and changed the item, and the name of its folder.
     */
    private static DriveItem payload(DriveItem item) {
        DriveItem.Builder payload = item.toBuilder().clearAclOwnerId().clearDownloadUrl().clearSharingChanged();
        if (item.getCreatedBy().hasApplication()) {
            payload.getCreatedByBuilder().getApplicationBuilder().clearId();
        }
        if (item.getLastModifiedBy().hasApplication()) {
            payload.getLastModifiedByBuilder().getApplicationBuilder().clearId();
        }
        if (item.hasParentReference()) {
            payload.getParentReferenceBuilder().clearName();
        }
        return payload.build();
    }

    /** A list item as its entity carries it: without its ACL owner, its drive item as {@link #payload} has it. */
    private static ListItem payload(ListItem item) {
        ListItem.Builder payload = item.toBuilder().clearAclOwnerId();
        if (item.hasDriveItem()) {
            payload.setDriveItem(payload(item.getDriveItem()));
        }
        return payload.build();
    }

    /** A drive item without what only the options of the request that read it add. */
    private static DriveItem unexpanded(DriveItem payload) {
        return payload.toBuilder().clearListColumns().clearContentType().clearListItemId().clearPermissions()
                .clearRetentionLabel().clearPublication().build();
    }

    private static void user(Entity.Builder entity, GraphUser user) {
        common(entity, user, "", user.getDisplayName(), "", null);
    }

    private static void permission(Entity.Builder entity, String connectionId, Permission permission) {
        PermissionTarget target = permission.getTarget();
        switch (target.getTargetCase()) {
            case DRIVE_ITEM -> {
                entity.setScope(ref(connectionId, MicrosoftKinds.DRIVE, target.getDriveItem().getDriveId()));
                entity.addParents(ref(connectionId, "drive_item",
                        driveItemId(target.getDriveItem().getDriveId(), target.getDriveItem().getItemId())));
            }
            case LIST_ITEM -> {
                ListItemRef item = target.getListItem();
                entity.setScope(ref(connectionId, MicrosoftKinds.LIST, listId(item.getSiteId(), item.getListId())));
                entity.addParents(ref(connectionId, "list_item",
                        listItemId(item.getSiteId(), item.getListId(), item.getItemId())));
            }
            case LIST -> {
                EntityRef list = ref(connectionId, MicrosoftKinds.LIST,
                        listId(target.getList().getSiteId(), target.getList().getListId()));
                entity.setScope(list).addParents(list);
            }
            default -> throw new IllegalStateException("permission " + permission.getId() + " has no target");
        }
        common(entity, permission, "", String.join(", ", permission.getRolesList()), "", null);
    }

    private static void siteGroup(Entity.Builder entity, String connectionId, SiteGroupMembers group) {
        underSite(entity, connectionId, group.getSiteId());
        common(entity, group, "", group.getGroup().getTitle(), "", null);
        entity.setAccess(EntityAccess.newBuilder().setCompleteness(group.getCompleteness()));
    }

    private static void groupMember(Entity.Builder entity, String connectionId, GraphGroupMember member) {
        require(member.getGroupId(), entity, "group");
        EntityRef group = ref(connectionId, DirectoryPass.GROUP, member.getGroupId());
        entity.setScope(group).addParents(group);
        DirectoryMember who = member.getMember();
        common(entity, member, "", switch (who.getMemberCase()) {
            case USER -> who.getUser().getDisplayName();
            case GROUP -> who.getGroup().getDisplayName();
            case OTHER, MEMBER_NOT_SET -> who.getOther().getDisplayName();
        }, "", null);
    }

    private static void siteAdmins(Entity.Builder entity, String connectionId, SiteAdmins admins) {
        underSite(entity, connectionId, admins.getSiteId());
        common(entity, admins, "", "Site collection administrators", "", null);
        entity.setAccess(EntityAccess.newBuilder().setCompleteness(admins.getCompleteness()));
    }

    private static void siteAcl(Entity.Builder entity, String connectionId, SiteAcl acl) {
        SiteSecurable securable = acl.getSecurable();
        switch (securable.getSecurableCase()) {
            case SITE_ID -> underSite(entity, connectionId, securable.getSiteId());
            case LIST -> {
                entity.setScope(ref(connectionId, MicrosoftKinds.SITE, securable.getList().getSiteId()));
                entity.addParents(ref(connectionId, MicrosoftKinds.LIST,
                        listId(securable.getList().getSiteId(), securable.getList().getListId())));
            }
            case LIST_ITEM -> {
                entity.setScope(ref(connectionId, MicrosoftKinds.SITE, securable.getListItem().getSiteId()));
                ListItemRef item = securable.getListItem();
                entity.addParents(ref(connectionId, "list_item",
                        listItemId(item.getSiteId(), item.getListId(), item.getItemId())));
            }
            default -> throw new IllegalStateException("site_acl " + entity.getRef().getNativeId()
                    + " has no securable");
        }
        common(entity, acl, "", entity.getRef().getNativeId(), "", null);
        entity.setAccess(EntityAccess.newBuilder().setCompleteness(acl.getCompleteness()));
    }

    private static void underSite(Entity.Builder entity, String connectionId, String siteId) {
        require(siteId, entity, "site");
        EntityRef site = ref(connectionId, MicrosoftKinds.SITE, siteId);
        entity.setScope(site).addParents(site);
    }

    private static void require(String id, Entity.Builder entity, String container) {
        if (id.isBlank()) {
            throw new IllegalStateException(entity.getRef().getKind() + " " + entity.getRef().getNativeId()
                    + " was read under no " + container);
        }
    }

    private static void common(Entity.Builder entity, Message payload, String etag, String title, String webUrl,
            Timestamp modified) {
        entity.setRevisionId(MicrosoftRevisions.of(etag, payload)).setTitle(title).setSourceUri(webUrl)
                .setPayload(Any.pack(payload));
        if (modified != null) {
            entity.setModifiedAt(modified);
        }
    }

    /** The access of an entity whose ACL owner is {@code owner}; UNAVAILABLE when the pass found none. */
    private static EntityAccess access(String connectionId, String owner) {
        if (owner.isBlank()) {
            return EntityAccess.newBuilder().setCompleteness(AclCompleteness.ACL_COMPLETENESS_UNAVAILABLE).build();
        }
        return EntityAccess.newBuilder()
                .addControls(ref(connectionId, "site_acl", owner))
                .setCompleteness(AclCompleteness.ACL_COMPLETENESS_COMPLETE)
                .build();
    }

    private static Timestamp timestamp(Instant instant) {
        return Timestamp.newBuilder().setSeconds(instant.getEpochSecond()).setNanos(instant.getNano()).build();
    }
}
