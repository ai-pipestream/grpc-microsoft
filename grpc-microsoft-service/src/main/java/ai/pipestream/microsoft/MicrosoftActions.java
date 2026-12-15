package ai.pipestream.microsoft;

import ai.pipestream.integration.v1.CustomAction;
import ai.pipestream.integration.v1.InvokeActionResponse;
import ai.pipestream.microsoft.v1.ColumnOutcome;
import ai.pipestream.microsoft.v1.CopyDriveItemRequest;
import ai.pipestream.microsoft.v1.CopyDriveItemResponse;
import ai.pipestream.microsoft.v1.CreateFolderRequest;
import ai.pipestream.microsoft.v1.CreateFolderResponse;
import ai.pipestream.microsoft.v1.CreateListItemRequest;
import ai.pipestream.microsoft.v1.CreateListItemResponse;
import ai.pipestream.microsoft.v1.DeleteDriveItemRequest;
import ai.pipestream.microsoft.v1.DeleteDriveItemResponse;
import ai.pipestream.microsoft.v1.DeleteListItemRequest;
import ai.pipestream.microsoft.v1.DeleteListItemResponse;
import ai.pipestream.microsoft.v1.DriveItemRef;
import ai.pipestream.microsoft.v1.EnsureColumnsRequest;
import ai.pipestream.microsoft.v1.EnsureColumnsResponse;
import ai.pipestream.microsoft.v1.EnsureListRequest;
import ai.pipestream.microsoft.v1.EnsureListResponse;
import ai.pipestream.microsoft.v1.EnsureState;
import ai.pipestream.microsoft.v1.ListItemRef;
import ai.pipestream.microsoft.v1.ListItemTarget;
import ai.pipestream.microsoft.v1.MicrosoftServiceGrpc;
import ai.pipestream.microsoft.v1.MicrosoftServiceOuterClass;
import ai.pipestream.microsoft.v1.RestoreDriveItemVersionRequest;
import ai.pipestream.microsoft.v1.RestoreDriveItemVersionResponse;
import ai.pipestream.microsoft.v1.RpcKind;
import ai.pipestream.microsoft.v1.RpcRole;
import ai.pipestream.microsoft.v1.RpcRoleProto;
import ai.pipestream.microsoft.v1.UpdateDriveItemRequest;
import ai.pipestream.microsoft.v1.UpdateDriveItemResponse;
import ai.pipestream.microsoft.v1.UpdateListItemFieldsRequest;
import ai.pipestream.microsoft.v1.UpdateListItemFieldsResponse;
import com.google.protobuf.Any;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * The custom actions of the connector platform: one for each rpc of
 * {@code MicrosoftService} whose {@code rpc_role} is {@code RPC_KIND_READ}
 * or {@code RPC_KIND_WRITE}, named after the rpc, with the rpc's request and
 * response messages as its types. An action runs the rpc's own handler for
 * the tenant of the connection.
 */
final class MicrosoftActions {

    private static final Map<String, RpcRole> ROLES = roles();
    private static final Map<String, Table> WRITES = writes();
    private static final Map<String, MethodDescriptor<?, ?>> METHODS = methods();

    /**
     * One entity an rpc wrote.
     *
     * @param kind the entity's kind, one Fetch reads by id
     * @param nativeId the entity's native id
     * @param deleted whether the rpc deleted it
     */
    record Written(String kind, String nativeId, boolean deleted) {
    }

    /**
     * What a request of a write rpc names that the connection must cover:
     * one site or one drive.
     *
     * @param siteId the site's id; empty when a drive is named
     * @param driveId the drive's id; empty when a site is named
     */
    record Covered(String siteId, String driveId) {

        static Covered site(String siteId) {
            return new Covered(siteId, "");
        }

        static Covered drive(String driveId) {
            return new Covered("", driveId);
        }
    }

    /**
     * The rpc's responses as the action's result frames, and the entities the rpc wrote.
     *
     * @param results one result frame per response, in order
     * @param written what the rpc wrote, read from its last response
     */
    record Outcome(List<InvokeActionResponse> results, List<Written> written) {
    }

    /** What a request of a write rpc names and what the rpc wrote, read from its request and response. */
    record Table(Function<Message, List<Covered>> covered, BiFunction<Message, Message, List<Written>> written) {
    }

    private MicrosoftActions() {
    }

