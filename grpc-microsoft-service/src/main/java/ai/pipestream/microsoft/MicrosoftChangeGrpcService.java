package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeNotification;
import ai.pipestream.microsoft.v1.CreateSubscriptionRequest;
import ai.pipestream.microsoft.v1.CreateSubscriptionResponse;
import ai.pipestream.microsoft.v1.DeleteSubscriptionRequest;
import ai.pipestream.microsoft.v1.DeleteSubscriptionResponse;
import ai.pipestream.microsoft.v1.GetSubscriptionRequest;
import ai.pipestream.microsoft.v1.GetSubscriptionResponse;
import ai.pipestream.microsoft.v1.ListSubscriptionRenewalsRequest;
import ai.pipestream.microsoft.v1.ListSubscriptionRenewalsResponse;
import ai.pipestream.microsoft.v1.ListSubscriptionsRequest;
import ai.pipestream.microsoft.v1.ListSubscriptionsResponse;
import ai.pipestream.microsoft.v1.MicrosoftChangeServiceGrpc;
import ai.pipestream.microsoft.v1.ReauthorizeSubscriptionRequest;
import ai.pipestream.microsoft.v1.ReauthorizeSubscriptionResponse;
import ai.pipestream.microsoft.v1.Subscription;
import ai.pipestream.microsoft.v1.UpdateSubscriptionRequest;
import ai.pipestream.microsoft.v1.UpdateSubscriptionResponse;
import ai.pipestream.microsoft.v1.WatchNotificationsRequest;
import ai.pipestream.microsoft.v1.WatchNotificationsResponse;
import ai.pipestream.server.FlowControlInterceptor;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.List;

/**
 * The change notifications this server's receiver accepted, and the Graph
 * subscription rpcs.
 */
