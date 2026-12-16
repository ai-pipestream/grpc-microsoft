package ai.pipestream.microsoft;

import ai.pipestream.microsoft.v1.MicrosoftEntity.EntityCase;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SweepScopeTest {

    @Test
    void aDriveHoldsItsDriveItemsAndAListItsListItems() {
        SweepScope drive = SweepScope.drive("drive-1");
        SweepScope list = SweepScope.list("site-1", "list-1");

        assertThat(drive.kind()).isEqualTo(EntityCase.DRIVE_ITEM);
        assertThat(drive.id()).isEqualTo("drive-1");
        assertThat(list.kind()).isEqualTo(EntityCase.LIST_ITEM);
        assertThat(list.id()).isEqualTo("site-1/list-1");
    }

    @Test
    void aScopeIsADriveOrAListWithAnId() {
        assertThatThrownBy(() -> new SweepScope(EntityCase.SITE, "site-1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("drive items or list items");
        assertThatThrownBy(() -> SweepScope.drive(" "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("needs an id");
    }
}