    private static Map<String, RpcRole> roles() {
        Map<String, RpcRole> roles = new LinkedHashMap<>();
        for (Descriptors.MethodDescriptor method : MicrosoftServiceOuterClass.getDescriptor()
                .findServiceByName("MicrosoftService").getMethods()) {
            RpcRole role = method.getOptions().getExtension(RpcRoleProto.rpcRole);
            boolean generic = role.getKind() == RpcKind.RPC_KIND_GENERIC;
            if (role.getKind() == RpcKind.RPC_KIND_UNSPECIFIED || role.getKind() == RpcKind.UNRECOGNIZED
                    || generic == role.getGenericAction().isEmpty()) {
                throw new IllegalStateException("rpc " + method.getName() + " has no valid rpc_role option: " + role);
            }
            roles.put(method.getName(), role);
        }
        return Map.copyOf(roles);
    }

    private static Map<String, MethodDescriptor<?, ?>> methods() {
        Map<String, MethodDescriptor<?, ?>> methods = new LinkedHashMap<>();
        for (MethodDescriptor<?, ?> method : MicrosoftServiceGrpc.getServiceDescriptor().getMethods()) {
            String rpc = method.getBareMethodName();
            RpcKind kind = ROLES.get(rpc).getKind();
            if (kind != RpcKind.RPC_KIND_READ && kind != RpcKind.RPC_KIND_WRITE) {
                continue;
            }
            if (!method.getType().clientSendsOneMessage()) {
                throw new IllegalStateException("rpc " + rpc + " takes a stream and is no custom action:"
                        + " give it RPC_KIND_GENERIC");
            }
            boolean write = kind == RpcKind.RPC_KIND_WRITE;
            if (write != WRITES.containsKey(rpc)) {
                throw new IllegalStateException("rpc " + rpc
                        + " must be of RPC_KIND_WRITE exactly when the write table names it");
            }
            methods.put(id(rpc), method);
        }
        return Map.copyOf(methods);
    }

    private static Map<String, Table> writes() {
        Map<String, Table> writes = new LinkedHashMap<>();
        driveItems(writes);
        listItems(writes);
        lists(writes);
        MicrosoftAccessActions.register(writes);
        return Map.copyOf(writes);
    }

    private static void driveItems(Map<String, Table> writes) {
        table(writes, "CopyDriveItem", CopyDriveItemRequest.class, CopyDriveItemResponse.class,
                request -> request.getDestinationDriveId().isEmpty()
                        ? List.of(Covered.drive(request.getItem().getDriveId()))
                        : List.of(Covered.drive(request.getItem().getDriveId()),
                                Covered.drive(request.getDestinationDriveId())),
                (request, response) -> List.of(driveItem(response.getItem().getDriveId().isEmpty()
                        ? request.getItem().getDriveId() : response.getItem().getDriveId(),
                        response.getItem().getId(), false)));
        table(writes, "CreateFolder", CreateFolderRequest.class, CreateFolderResponse.class,
                request -> List.of(Covered.drive(request.getDriveId())),
                (request, response) -> List.of(driveItem(request.getDriveId(), response.getItem().getId(), false)));
        table(writes, "UpdateDriveItem", UpdateDriveItemRequest.class, UpdateDriveItemResponse.class,
                request -> List.of(Covered.drive(request.getItem().getDriveId())),
                (request, response) -> List.of(driveItem(request.getItem(), false)));
        table(writes, "DeleteDriveItem", DeleteDriveItemRequest.class, DeleteDriveItemResponse.class,
                request -> List.of(Covered.drive(request.getItem().getDriveId())),
                (request, response) -> List.of(driveItem(request.getItem(), true)));
        table(writes, "RestoreDriveItemVersion", RestoreDriveItemVersionRequest.class,
                RestoreDriveItemVersionResponse.class,
                request -> List.of(Covered.drive(request.getItem().getDriveId())),
                (request, response) -> List.of(driveItem(request.getItem(), false)));
    }

