package ai.pipestream.microsoft;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Which folders the live write run removes as left behind by an earlier run. */
class StaleTestFolderTest {

    private static final Instant NOW = Instant.parse("2026-11-30T06:00:00Z");

    @Test
    void aTestFolderOlderThanTheWaitIsStale() {
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-20261130-053436-26f49d8c", NOW))
                .isTrue();
    }

    @Test
    void aTestFolderOfARunThatMayStillBeGoingIsKept() {
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-20261130-055000-26f49d8c", NOW))
                .isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-20261130-054500-26f49d8c", NOW))
                .isFalse();
    }

    @Test
    void anythingElseIsKept() {
        assertThat(MicrosoftLiveWriteIT.stale("Shared Documents", NOW)).isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-", NOW)).isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-notes-from-monday", NOW)).isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-20261130-053436", NOW)).isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-20261130-053436_copy", NOW))
                .isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-write-20261399-053436-26f49d8c", NOW))
                .isFalse();
        assertThat(MicrosoftLiveWriteIT.stale("pipestream-live-changes-20261130-053436-26f49d8c", NOW))
                .isFalse();
    }
}