public final class MicrosoftChangeGrpcService
        implements MicrosoftChangeServiceGrpc.AsyncService, io.grpc.BindableService {

    /** How often a waiting stream checks whether its client has gone. */
    private static final Duration CANCEL_CHECK = Duration.ofSeconds(1);

    private static final System.Logger LOG =
            System.getLogger(MicrosoftChangeGrpcService.class.getName());

    private final MicrosoftGrpcService microsoft;
    private final NotificationBus bus;
    private final boolean receiverOn;
    private final String clientState;
    private final Clock clock;
    private volatile SubscriptionRenewer renewer;

    /**
     * Creates the service.
     *
     * @param microsoft the read service the subscription rpcs sign in through
     * @param bus notifications from the receiver; never {@code null}
     * @param receiverOn whether a receiver feeds {@code bus}
     * @param clientState the clientState every new subscription carries; empty when the
     *        receiver is off
     * @param clock time source
     */
    MicrosoftChangeGrpcService(MicrosoftGrpcService microsoft, NotificationBus bus,
            boolean receiverOn, String clientState, Clock clock) {
        this.microsoft = microsoft;
        this.bus = bus;
        this.receiverOn = receiverOn;
        this.clientState = clientState == null ? "" : clientState;
        this.clock = clock;
    }

    /**
     * Sets the renewer that keeps this server's subscriptions alive.
     *
     * @param renewer the renewer; {@code null} = renewal is off
     */
    void renewer(SubscriptionRenewer renewer) {
        this.renewer = renewer;
    }

    /** The Graph subscription calls of the process connection. */
    GraphSubscriptions subscriptions() {
        return new GraphSubscriptions(microsoft.sessions().session().graph());
    }

    /**
     * Binds the service behind {@link FlowControlInterceptor}, so a slow client
     * parks the stream instead of making the server buffer it.
     *
     * @return the intercepted service definition
     */
    @Override
    public io.grpc.ServerServiceDefinition bindService() {
        return io.grpc.ServerInterceptors.intercept(MicrosoftChangeServiceGrpc.bindService(this),
                new FlowControlInterceptor());
    }

    // ------------------------------------------------------------ notifications

    /**
     * Whether a notification starts a pass: a change, or Graph saying it dropped
     * some or removed the subscription.
     */
    static boolean startsPass(ChangeNotification notification) {
        return switch (notification.getLifecycleEvent()) {
            case LIFECYCLE_EVENT_UNSPECIFIED, LIFECYCLE_EVENT_MISSED,
                    LIFECYCLE_EVENT_SUBSCRIPTION_REMOVED -> true;
            default -> false;
        };
    }

    @Override
    public void watchNotifications(WatchNotificationsRequest request,
            StreamObserver<WatchNotificationsResponse> observer) {
        if (!receiverOn) {
            observer.onError(Status.FAILED_PRECONDITION.withDescription(
                    "the notification receiver is off; start the server with "
                            + NotificationReceiver.ENV_PORT).asRuntimeException());
            return;
        }
        Context context = Context.current();
        try (NotificationBus.Listener listener = bus.listen()) {
            while (!context.isCancelled()) {
                ChangeNotification next = listener.queue().poll(CANCEL_CHECK.toMillis(),
                        TimeUnit.MILLISECONDS);
                if (next != null && (request.getSubscriptionId().isBlank()
                        || request.getSubscriptionId().equals(next.getSubscriptionId()))) {
                    observer.onNext(WatchNotificationsResponse.newBuilder().setNotification(next)
                            .build());
                }
            }
            observer.onCompleted();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            observer.onError(Status.CANCELLED.withDescription("watch interrupted").asRuntimeException());
        }
    }

    // ------------------------------------------------------------ subscriptions

    @Override
    public void createSubscription(CreateSubscriptionRequest request,
            StreamObserver<CreateSubscriptionResponse> observer) {
        unary(observer, () -> {
            if (clientState.isBlank()) {
                throw Status.FAILED_PRECONDITION.withDescription("no clientState is configured; set "
                        + NotificationReceiver.ENV_CLIENT_STATE).asRuntimeException();
            }
            Subscription created = subscriptions().create(request, clientState, clock.instant());
            SubscriptionRenewer keeper = renewer;
            if (keeper != null) {
                keeper.created(request.getIncludeSecurityWebhooks(), created);
            }
            return CreateSubscriptionResponse.newBuilder().setSubscription(created).build();
        });
    }

    @Override
    public void getSubscription(GetSubscriptionRequest request,
            StreamObserver<GetSubscriptionResponse> observer) {
        unary(observer, () -> GetSubscriptionResponse.newBuilder().setSubscription(
                seen(subscriptions().get(request.getSubscriptionId()))).build());
    }

    @Override
    public void listSubscriptions(ListSubscriptionsRequest request,
            StreamObserver<ListSubscriptionsResponse> observer) {
        unary(observer, () -> {
            ListSubscriptionsResponse.Builder out = ListSubscriptionsResponse.newBuilder();
            List<GraphSubscriptions.Entry> listed = subscriptions().list();
            SubscriptionRenewer keeper = renewer;
            if (keeper != null) {
                try {
                    keeper.adopt(listed);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    LOG.log(System.Logger.Level.WARNING,
                            "a listed subscription could not be read: {0}", e.toString());
                }
            }
            listed.forEach(entry -> out.addSubscriptions(entry.subscription()));
            return out.build();
        });
    }

    @Override
    public void updateSubscription(UpdateSubscriptionRequest request,
            StreamObserver<UpdateSubscriptionResponse> observer) {
        unary(observer, () -> {
            Subscription updated = subscriptions().update(request, clock.instant());
            SubscriptionRenewer keeper = renewer;
            if (keeper != null) {
                keeper.updated(updated);
            }
            return UpdateSubscriptionResponse.newBuilder().setSubscription(updated).build();
        });
    }

    @Override
    public void reauthorizeSubscription(ReauthorizeSubscriptionRequest request,
            StreamObserver<ReauthorizeSubscriptionResponse> observer) {
        unary(observer, () -> {
            subscriptions().reauthorize(request.getSubscriptionId());
            return ReauthorizeSubscriptionResponse.getDefaultInstance();
        });
    }

    @Override
    public void deleteSubscription(DeleteSubscriptionRequest request,
            StreamObserver<DeleteSubscriptionResponse> observer) {
        unary(observer, () -> {
            subscriptions().delete(request.getSubscriptionId());
            SubscriptionRenewer keeper = renewer;
            if (keeper != null) {
                keeper.deleted(request.getSubscriptionId());
            }
            return DeleteSubscriptionResponse.getDefaultInstance();
        });
    }

    @Override
    public void listSubscriptionRenewals(ListSubscriptionRenewalsRequest request,
            StreamObserver<ListSubscriptionRenewalsResponse> observer) {
        unary(observer, () -> {
            SubscriptionRenewer keeper = renewer;
            if (keeper == null) {
                throw Status.FAILED_PRECONDITION.withDescription("subscription renewal is off; it "
                        + "needs " + NotificationReceiver.ENV_CLIENT_STATE + " and "
                        + SubscriptionRenewer.ENV_RENEWAL + " not set to off").asRuntimeException();
            }
            return ListSubscriptionRenewalsResponse.newBuilder().addAllRenewals(keeper.renewals())
                    .build();
        });
    }

    /** Tells the renewer about a subscription Graph reported, and answers it. */
    private Subscription seen(GraphSubscriptions.Entry entry) {
        SubscriptionRenewer keeper = renewer;
        if (keeper != null) {
            keeper.seen(entry);
        }
        return entry.subscription();
    }

    // ------------------------------------------------------------ helpers

    @FunctionalInterface
    private interface UnaryBody<T> {
        T run() throws Exception;
    }

    private static <T> void unary(StreamObserver<T> observer, UnaryBody<T> body) {
        T response;
        try {
            response = body.run();
        } catch (Throwable t) {
            observer.onError(GraphErrors.toException(t));
            return;
        }
        observer.onNext(response);
        observer.onCompleted();
    }
}