    private static void listItems(Map<String, Table> writes) {
        table(writes, "CreateListItem", CreateListItemRequest.class, CreateListItemResponse.class,
                request -> List.of(Covered.site(request.getList().getSiteId())),
                (request, response) -> List.of(listItem(request.getList().getSiteId(),
                        request.getList().getListId(), response.getItem().getId(), false)));
        table(writes, "UpdateListItemFields", UpdateListItemFieldsRequest.class, UpdateListItemFieldsResponse.class,
                request -> List.of(covered(request.getPatch().getTarget())),
                (request, response) -> request.getDryRun() ? List.of()
                        : List.of(written(request.getPatch().getTarget())));
        table(writes, "DeleteListItem", DeleteListItemRequest.class, DeleteListItemResponse.class,
                request -> List.of(Covered.site(request.getItem().getSiteId())),
                (request, response) -> List.of(listItem(request.getItem(), true)));
    }

    private static void lists(Map<String, Table> writes) {
        table(writes, "EnsureColumns", EnsureColumnsRequest.class, EnsureColumnsResponse.class,
                request -> List.of(Covered.site(request.getScope().hasList()
                        ? request.getScope().getList().getSiteId() : request.getScope().getSiteId())),
                (request, response) -> {
                    boolean created = response.getColumnsList().stream().map(ColumnOutcome::getState)
                            .anyMatch(state -> state == EnsureState.ENSURE_STATE_CREATED);
                    if (request.getDryRun() || !created || !request.getScope().hasList()) {
                        return List.of();
                    }
                    return List.of(new Written(MicrosoftKinds.LIST, MicrosoftEntities.listId(
                            request.getScope().getList().getSiteId(), request.getScope().getList().getListId()),
                            false));
                });
        table(writes, "EnsureList", EnsureListRequest.class, EnsureListResponse.class,
                request -> List.of(Covered.site(request.getSiteId())),
                (request, response) -> request.getDryRun() || response.getState() != EnsureState.ENSURE_STATE_CREATED
                        ? List.of()
                        : List.of(new Written(MicrosoftKinds.LIST,
                                MicrosoftEntities.listId(request.getSiteId(), response.getList().getId()), false)));
    }

    /**
     * Adds the row of one write rpc to the write table.
     *
     * @param writes the table
     * @param rpc the rpc's name
     * @param requestType the rpc's request type
     * @param responseType the rpc's response type
     * @param covered what a request names that the connection must cover
     * @param written what the rpc wrote, from its request and response
     * @param <Q> the request type
     * @param <R> the response type
     */
    static <Q extends Message, R extends Message> void table(Map<String, Table> writes, String rpc,
            Class<Q> requestType, Class<R> responseType, Function<Q, List<Covered>> covered,
            BiFunction<Q, R, List<Written>> written) {
        writes.put(rpc, new Table(request -> covered.apply(requestType.cast(request)),
                (request, response) -> written.apply(requestType.cast(request), responseType.cast(response))));
    }

    private static Covered covered(ListItemTarget target) {
        return target.hasDriveItem() ? Covered.drive(target.getDriveItem().getDriveId())
                : Covered.site(target.getListItem().getSiteId());
    }

    private static Written written(ListItemTarget target) {
        return target.hasDriveItem() ? driveItem(target.getDriveItem(), false)
                : listItem(target.getListItem(), false);
    }

    private static Written driveItem(DriveItemRef item, boolean deleted) {
        return driveItem(item.getDriveId(), item.getItemId(), deleted);
    }

    private static Written driveItem(String driveId, String itemId, boolean deleted) {
        return new Written("drive_item", MicrosoftEntities.driveItemId(driveId, itemId), deleted);
    }

    private static Written listItem(ListItemRef item, boolean deleted) {
        return listItem(item.getSiteId(), item.getListId(), item.getItemId(), deleted);
    }

    private static Written listItem(String siteId, String listId, String itemId, boolean deleted) {
        return new Written("list_item", MicrosoftEntities.listItemId(siteId, listId, itemId), deleted);
    }

    /**
     * The id of the action of an rpc.
     *
     * @param rpc the rpc's name, as {@code GetItem}
     * @return the name in lower case with underscores, as {@code get_item}
     */
    static String id(String rpc) {
        StringBuilder id = new StringBuilder();
        for (int i = 0; i < rpc.length(); i++) {
            char c = rpc.charAt(i);
            if (Character.isUpperCase(c) && i > 0) {
                id.append('_');
            }
            id.append(Character.toLowerCase(c));
        }
        return id.toString();
    }

