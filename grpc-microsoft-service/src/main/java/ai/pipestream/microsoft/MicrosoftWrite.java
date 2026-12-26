package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.DeleteMode;
import ai.pipestream.integration.v1.Entity;
import ai.pipestream.integration.v1.EntityRef;
import ai.pipestream.integration.v1.FieldFitPolicy;
import ai.pipestream.integration.v1.FitPolicy;
import ai.pipestream.integration.v1.WriteHeader;
import ai.pipestream.integration.v1.WriteOperation;
import ai.pipestream.integration.v1.WriteReceipt;
import ai.pipestream.microsoft.v1.CreateFolderRequest;
import ai.pipestream.microsoft.v1.CreateListItemRequest;
import ai.pipestream.microsoft.v1.CreateListItemResponse;
import ai.pipestream.microsoft.v1.DeleteDriveItemRequest;
import ai.pipestream.microsoft.v1.DeleteListItemRequest;
import ai.pipestream.microsoft.v1.DriveItemCreate;
import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.DriveItemUpdate;
import ai.pipestream.microsoft.v1.FieldValue;
import ai.pipestream.microsoft.v1.FieldWriteState;
import ai.pipestream.microsoft.v1.ListItemCreate;
import ai.pipestream.microsoft.v1.ListItemPatch;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListItemTarget;
import ai.pipestream.microsoft.v1.ListItemUpdate;
import ai.pipestream.microsoft.v1.ListRef;
import ai.pipestream.microsoft.v1.UpdateDriveItemRequest;
import ai.pipestream.microsoft.v1.UpdateListItemFieldsRequest;
import ai.pipestream.server.WriteRefused;
import ai.pipestream.server.WriteTarget;
import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Timestamp;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One write of {@code ConnectorService.Write} for one connection: drive
 * items (files with their bytes, folders, their library columns) and list
 * items, created, changed or deleted through Graph. The receipt names the
 * entity as Fetch then reads it.
 */
final class MicrosoftWrite implements WriteTarget {

    /**
     * The patch types of a written kind.
     *
     * @param create the create type
     * @param update the write type
     * @param content whether a write of the kind carries bytes
     */
    record Written(Message create, Message update, boolean content) {
    }

    /** The kinds Write creates, changes or deletes. */
    static final Map<String, Written> WRITTEN = Map.of(
            "drive_item", new Written(DriveItemCreate.getDefaultInstance(), DriveItemUpdate.getDefaultInstance(),
                    true),
            "list_item", new Written(ListItemCreate.getDefaultInstance(), ListItemUpdate.getDefaultInstance(),
                    false));

    /** The kinds an entity of each written kind is created under. */
    private static final Map<String, Set<String>> CREATED_UNDER = Map.of(
            "drive_item", Set.of(MicrosoftKinds.DRIVE, "drive_item"),
            "list_item", Set.of(MicrosoftKinds.LIST));

    private final String connectionId;
    private final MicrosoftSessions.Session session;
    private final MicrosoftFetch fetch;
    private final WritePlans plans;
    private final ContentUpload upload;
    private final InstantSource clock;

    /**
     * Creates the writer of one connection.
     *
     * @param connectionId the catalog connection the writes name
     * @param session the connection's Graph session
     * @param fetch the connection's reader, which bounds what it covers and reads entities back
     * @param plans the Graph requests of each write
     * @param upload the sender of file bytes
     * @param clock the time source of {@code written_at}
     */
    MicrosoftWrite(String connectionId, MicrosoftSessions.Session session, MicrosoftFetch fetch, WritePlans plans,
            ContentUpload upload, InstantSource clock) {
        this.connectionId = connectionId;
        this.session = session;
        this.fetch = fetch;
        this.plans = plans;
        this.upload = upload;
        this.clock = clock;
    }

    /**
     * No limit of the connector's own: Graph refuses a file above its own.
     *
     * @return 0
     */
    @Override
    public long maxContentBytes() {
        return 0;
    }

