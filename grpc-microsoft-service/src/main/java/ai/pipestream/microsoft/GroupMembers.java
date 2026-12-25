package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeOperation;
import ai.pipestream.microsoft.v1.DirectoryMember;
import ai.pipestream.microsoft.v1.DirectoryObject;
import ai.pipestream.microsoft.v1.GraphGroup;
import ai.pipestream.microsoft.v1.GraphGroupMember;
import ai.pipestream.microsoft.v1.MicrosoftEntity;
import tools.jackson.databind.JsonNode;
import com.google.protobuf.Timestamp;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The direct members of the Entra groups, one {@code group_member} each. The
 * members of a group the delta names are listed in full, page by page. A
 * member the delta marks as removed is sent as a delete and is not sent
 * again from a list that still holds it; a user or group the delta names as a
 * member must be in the list, which holds a new member only after some time.
 */
final class GroupMembers implements DirectorySweep.Objects {

    /** The types of member Graph's list of a group's members is known to hold. */
    private static final Set<String> LISTED = Set.of("#microsoft.graph.user", "#microsoft.graph.group");

    private final GraphPager pager;
    private final DirectoryPass pass;
    private final MicrosoftMapper mapper = new MicrosoftMapper();
    /** The members a list of a group, by its id, did not hold yet; the others were sent. */
    private final Map<String, Set<String>> late = new ConcurrentHashMap<>();
    private boolean resynced;

    /**
     * Prepares the read of one pass.
     *
     * @param pager lists the members
     * @param pass sends what is read
     */
    GroupMembers(GraphPager pager, DirectoryPass pass) {
        this.pager = pager;
        this.pass = pass;
    }

    /**
     * Candidate URLs of the first page of a group's direct members.
     *
     * @param groupId the group
     * @return with Graph's largest page size, then with its default
     */
    static List<String> members(String groupId) {
        String route = DirectoryWriter.group(groupId) + "/members";
        return List.of(route + "?$top=999", route);
    }

    @Override
    public String collection() {
        return "groups";
    }

    @Override
    public String select() {
        return "members";
    }

    @Override
    public void expired() {
        pass.expired(DirectoryPass.GROUP_MEMBER);
        resynced = true;
    }

    /** A group that is gone has no members. */
    @Override
    public void removed(String groupId, boolean full) {
        pass.members(groupId, resynced, pass.now());
    }

    @Override
    public boolean named(String groupId, JsonNode record, boolean full) {
        for (JsonNode member : record.path("members@delta")) {
            if (member.has("@removed")) {
                DirectoryMember gone = DirectoryMember.newBuilder().setOther(DirectoryObject.newBuilder()
                        .setId(member.path("id").asString(""))).build();
                pass.send(record(groupId, gone), ChangeOperation.CHANGE_OPERATION_DELETE, full);
            }
        }
        return false;
    }

    @Override
    public Runnable read(String groupId, List<JsonNode> records, boolean full)
            throws IOException, InterruptedException {
        Timestamp started = pass.now();
        Set<String> missing = new HashSet<>();
        Set<String> gone = new HashSet<>();
        for (JsonNode record : records) {
            for (JsonNode member : record.path("members@delta")) {
                String id = member.path("id").asString("");
                boolean removed = member.has("@removed");
                (removed ? missing : gone).remove(id);
                if (removed) {
                    gone.add(id);
                } else if (LISTED.contains(member.path("@odata.type").asString(""))) {
                    missing.add(id);
                }
            }
        }
        Set<String> awaited = late.get(groupId);
        pager.forEach(members(groupId), Map.of(), node -> {
            String id = node.path("id").asString("");
            missing.remove(id);
            if (!gone.contains(id) && (awaited == null || awaited.contains(id))) {
                pass.send(record(groupId, mapper.toMember(node)), ChangeOperation.CHANGE_OPERATION_UPSERT, full);
            }
            return true;
        });
        if (!missing.isEmpty()) {
            late.put(groupId, missing);
            throw new DirectorySweep.NotServedYetException("Graph's list of the members of group " + groupId
                    + " leaves out " + missing.size() + " that its delta names, " + missing.iterator().next()
                    + " among them");
        }
        return () -> pass.members(groupId, resynced, started);
    }

    @Override
    public void unread(String groupId, Exception cause) {
        pass.failed("the members of group", MicrosoftEntity.newBuilder().setEntityId(groupId)
                .setGroup(GraphGroup.newBuilder().setId(groupId)).build(), cause);
    }

    /**
     * The record of one member.
     *
     * @param groupId the group
     * @param member the member
     * @return the record
     */
    static MicrosoftEntity record(String groupId, DirectoryMember member) {
        return MicrosoftEntity.newBuilder().setEntityId(MicrosoftEntityIds.groupMember(groupId, id(member)))
                .setGroupMember(GraphGroupMember.newBuilder().setGroupId(groupId).setMember(member)).build();
    }

    private static String id(DirectoryMember member) {
        return switch (member.getMemberCase()) {
            case USER -> member.getUser().getId();
            case GROUP -> member.getGroup().getId();
            case OTHER, MEMBER_NOT_SET -> member.getOther().getId();
        };
    }
}
