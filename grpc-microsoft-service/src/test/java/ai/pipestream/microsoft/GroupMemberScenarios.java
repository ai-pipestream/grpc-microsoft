package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DeltaResync;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * How Graph answers the reads a directory pass makes of a group's members,
 * recorded for one group of the run: its member list with one member on each
 * page, and the delta that names its members. Each read is repeated until
 * Graph shows what the run wrote.
 */
final class GroupMemberScenarios {

    private static final int READS = 60;

    private final GraphClient client;
    private final Duration between;
    private String deltaLink = "";

    /**
     * Creates the scenarios of one run.
     *
     * @param client sends the requests
     * @param between the wait between two reads
     */
    GroupMemberScenarios(GraphClient client, Duration between) {
        this.client = client;
        this.between = between;
    }

    /** What one read of Graph showed. */
    private record Seen(Set<String> ids, int pages) {
    }

    /** Reads Graph once. */
    @FunctionalInterface
    private interface Read {
        Seen once() throws IOException, InterruptedException;
    }

    /**
     * Lists the members of a group with one member on each page.
     *
     * @param groupId the group
     * @param members its members
     * @return what was read
     */
    String pages(String groupId, Set<String> members) throws IOException, InterruptedException {
        Seen seen = until(members, () -> {
            Set<String> ids = new TreeSet<>();
            int pages = 0;
            for (String next = DirectoryWriter.group(groupId) + "/members?$top=1"; !next.isEmpty(); pages++) {
                JsonNode page = client.get(next);
                page.path("value").forEach(member -> ids.add(member.path("id").asText()));
                next = page.path("@odata.nextLink").asText("");
            }
            return new Seen(ids, pages);
        });
        if (seen.pages() < members.size()) {
            throw new AssertionError(members.size() + " members came on " + seen.pages() + " page(s)");
        }
        return seen.ids().size() + " members on " + seen.pages() + " pages";
    }

    /**
     * Enumerates the delta of a group with its members.
     *
     * @param groupId the group
     * @param members its members
     * @return what was read
     */
    String delta(String groupId, Set<String> members) throws IOException, InterruptedException {
        Seen seen = until(members, () -> {
            deltaLink = "";
            return changes(groupId, false);
        });
        return "the delta names " + seen.ids().size() + " members on " + seen.pages() + " page(s)";
    }

    /**
     * Follows the delta of {@link #delta} until it marks a member as removed.
     *
     * @param groupId the group
     * @param member the member
     * @return what was read
     */
    String removed(String groupId, String member) throws IOException, InterruptedException {
        Seen seen = until(Set.of(member), () -> changes(groupId, true));
        return "the delta marks the member as removed on " + seen.pages() + " page(s)";
    }

    /** One round of the delta: the members it names, or the ones it marks as removed. */
    private Seen changes(String groupId, boolean removed) throws IOException, InterruptedException {
        Set<String> ids = new TreeSet<>();
        int[] pages = new int[1];
        deltaLink = new GraphPager(client).delta(
                List.of("/groups/delta?$select=members&$filter=id%20eq%20'" + groupId + "'"), deltaLink, Map.of(),
                new GraphPager.DeltaVisitor() {
                    @Override
                    public void resync(DeltaResync resync) {
                        throw new AssertionError("the fresh link was refused: " + resync.getMessage());
                    }

                    @Override
                    public void item(JsonNode group) {
                        for (JsonNode member : group.path("members@delta")) {
                            if (member.has("@removed") == removed) {
                                ids.add(member.path("id").asText());
                            }
                        }
                    }

                    @Override
                    public void page(List<JsonNode> groups) {
                        pages[0]++;
                        groups.forEach(this::item);
                    }
                }).deltaLink();
        return new Seen(ids, pages[0]);
    }

    private Seen until(Set<String> expected, Read read) throws IOException, InterruptedException {
        for (int reads = 1; reads <= READS; reads++) {
            Seen seen = read.once();
            if (seen.ids().containsAll(expected)) {
                return seen;
            }
            Thread.sleep(between);
        }
        throw new AssertionError("not shown after " + READS + " reads");
    }
}