    /**
     * Runs one write.
     *
     * @param header the write
     * @param createdParent the entity an earlier write of the stream created
     *        and this CREATE goes under; null when the header names the parent
     * @param content the bytes of the write; null when it carries none
     * @return the receipt
     * @throws IOException when Graph refuses or cannot be reached
     * @throws InterruptedException when the calling thread is interrupted
     * @throws WriteRefused when the write cannot be made as asked
     */
    @Override
    public WriteReceipt run(WriteHeader header, EntityRef createdParent, InputStream content)
            throws IOException, InterruptedException {
        if (header.hasSourceOfRecord()) {
            throw unsupported("this connector writes no source-of-record marker; leave source_of_record unset");
        }
        return switch (header.getOperation()) {
            case WRITE_OPERATION_CREATE -> create(header, createdParent, content);
            case WRITE_OPERATION_DELETE -> delete(header, content);
            case WRITE_OPERATION_UNSPECIFIED, WRITE_OPERATION_UPDATE -> update(header, content);
            case UNRECOGNIZED -> throw invalid("operation is a value this connector does not know");
        };
    }

    /**
     * The status of a failed write.
     *
     * @param failure what {@link #run} threw
     * @param operation the operation of the write
     * @return the status of the write's response, with the contract's reason where it names one
     */
    static com.google.rpc.Status status(Throwable failure, WriteOperation operation) {
        if (failure instanceof WriteRefused refused) {
            return refused.status();
        }
        if (failure instanceof GraphClient.GraphApiException graph) {
            String message = String.valueOf(graph.getMessage());
            switch (graph.status()) {
                case 400:
                    return refusal(Status.Code.INVALID_ARGUMENT, ConnectorErrors.WRITE_INVALID_PATCH, message);
                case 404:
                    return refusal(Status.Code.NOT_FOUND, ConnectorErrors.WRITE_TARGET_MISSING, message);
                case 412:
                    return refusal(Status.Code.FAILED_PRECONDITION, ConnectorErrors.WRITE_CONFLICT, message);
                case 409:
                    if (operation != WriteOperation.WRITE_OPERATION_CREATE) {
                        return refusal(Status.Code.FAILED_PRECONDITION, ConnectorErrors.WRITE_CONFLICT, message);
                    }
                    break;
                default:
                    break;
            }
        }
        if (failure instanceof IllegalArgumentException rejected) {
            // The checks of WritePlans and ListFieldWriter on the values of a patch.
            return refusal(Status.Code.INVALID_ARGUMENT, ConnectorErrors.WRITE_INVALID_PATCH,
                    String.valueOf(rejected.getMessage()));
        }
        return StatusProto.fromThrowable(ConnectorErrors.of(failure));
    }

    // ======================================================================
    // CREATE
    // ======================================================================

    private WriteReceipt create(WriteHeader header, EntityRef createdParent, InputStream content)
            throws IOException, InterruptedException {
        if (header.hasTarget()) {
            throw invalid("target must be unset on a CREATE; parent names where the entity goes");
        }
        if (!header.getExpectedRevisionId().isEmpty()) {
            throw invalid("expected_revision_id has no meaning on a CREATE");
        }
        if (!header.hasPatch()) {
            throw invalidPatch("a CREATE needs a patch");
        }
        String kind = createdKind(header.getPatch());
        EntityRef parent = createdParent != null ? createdParent : header.hasParent() ? header.getParent() : null;
        if (parent == null) {
            throw invalid("a CREATE needs parent or parent_write_id");
        }
        checkRef(parent, "parent");
        if (!CREATED_UNDER.get(kind).contains(parent.getKind())) {
            throw invalid("kind " + kind + " is not created under kind " + parent.getKind() + "; it goes under one of "
                    + CREATED_UNDER.get(kind).stream().sorted().toList());
        }
        return kind.equals("drive_item") ? createDriveItem(header, parent, content)
                : createListItem(header, parent, content);
    }

