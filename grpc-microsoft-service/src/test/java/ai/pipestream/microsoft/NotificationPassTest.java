package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.ChangeNotification;
import ai.pipestream.microsoft.v1.LifecycleEvent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Which change notifications start a pass. */
class NotificationPassTest {

    @Test
    void aChangeAMissedLifecycleNotificationAndARemovedSubscriptionStartAPass() {
        assertThat(MicrosoftChangeGrpcService.startsPass(ChangeNotification.getDefaultInstance())).isTrue();
        assertThat(MicrosoftChangeGrpcService.startsPass(ChangeNotification.newBuilder()
                .setLifecycleEvent(LifecycleEvent.LIFECYCLE_EVENT_MISSED).build())).isTrue();
        assertThat(MicrosoftChangeGrpcService.startsPass(ChangeNotification.newBuilder()
                .setLifecycleEvent(LifecycleEvent.LIFECYCLE_EVENT_REAUTHORIZATION_REQUIRED).build()))
                .isFalse();
        assertThat(MicrosoftChangeGrpcService.startsPass(ChangeNotification.newBuilder()
                .setLifecycleEvent(LifecycleEvent.LIFECYCLE_EVENT_SUBSCRIPTION_REMOVED).build()))
                .isTrue();
    }
}
