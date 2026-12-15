package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.ConnectionContext;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.microsoft.v1.Drive;
import ai.pipestream.microsoft.v1.SharePointList;
import ai.pipestream.microsoft.v1.Site;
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
     * @param nativeId the Graph id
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
     * A site, which has no scope or parent.
     *
     * @param connection the connection it was read through
     * @param site the site
     * @param observed when it was read
     * @return the envelope
     */
    static Entity site(ConnectionContext connection, Site site, Instant observed) {
        return envelope(connection, MicrosoftKinds.SITE, site.getId(), site, site.getEtag(),
                site.getDisplayName().isBlank() ? site.getName() : site.getDisplayName(), site.getWebUrl(),
                site.hasLastModifiedAt() ? site.getLastModifiedAt() : null, observed).build();
    }

    /**
     * A drive, scoped to and under its site.
     *
     * @param connection the connection it was read through
     * @param drive the drive; its {@code site_id} names the site
     * @param observed when it was read
     * @return the envelope
     */
    static Entity drive(ConnectionContext connection, Drive drive, Instant observed) {
        return underSite(connection, drive.getSiteId(), envelope(connection, MicrosoftKinds.DRIVE, drive.getId(),
                drive, drive.getEtag(), drive.getName(), drive.getWebUrl(),
                drive.hasLastModifiedAt() ? drive.getLastModifiedAt() : null, observed));
    }

    /**
     * A list, scoped to and under its site.
     *
     * @param connection the connection it was read through
     * @param list the list; its {@code site_id} names the site
     * @param observed when it was read
     * @return the envelope
     */
    static Entity list(ConnectionContext connection, SharePointList list, Instant observed) {
        return underSite(connection, list.getSiteId(), envelope(connection, MicrosoftKinds.LIST, list.getId(),
                list, list.getEtag(), list.getDisplayName().isBlank() ? list.getName() : list.getDisplayName(),
                list.getWebUrl(), list.hasLastModifiedAt() ? list.getLastModifiedAt() : null, observed));
    }

    private static Entity underSite(ConnectionContext connection, String siteId, Entity.Builder entity) {
        if (siteId.isBlank()) {
            throw new IllegalStateException(entity.getRef().getKind() + " " + entity.getRef().getNativeId()
                    + " was read under no site");
        }
        EntityRef site = ref(connection.getConnectionId(), MicrosoftKinds.SITE, siteId);
        return entity.setScope(site).addParents(site).build();
    }

    private static Entity.Builder envelope(ConnectionContext connection, String kind, String id, Message payload,
            String etag, String title, String webUrl, Timestamp modified, Instant observed) {
        Entity.Builder entity = Entity.newBuilder()
                .setRef(ref(connection.getConnectionId(), kind, id))
                .setRevisionId(etag)
                .setTitle(title)
                .setSourceUri(webUrl)
                .setPayload(Any.pack(payload))
                .setObservedAt(Timestamp.newBuilder().setSeconds(observed.getEpochSecond())
                        .setNanos(observed.getNano()));
        if (modified != null) {
            entity.setModifiedAt(modified);
        }
        return entity;
    }
}