    /**
     * The actions the connector declares, in the order of the service.
     *
     * @return one action for each rpc that reads, and one marked mutating for each write rpc
     */
    static List<CustomAction> declared() {
        List<CustomAction> actions = new ArrayList<>();
        for (MethodDescriptor<?, ?> method : MicrosoftServiceGrpc.getServiceDescriptor().getMethods()) {
            String rpc = method.getBareMethodName();
            if (!METHODS.containsKey(id(rpc))) {
                continue;
            }
            actions.add(CustomAction.newBuilder()
                    .setCustomActionId(id(rpc))
                    .setDisplayName(displayName(rpc))
                    .setDescription("Runs the " + rpc + " rpc of MicrosoftService.")
                    .setMutating(mutating(method))
                    .setRequestType(prototype(method.getRequestMarshaller()).getDescriptorForType().getFullName())
                    .setResponseType(prototype(method.getResponseMarshaller()).getDescriptorForType().getFullName())
                    .build());
        }
        return actions;
    }

    /**
     * The message types the declared actions take and answer.
     *
     * @return the descriptor of each request and response
     */
    static List<Descriptor> types() {
        List<Descriptor> types = new ArrayList<>();
        METHODS.values().forEach(method -> {
            types.add(prototype(method.getRequestMarshaller()).getDescriptorForType());
            types.add(prototype(method.getResponseMarshaller()).getDescriptorForType());
        });
        return types;
    }

    /**
     * The rpc of an action.
     *
     * @param actionId the id of a custom action
     * @return the rpc's method; null when the connector declares no such action
     */
    static MethodDescriptor<?, ?> method(String actionId) {
        return METHODS.get(actionId);
    }

    /**
     * Whether an action changes Microsoft 365.
     *
     * @param method the rpc of a declared action
     * @return true for an rpc of kind {@code RPC_KIND_WRITE}
     */
    static boolean mutating(MethodDescriptor<?, ?> method) {
        return ROLES.get(method.getBareMethodName()).getKind() == RpcKind.RPC_KIND_WRITE;
    }

    /**
     * The request of an action as the rpc's request message.
     *
     * @param method the rpc of the action
     * @param request the action's request
     * @return the message
     * @throws StatusRuntimeException INVALID_ARGUMENT for another type, bytes
     *         that cannot be read, or a request that names a connection of its own
     */
    static Message request(MethodDescriptor<?, ?> method, Any request) {
        Message prototype = prototype(method.getRequestMarshaller());
        Descriptor type = prototype.getDescriptorForType();
        if (!request.getTypeUrl().endsWith("/" + type.getFullName())) {
            throw Status.INVALID_ARGUMENT.withDescription("request must be a " + type.getFullName())
                    .asRuntimeException();
        }
        Message message;
        try {
            message = prototype.getParserForType().parseFrom(request.getValue());
        } catch (InvalidProtocolBufferException e) {
            throw Status.INVALID_ARGUMENT.withDescription("request is not a readable " + type.getFullName())
                    .asRuntimeException();
        }
        FieldDescriptor connection = type.findFieldByName("connection_id");
        if (connection != null && !((String) message.getField(connection)).isEmpty()) {
            throw Status.INVALID_ARGUMENT
                    .withDescription("request.connection_id stays empty: the call's connection is used")
                    .asRuntimeException();
        }
        return message;
    }

    /**
     * The sites and drives the request of a write rpc names.
     *
     * @param method the rpc of a mutating action
     * @param request the rpc's request, from {@link #request}
     * @return what the connection must cover before the rpc runs; ids left empty are not listed
     */
    static List<Covered> covered(MethodDescriptor<?, ?> method, Message request) {
        return WRITES.get(method.getBareMethodName()).covered().apply(request).stream()
                .filter(covered -> !covered.siteId().isEmpty() || !covered.driveId().isEmpty())
                .toList();
    }

