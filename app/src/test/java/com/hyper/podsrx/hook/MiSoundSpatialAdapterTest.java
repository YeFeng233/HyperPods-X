package com.hyper.podsrx.hook;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class MiSoundSpatialAdapterTest {
    private static final class OldFragment {
        private void Q0(boolean enabled) {}
    }

    private static final class NewFragment {
        private void Q0() {}
        private void T0(boolean enabled) {}
    }

    private static final class IncompatibleFragment {
        private static void T0(boolean enabled) {}
    }

    @Test public void resolvesOldMiSoundToggle() throws Exception {
        assertEquals(OldFragment.class.getDeclaredMethod("Q0", boolean.class),
            MiSoundSpatialAdapter.resolveSpatialEffect(OldFragment.class, 260917));
    }

    @Test public void resolvesNewMiSoundToggleDespiteUnrelatedQ0() throws Exception {
        assertEquals(NewFragment.class.getDeclaredMethod("T0", boolean.class),
            MiSoundSpatialAdapter.resolveSpatialEffect(NewFragment.class, 261013));
    }

    @Test public void rejectsUnknownVersionEvenWhenMethodExists() {
        assertThrows(UnsupportedOperationException.class,
            () -> MiSoundSpatialAdapter.resolveSpatialEffect(NewFragment.class, 261014));
    }

    @Test public void rejectsStaticMethod() {
        assertThrows(NoSuchMethodException.class,
            () -> MiSoundSpatialAdapter.resolveSpatialEffect(IncompatibleFragment.class, 261013));
    }
}
