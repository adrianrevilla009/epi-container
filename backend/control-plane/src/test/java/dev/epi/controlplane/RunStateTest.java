package dev.epi.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class RunStateTest {

    @ParameterizedTest
    @EnumSource(value = RunState.class, names = {"FAILED", "DESTROYED"}, mode = EnumSource.Mode.EXCLUDE)
    void everyUnfinishedStateCanFail(RunState state) {
        assertThat(state.canBecome(RunState.FAILED)).isTrue();
    }

    @Test
    void nothingFollowsDestroyed() {
        for (RunState state : RunState.values()) {
            assertThat(RunState.DESTROYED.canBecome(state)).isFalse();
        }
    }

    @Test
    void statesCantBeSkipped() {
        assertThat(RunState.REQUESTED.canBecome(RunState.RUNNING)).isFalse();
        assertThat(RunState.RUNNING.canBecome(RunState.DESTROYED)).isFalse();
    }
}