    private WriteReceipt createDriveItem(WriteHeader header, EntityRef parent, InputStream content)
            throws IOException, InterruptedException {
        DriveItemCreate patch = unpack(header.getPatch(), DriveItemCreate.class);
        if (patch.getFolder() && content != null) {
            throw unsupported("a folder takes no content");
        }
        if (!patch.getFolder() && content == null) {
            throw invalid("a CREATE of a file needs content");
        }
        String driveId;
        String parentItemId;
        if (parent.getKind().equals(MicrosoftKinds.DRIVE)) {
            driveId = MicrosoftFetch.parts(parent.getNativeId(), 1, MicrosoftKinds.DRIVE).get(0);
            parentItemId = "";
        } else {
            List<String> ids = MicrosoftFetch.parts(parent.getNativeId(), 2, "drive_item");
            driveId = ids.get(0);
            parentItemId = ids.get(1);
        }
        fetch.requireDrive(driveId);
        String conflict = WritePlans.conflict(patch.getConflictBehavior());
        String route = GraphPaths.childByName(driveId, parentItemId, "", patch.getName());
        ListFieldWriter.Patch fields = columns(patch.getFieldsList(), driveId);
        WriteReceipt.Builder receipt = receipt(header);
        String what = (patch.getFolder() ? "folder " : "file ") + patch.getName();
        if (header.getDryRun()) {
            read(parent, "parent");
            return receipt.setContentBytes(drain(content))
                    .setReceipt("dry run: would create the " + what + " under " + label(parent)).build();
        }
        String itemId;
        if (patch.getFolder()) {
            CreateFolderRequest.Builder request = CreateFolderRequest.newBuilder().setDriveId(driveId)
                    .setName(patch.getName()).setConflictBehavior(patch.getConflictBehavior());
            if (!parentItemId.isEmpty()) {
                request.setParentId(parentItemId);
            }
            itemId = plans.createFolder(request.build()).run(session.graph()).getItem().getId();
        } else {
            ContentUpload.Stored stored = upload.send(route, patch.getName(), conflict, "",
                    header.getContent().getMediaType(), header.getContent().getSizeBytes(), content);
            itemId = stored.item().path("id").asString("");
            receipt.setContentBytes(stored.bytes());
        }
        if (fields != null) {
            writeColumns(driveId, itemId, fields);
        }
        EntityRef created = ref("drive_item", MicrosoftEntities.driveItemId(driveId, itemId));
        return written(receipt, created, "created the " + what + " under " + label(parent));
    }

    private WriteReceipt createListItem(WriteHeader header, EntityRef parent, InputStream content)
            throws IOException, InterruptedException {
        if (content != null) {
            throw unsupported("kind list_item takes no content");
        }
        ListItemCreate patch = unpack(header.getPatch(), ListItemCreate.class);
        List<String> ids = MicrosoftFetch.parts(parent.getNativeId(), 2, MicrosoftKinds.LIST);
        fetch.allowSite(ids.get(0));
        WritePlans.Plan<CreateListItemResponse> plan = plans.createListItem(session, CreateListItemRequest.newBuilder()
                .setList(ListRef.newBuilder().setSiteId(ids.get(0)).setListId(ids.get(1)))
                .addAllFields(patch.getFieldsList()).setContentTypeId(patch.getContentTypeId()).build());
        WriteReceipt.Builder receipt = receipt(header);
        if (header.getDryRun()) {
            read(parent, "parent");
            return receipt.setReceipt("dry run: would create a list item in " + label(parent)).build();
        }
        String itemId = plan.run(session.graph()).getItem().getId();
        EntityRef created = ref("list_item", MicrosoftEntities.listItemId(ids.get(0), ids.get(1), itemId));
        return written(receipt, created, "created list item " + itemId + " in " + label(parent));
    }

    /** The kind a patch creates: the one whose create type it is. */
    private static String createdKind(Any patch) {
        for (Map.Entry<String, Written> entry : WRITTEN.entrySet()) {
            if (patch.is(entry.getValue().create().getClass())) {
                return entry.getKey();
            }
        }
        throw invalidPatch("patch type " + patch.getTypeUrl() + " creates no kind of this connector");
    }

