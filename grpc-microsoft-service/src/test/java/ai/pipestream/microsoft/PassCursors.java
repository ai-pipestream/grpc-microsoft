package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.ExtractEvent;
import ai.pipestream.integration.v1.ScopeCompleted;
import ai.pipestream.integration.v1.ScopeCursor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The cursors a pass leaves for the next one, as the core stores them. */
final class PassCursors {

    private PassCursors() {
    }

    /**
     * The cursors of the markers sent so far; those of the end of the pass, once it is sent, replace them.
     *
     * @param events the events of a pass, in order
     * @return one cursor for each scope that has one
     */
    static List<ScopeCursor> of(List<ExtractEvent> events) {
        Map<EntityRef, ScopeCursor> cursors = new LinkedHashMap<>();
        for (ExtractEvent event : events) {
            ScopeCompleted marker = event.getScopeCompleted();
            if (!marker.getCursor().isEmpty()) {
                ScopeCursor.Builder cursor = ScopeCursor.newBuilder().setCursor(marker.getCursor());
                cursors.put(marker.getScope(), (marker.hasScope() ? cursor.setScope(marker.getScope()) : cursor)
                        .build());
            }
            event.getPassCompleted().getCursorsList().forEach(cursor -> cursors.put(cursor.getScope(), cursor));
        }
        return List.copyOf(cursors.values());
    }
}
