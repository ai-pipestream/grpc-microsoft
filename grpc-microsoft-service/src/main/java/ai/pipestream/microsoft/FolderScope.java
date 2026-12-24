package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.DriveItem;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Restricts a whole-drive delta feed to one folder subtree. Delta records carry
 * no parent path, so membership is decided by walking parent ids (each unknown
 * ancestor costs one {@code GET ?$select=id,parentReference}, cached). Several
 * threads may ask at once; they are answered one after the other.
 */
final class FolderScope {
    private final ReentrantLock lock = new ReentrantLock();
    private final GraphPager pager;
    private final String driveId;
    private final String folderId;
    private final Map<String, Boolean> inside = new HashMap<>();

    private FolderScope(GraphPager pager, String driveId, String folderId) {
        this.pager = pager;
        this.driveId = driveId;
        this.folderId = folderId;
        if (folderId != null) {
            inside.put(folderId, Boolean.TRUE);
        }
    }

    /** The drive holds no folder at the path a pass is restricted to. */
    static final class MissingFolderException extends GraphClient.GraphApiException {

        private static final long serialVersionUID = 1L;

        MissingFolderException(String folderPath) {
            super(404, "itemNotFound", "the drive has no folder " + folderPath);
        }
    }

    /**
     * The scope of a folder of a drive.
     *
     * @param folderPath the folder's path; blank or {@code "/"} for the whole drive
     * @throws MissingFolderException when the drive has no folder there
     */
    static FolderScope of(GraphPager pager, String driveId, String folderPath)
            throws IOException, InterruptedException {
        if (GraphPaths.encodePath(folderPath).isEmpty()) {
            return new FolderScope(pager, driveId, null);
        }
        JsonNode item;
        try {
            item = pager.get(List.of(GraphPaths.itemByPath(driveId, folderPath)
                    + "?$select=id,file"), Map.of());
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                throw new MissingFolderException(folderPath);
            }
            throw e;
        }
        if (item.has("file")) {
            throw new MissingFolderException(folderPath);
        }
        return new FolderScope(pager, driveId, item.path("id").asText());
    }

    boolean contains(DriveItem item) throws IOException, InterruptedException {
        if (folderId == null) {
            return true;
        }
        if (item.getId().equals(folderId)) {
            return false;
        }
        lock.lockInterruptibly();
        try {
            boolean in = ancestorInside(item.getParentId());
            if (item.hasFolder()) {
                inside.put(item.getId(), in);
            }
            return in;
        } finally {
            lock.unlock();
        }
    }

    boolean containsDeleted(DriveItem item) throws IOException, InterruptedException {
        if (folderId == null) {
            return true;
        }
        if (item.getParentId().isEmpty()) {
            return true;
        }
        lock.lockInterruptibly();
        try {
            return ancestorInside(item.getParentId());
        } catch (GraphClient.GraphApiException e) {
            if (e.status() == 404) {
                return true;
            }
            throw e;
        } finally {
            lock.unlock();
        }
    }

    private boolean ancestorInside(String parentId) throws IOException, InterruptedException {
        List<String> chain = new ArrayList<>();
        String current = parentId;
        Boolean verdict = null;
        while (current != null && !current.isEmpty()) {
            Boolean known = inside.get(current);
            if (known != null) {
                verdict = known;
                break;
            }
            chain.add(current);
            JsonNode node = pager.get(List.of(GraphPaths.item(driveId, current)
                    + "?$select=id,parentReference"), Map.of());
            current = node.path("parentReference").path("id").asText("");
        }
        boolean result = verdict != null && verdict;
        for (String id : chain) {
            inside.put(id, result);
        }
        return result;
    }
}