    // ======================================================================
    // UPDATE
    // ======================================================================

    private WriteReceipt update(WriteHeader header, InputStream content) throws IOException, InterruptedException {
        EntityRef target = written(header, "an UPDATE");
        if (header.hasParent() || !header.getParentWriteId().isEmpty()) {
            throw invalid("parent and parent_write_id are for a CREATE; a move names new_parent_id in the patch");
        }
        Written written = WRITTEN.get(target.getKind());
        if (header.hasPatch() && !header.getPatch().is(written.update().getClass())) {
            throw invalidPatch("an UPDATE of a " + target.getKind() + " takes a "
                    + written.update().getDescriptorForType().getFullName() + ", not " + header.getPatch().getTypeUrl());
        }
        if (content != null && !written.content()) {
            throw unsupported("kind " + target.getKind() + " takes no content");
        }
        if (!header.hasPatch() && content == null) {
            throw invalidPatch("an UPDATE needs a patch or content");
        }
        return target.getKind().equals("drive_item") ? updateDriveItem(header, target, content)
                : updateListItem(header, target);
    }

    private WriteReceipt updateDriveItem(WriteHeader header, EntityRef target, InputStream content)
            throws IOException, InterruptedException {
        List<String> ids = MicrosoftFetch.parts(target.getNativeId(), 2, "drive_item");
        String driveId = ids.get(0);
        String itemId = ids.get(1);
        fetch.requireDrive(driveId);
        DriveItemUpdate patch = header.hasPatch() ? unpack(header.getPatch(), DriveItemUpdate.class)
                : DriveItemUpdate.getDefaultInstance();
        String expected = MicrosoftRevisions.etag(header.getExpectedRevisionId());
        boolean moves = patch.hasName() || !patch.getNewParentId().isEmpty() || patch.hasDescription()
                || patch.hasFileSystemInfo();
        // If-Match goes on the first request; a later one would see the revision the first one made.
        WritePlans.Plan<?> change = moves ? plans.updateDriveItem(session, UpdateDriveItemRequest.newBuilder()
                .setItem(DriveItemRef.newBuilder().setDriveId(driveId).setItemId(itemId))
                .setExpectedEtag(content == null ? expected : "")
                .setNewParentId(patch.getNewParentId())
                .setConflictBehavior(patch.getConflictBehavior())
                .mergeFrom(names(patch)).build()) : null;
        ListFieldWriter.Patch fields = columns(patch.getFieldsList(), driveId);
        if (!moves && content == null && fields == null) {
            throw invalidPatch("the patch changes nothing");
        }
        WriteReceipt.Builder receipt = receipt(header);
        if (header.getDryRun() || (!expected.isEmpty() && change == null && content == null)) {
            expect(header, read(target, "target"));
        }
        if (header.getDryRun()) {
            return receipt.setContentBytes(drain(content)).setReceipt("dry run: would update " + label(target))
                    .build();
        }
        if (content != null) {
            ContentUpload.Stored stored = upload.send(GraphPaths.item(driveId, itemId), "", "", expected,
                    header.getContent().getMediaType(), header.getContent().getSizeBytes(), content);
            receipt.setContentBytes(stored.bytes());
        }
        if (change != null) {
            change.run(session.graph());
        }
        if (fields != null) {
            writeColumns(driveId, itemId, fields);
        }
        return written(receipt, target, "updated " + label(target));
    }

    /** The name, description and times a drive item patch sets, as an update request. */
    private static UpdateDriveItemRequest names(DriveItemUpdate patch) {
        UpdateDriveItemRequest.Builder request = UpdateDriveItemRequest.newBuilder();
        if (patch.hasName()) {
            request.setName(patch.getName());
        }
        if (patch.hasDescription()) {
            request.setDescription(patch.getDescription());
        }
        if (patch.hasFileSystemInfo()) {
            request.setFileSystemInfo(patch.getFileSystemInfo());
        }
        return request.build();
    }

