package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ItemReaders;
import ai.pipestream.microsoft.v1.SiteAcl;
import ai.pipestream.microsoft.v1.SiteAdmins;
import ai.pipestream.microsoft.v1.SiteGroupMembers;
import ai.pipestream.microsoft.v1.SitePrincipalType;
import ai.pipestream.microsoft.v1.SiteRoleAssignment;
import com.google.protobuf.ByteString;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which items of a drive or list may have other readers than at its last
 * sweep: compares digests of the role assignments that apply and let someone
 * read, the members of the SharePoint groups they name and the site
 * collection administrators.
 */
final class FollowedAccess {

    /** SharePoint's ViewListItems and OpenItems in the low half of a permission mask. */
    private static final int READ = 0x1 | 0x20;

    /** The groups and administrators of a site, digested once for all its drives and lists. */
    static final class SiteReaders {
        private final Map<Integer, ByteString> groups = new HashMap<>();
        private final ByteString admins;
        private final SiteAcl site;

        /**
         * Digests what the role assignments of a site refer to.
         *
         * @param groups the site's SharePoint groups with their members
         * @param admins its site collection administrators
         * @param site its own role assignments
         */
        SiteReaders(List<SiteGroupMembers> groups, SiteAdmins admins, SiteAcl site) {
            groups.forEach(group -> this.groups.put(group.getGroup().getId(), Digests.sha256(group)));
            this.admins = Digests.sha256(admins);
            this.site = site;
        }

        /**
         * Whether an assignment lets its principal read. Limited Access does not: SharePoint gives it on a
         * library and its site to everyone a single file of it is shared with.
         */
        private static boolean reads(SiteRoleAssignment assignment) {
            return assignment.getRolesList().stream()
                    .anyMatch(role -> (role.getBasePermissionsLow() & READ) == READ);
        }

        /** The digest of who reads under one set of role assignments. */
        private long digest(SiteAcl acl) {
            ByteString readers = ByteString.copyFrom(MicrosoftEntityIds.siteAcl(acl.getSecurable()),
                            StandardCharsets.UTF_8)
                    .concat(Digests.sha256(acl.toBuilder().clearAssignments().build())).concat(admins);
            for (SiteRoleAssignment assignment : acl.getAssignmentsList().stream().filter(SiteReaders::reads)
                    .sorted(Comparator.comparingInt(SiteRoleAssignment::getPrincipalId)).toList()) {
                readers = readers.concat(Digests.sha256(assignment));
                if (assignment.getMember().getPrincipalType()
                        == SitePrincipalType.SITE_PRINCIPAL_TYPE_SHAREPOINT_GROUP) {
                    readers = readers.concat(groups.getOrDefault(assignment.getMember().getId(), ByteString.EMPTY));
                }
            }
            return ByteBuffer.wrap(Digests.sha256(readers.toByteArray())).getLong();
        }
    }

    private final ItemReaders before;
    private final ItemReaders now;
    private final Set<String> items = new LinkedHashSet<>();

    /**
     * Compares a drive or list with its last sweep.
     *
     * @param site what the role assignments refer to
     * @param list the security of the drive's library or of the list
     * @param before who could read at the last sweep; null when that is not known
     */
    FollowedAccess(SiteReaders site, SiteSecurityReader.ListSecurity list, ItemReaders before) {
        this.before = before;
        ItemReaders.Builder readers = ItemReaders.newBuilder();
        Map<String, Long> own = new HashMap<>();
        long inherited = site.digest(site.site);
        for (SiteAcl acl : list.acls()) {
            long digest = site.digest(acl);
            if (acl.getSecurable().hasListItem()) {
                own.put(MicrosoftEntityIds.siteAcl(acl.getSecurable()), digest);
            } else {
                inherited = digest;
            }
        }
        own.values().stream().sorted().forEach(readers::addOwn);
        now = readers.setInherited(inherited).build();
        if (before != null) {
            Set<Long> known = new HashSet<>(before.getOwnList());
            list.itemOwners().forEach((item, owner) -> {
                if (!known.contains(own.get(owner))) {
                    items.add(item);
                }
            });
        }
    }

    /**
     * Whether every item may have other readers.
     *
     * @param logRead whether the site's change log was read, which names the items that lost their own
     *        role assignments
     * @return true when what applies to most items changed, when an item may have lost its own and
     *         nothing says which, and when it is not known who could read before
     */
    boolean wholeList(boolean logRead) {
        return before == null || before.getInherited() != now.getInherited()
                || !logRead && !new HashSet<>(now.getOwnList()).containsAll(before.getOwnList());
    }

    /** Ids of the list items whose own role assignments, or those of the folder they take them from, have other readers. */
    Set<String> items() {
        return items;
    }

    /**
     * What the next sweep compares with.
     *
     * @param settled whether this sweep handed over every item
     * @return who can read now, or who could before when it did not; null when that is not known
     */
    ItemReaders next(boolean settled) {
        return settled ? now : before;
    }
}