    /**
     * Runs one action on the calling thread and ends the call: each response
     * of the rpc is one result frame, and a failure ends the call with the
     * status of {@link ConnectorErrors}.
     *
     * @param vendor the {@code MicrosoftService} of the connection's tenant
     * @param method the rpc of the action
     * @param request the rpc's request, from {@link #request}
     * @param observer takes the frames and the end of the call
     * @param <Q> the rpc's request type
     * @param <R> the rpc's response type
     */
    static <Q, R> void invoke(ServerServiceDefinition vendor, MethodDescriptor<Q, R> method, Message request,
            StreamObserver<InvokeActionResponse> observer) {
        @SuppressWarnings("unchecked")
        ServerMethodDefinition<Q, R> definition =
                (ServerMethodDefinition<Q, R>) vendor.getMethod(method.getFullMethodName());
        @SuppressWarnings("unchecked")
        Q typed = (Q) request;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Call<Q, R> call = new Call<>(method, observer, failure);
        try {
            ScopedValue.where(MicrosoftGrpcService.FAILURE_TAP, failure::set).run(() -> {
                ServerCall.Listener<Q> listener = definition.getServerCallHandler().startCall(call, new Metadata());
                listener.onMessage(typed);
                listener.onHalfClose();
            });
        } catch (RuntimeException e) {
            // A handler that has ended the call has nothing more to report.
            if (!call.closed) {
                throw e;
            }
        }
    }

    /**
     * Runs one action that changes Microsoft 365 on the calling thread.
     *
     * @param vendor the {@code MicrosoftService} of the connection's tenant
     * @param method the rpc of the action
     * @param request the rpc's request, from {@link #request}
     * @return the rpc's responses as the action's result frames, and the entities the rpc wrote
     * @throws StatusRuntimeException when the rpc fails, with the status of {@link ConnectorErrors}
     */
    static Outcome change(ServerServiceDefinition vendor, MethodDescriptor<?, ?> method, Message request) {
        List<InvokeActionResponse> frames = new ArrayList<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        invoke(vendor, method, request, new StreamObserver<>() {
            @Override
            public void onNext(InvokeActionResponse frame) {
                frames.add(frame);
            }

            @Override
            public void onError(Throwable t) {
                failed.set(t);
            }

            @Override
            public void onCompleted() {
                // The frames are read below.
            }
        });
        if (failed.get() != null) {
            throw ConnectorErrors.of(failed.get());
        }
        if (frames.isEmpty()) {
            throw Status.INTERNAL.withDescription("the " + method.getBareMethodName() + " rpc answered nothing")
                    .asRuntimeException();
        }
        Message response;
        try {
            response = prototype(method.getResponseMarshaller()).getParserForType()
                    .parseFrom(frames.getLast().getResult().getValue());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
        return new Outcome(List.copyOf(frames),
                WRITES.get(method.getBareMethodName()).written().apply(request, response));
    }

    private static Message prototype(MethodDescriptor.Marshaller<?> marshaller) {
        return (Message) ((MethodDescriptor.PrototypeMarshaller<?>) marshaller).getMessagePrototype();
    }

    private static String displayName(String rpc) {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < rpc.length(); i++) {
            char c = rpc.charAt(i);
            if (Character.isUpperCase(c) && i > 0) {
                name.append(' ').append(Character.toLowerCase(c));
            } else {
                name.append(c);
            }
        }
        return name.toString();
    }

    /** The rpc's call as its handler sees it: responses become result frames of the action's call. */
    private static final class Call<Q, R> extends ServerCall<Q, R> {

        private final MethodDescriptor<Q, R> method;
        private final StreamObserver<InvokeActionResponse> observer;
        private final AtomicReference<Throwable> failure;
        private volatile boolean closed;

        Call(MethodDescriptor<Q, R> method, StreamObserver<InvokeActionResponse> observer,
                AtomicReference<Throwable> failure) {
            this.method = method;
            this.observer = observer;
            this.failure = failure;
        }

        @Override
        public void request(int numMessages) {
            // The one request is handed over by invoke.
        }

        @Override
        public void sendHeaders(Metadata headers) {
            // The action's call sends its own.
        }

        @Override
        public void sendMessage(R message) {
            observer.onNext(InvokeActionResponse.newBuilder().setResult(Any.pack((Message) message)).build());
        }

        @Override
        public void close(Status status, Metadata trailers) {
            closed = true;
            if (status.isOk()) {
                observer.onCompleted();
                return;
            }
            Throwable cause = failure.get();
            observer.onError(cause != null ? ConnectorErrors.of(cause) : status.asRuntimeException(trailers));
        }

        @Override
        public boolean isCancelled() {
            return observer instanceof ServerCallStreamObserver<?> server && server.isCancelled();
        }

        @Override
        public MethodDescriptor<Q, R> getMethodDescriptor() {
            return method;
        }
    }
}