    private WriteReceipt updateListItem(WriteHeader header, EntityRef target) throws IOException, InterruptedException {
        List<String> ids = MicrosoftFetch.parts(target.getNativeId(), 3, "list_item");
        fetch.allowSite(ids.get(0));
        ListItemUpdate patch = unpack(header.getPatch(), ListItemUpdate.class);
        ListItemRef item = ListItemRef.newBuilder().setSiteId(ids.get(0)).setListId(ids.get(1))
                .setItemId(ids.get(2)).build();
        WritePlans.Plan<?> plan = plans.updateListItemFields(session, UpdateListItemFieldsRequest.newBuilder()
                .setPatch(ListItemPatch.newBuilder().setTarget(ListItemTarget.newBuilder().setListItem(item))
                        .addAllFields(patch.getFieldsList()))
                .setExpectedEtag(MicrosoftRevisions.etag(header.getExpectedRevisionId()))
                .setDryRun(header.getDryRun()).build());
        WriteReceipt.Builder receipt = receipt(header);
        if (header.getDryRun()) {
            expect(header, read(target, "target"));
            return receipt.setReceipt("dry run: would update " + label(target)).build();
        }
        plan.run(session.graph());
        return written(receipt, target, "updated " + label(target));
    }

    // ======================================================================
    // DELETE
    // ======================================================================

    private WriteReceipt delete(WriteHeader header, InputStream content) throws IOException, InterruptedException {
        EntityRef target = written(header, "a DELETE");
        if (header.hasPatch() || content != null) {
            throw invalid("a DELETE takes no patch and no content");
        }
        if (header.hasParent() || !header.getParentWriteId().isEmpty()) {
            throw invalid("parent and parent_write_id are for a CREATE");
        }
        if (header.getDeleteMode() == DeleteMode.UNRECOGNIZED) {
            throw invalid("delete_mode is a value this connector does not know");
        }
        boolean permanent = header.getDeleteMode() == DeleteMode.DELETE_MODE_PERMANENT;
        String expected = MicrosoftRevisions.etag(header.getExpectedRevisionId());
        WritePlans.Plan<?> plan;
        if (target.getKind().equals("drive_item")) {
            List<String> ids = MicrosoftFetch.parts(target.getNativeId(), 2, "drive_item");
            fetch.requireDrive(ids.get(0));
            plan = plans.deleteDriveItem(DeleteDriveItemRequest.newBuilder()
                    .setItem(DriveItemRef.newBuilder().setDriveId(ids.get(0)).setItemId(ids.get(1)))
                    .setExpectedEtag(expected).setPermanent(permanent).build());
        } else {
            if (permanent) {
                throw unsupported("a list_item is deleted with Graph's list item delete only; "
                        + "DELETE_MODE_PERMANENT is not supported for it");
            }
            List<String> ids = MicrosoftFetch.parts(target.getNativeId(), 3, "list_item");
            fetch.allowSite(ids.get(0));
            plan = plans.deleteListItem(DeleteListItemRequest.newBuilder()
                    .setItem(ListItemRef.newBuilder().setSiteId(ids.get(0)).setListId(ids.get(1))
                            .setItemId(ids.get(2)))
                    .setExpectedEtag(expected).build());
        }
        WriteReceipt.Builder receipt = receipt(header).setEntity(target);
        String how = permanent ? "permanently" : "to the recycle bin";
        if (header.getDryRun()) {
            expect(header, read(target, "target"));
            return receipt.setReceipt("dry run: would delete " + label(target) + " " + how).build();
        }
        plan.run(session.graph());
        return receipt.setWrittenAt(now()).setReceipt("deleted " + label(target) + " " + how).build();
    }

    // ======================================================================
    // Shared
    // ======================================================================

    /** The target of an UPDATE or a DELETE, checked: an entity of this connection of a written kind. */
    private EntityRef written(WriteHeader header, String what) {
        if (!header.hasTarget()) {
            throw invalid(what + " needs target");
        }
        EntityRef target = header.getTarget();
        checkRef(target, "target");
        if (!WRITTEN.containsKey(target.getKind())) {
            throw unsupported("kind " + target.getKind() + " is not written by this connector; it writes "
                    + WRITTEN.keySet().stream().sorted().toList());
        }
        return target;
    }

    /** The Graph form of the column values of a patch; null when it names none. */
    private ListFieldWriter.Patch columns(List<FieldValue> values, String driveId)
            throws IOException, InterruptedException {
        if (values.isEmpty()) {
            return null;
        }
        return ListFieldWriter.translate(values, plans.driveLookups(session, driveId),
                FieldWriteState.FIELD_WRITE_STATE_WRITTEN);
    }

    /** Sets library column values on a drive item. */
    private void writeColumns(String driveId, String itemId, ListFieldWriter.Patch fields)
            throws IOException, InterruptedException {
        String route = GraphPaths.item(driveId, itemId) + "/listItem";
        if (!fields.fields().isEmpty()) {
            session.graph().execute(new GraphClient.Call("PATCH", route + "/fields", Map.of(), fields.fields()));
        }
        if (!fields.links().isEmpty()) {
            plans.writeLinks(session, route, fields.links());
        }
    }

    /**
     * The receipt of an entity a custom action wrote: the entity as Fetch
     * reads it after the action, or the ref alone for one it deleted.
     *
     * @param ref the entity
     * @param deleted whether the action deleted it
     * @param idempotencyKey the action's key
     * @param log the receipt's text
     * @return the receipt
     * @throws InterruptedException when the calling thread is interrupted
     */
    WriteReceipt receiptOf(EntityRef ref, boolean deleted, String idempotencyKey, String log)
            throws InterruptedException {
        WriteReceipt.Builder receipt = WriteReceipt.newBuilder().setIdempotencyKey(idempotencyKey);
        if (deleted) {
            return receipt.setEntity(ref).setWrittenAt(now()).setReceipt(log).build();
        }
        return written(receipt, ref, log);
    }

    /** The receipt of a change that was made: the entity as Fetch now reads it. */
    private WriteReceipt written(WriteReceipt.Builder receipt, EntityRef ref, String log)
            throws InterruptedException {
        receipt.setEntity(ref).setWrittenAt(now()).setReceipt(log);
        try {
            Entity stored = stored(ref);
            receipt.setRevisionId(stored.getRevisionId()).setWebUrl(stored.getSourceUri());
            if (!stored.getContentRevisionId().isEmpty()) {
                receipt.setContentRevisionId(stored.getContentRevisionId());
            }
        } catch (IOException | RuntimeException e) {
            receipt.addWarnings(com.google.rpc.Status.newBuilder().setCode(Status.Code.UNAVAILABLE.value())
                    .setMessage("the write was made but " + label(ref) + " was not read back: " + e.getMessage()));
        }
        return receipt.build();
    }

    /**
     * An entity after its write. Entra serves a new group or group member only
     * after some time, so one it does not serve yet is read again after a wait,
     * as {@link MicrosoftLimits} says.
     */
    private Entity stored(EntityRef ref) throws IOException, InterruptedException {
        int retries = DirectoryPass.KINDS.contains(ref.getKind()) ? session.graph().limits().readRetries() : 0;
        for (int again = 0; ; again++) {
            try {
                return fetch.current(connectionId, ref);
            } catch (GraphClient.GraphApiException e) {
                if (again == retries || e.status() != 404) {
                    throw e;
                }
            } catch (StatusRuntimeException e) {
                if (again == retries || e.getStatus().getCode() != Status.Code.NOT_FOUND) {
                    throw e;
                }
            }
            session.graph().awaitRetry(again);
        }
    }

    /** A receipt that carries the write's idempotency key and says which fit policies were not applied. */
    private static WriteReceipt.Builder receipt(WriteHeader header) {
        WriteReceipt.Builder receipt = WriteReceipt.newBuilder().setIdempotencyKey(header.getIdempotencyKey());
        for (FieldFitPolicy policy : header.getFitPoliciesList()) {
            if (policy.getPolicy() != FitPolicy.FIT_POLICY_UNSPECIFIED
                    && policy.getPolicy() != FitPolicy.FIT_POLICY_STRICT) {
                receipt.addWarnings(com.google.rpc.Status.newBuilder()
                        .setCode(Status.Code.UNIMPLEMENTED.value())
                        .setMessage("fit policy " + policy.getPolicy().name() + " for "
                                + (policy.getTargetField().isEmpty() ? "every field" : policy.getTargetField())
                                + " is not applied: a value Graph does not hold as given fails the write"));
            }
        }
        return receipt;
    }

    /** The entity a ref names as Fetch reads it; a ref that names nothing is WRITE_TARGET_MISSING. */
    private Entity read(EntityRef ref, String field) throws IOException, InterruptedException {
        try {
            return fetch.current(connectionId, ref);
        } catch (GraphClient.GraphApiException e) {
            if (e.status() != 404) {
                throw e;
            }
            throw new WriteRefused(Status.Code.NOT_FOUND, ConnectorErrors.WRITE_TARGET_MISSING,
                    "the " + field + " " + label(ref) + " does not exist: " + e.getMessage());
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != Status.Code.NOT_FOUND) {
                throw e;
            }
            throw new WriteRefused(Status.Code.NOT_FOUND, ConnectorErrors.WRITE_TARGET_MISSING,
                    "the " + field + " " + label(ref) + " does not exist: " + e.getStatus().getDescription());
        }
    }

    private static void expect(WriteHeader header, Entity current) {
        String expected = header.getExpectedRevisionId();
        if (!expected.isEmpty() && !MicrosoftRevisions.etag(expected)
                .equals(MicrosoftRevisions.etag(current.getRevisionId()))) {
            throw new WriteRefused(Status.Code.FAILED_PRECONDITION, ConnectorErrors.WRITE_CONFLICT,
                    label(current.getRef()) + " is at revision " + current.getRevisionId() + ", not at the expected "
                            + expected);
        }
    }

    private void checkRef(EntityRef ref, String field) {
        if (!ref.getConnectorId().equals(MicrosoftKinds.CONNECTOR_ID) || !ref.getConnectionId().equals(connectionId)) {
            throw invalid(field + " must name an entity of this connection (connector "
                    + MicrosoftKinds.CONNECTOR_ID + ")");
        }
        if (ref.getNativeId().isBlank()) {
            throw invalid(field + ".native_id is required");
        }
    }

    private static long drain(InputStream content) throws IOException {
        return content == null ? 0 : content.transferTo(OutputStream.nullOutputStream());
    }

    private EntityRef ref(String kind, String nativeId) {
        return MicrosoftEntities.ref(connectionId, kind, nativeId);
    }

    private Timestamp now() {
        Instant now = clock.instant();
        return Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()).build();
    }

    private static String label(EntityRef ref) {
        return ref.getKind() + " " + ref.getNativeId();
    }

    private static <T extends Message> T unpack(Any any, Class<T> type) {
        try {
            return any.unpack(type);
        } catch (InvalidProtocolBufferException e) {
            throw invalidPatch(any.getTypeUrl() + " does not parse as " + type.getSimpleName());
        }
    }

    private static com.google.rpc.Status refusal(Status.Code code, String reason, String message) {
        return new WriteRefused(code, reason, message).status();
    }

    private static WriteRefused invalid(String message) {
        return new WriteRefused(Status.Code.INVALID_ARGUMENT, "", message);
    }

    private static WriteRefused invalidPatch(String message) {
        return new WriteRefused(Status.Code.INVALID_ARGUMENT, ConnectorErrors.WRITE_INVALID_PATCH, message);
    }

    private static WriteRefused unsupported(String message) {
        return new WriteRefused(Status.Code.FAILED_PRECONDITION, ConnectorErrors.WRITE_UNSUPPORTED, message);
    }
}
