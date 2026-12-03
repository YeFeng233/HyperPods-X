package com.hyper.podsrx.hook;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class AirCoreMethodsTest {
    interface Reader<T> { void read(T value); }

    static class Renamed implements Reader<String> {
        public void read(String value) {}
        public static void t(String value) {}
        public boolean other(String value) { return false; }
    }

    static class Conflict {
        void r(String value) {}
        void s(String value) {}
    }

    @Test public void acceptsOnlyTheUniqueInstanceSignature() throws Exception {
        assertEquals("read", AirCoreMethods.unique(Renamed.class, void.class, String.class).getName());
    }

    @Test public void ignoresCompilerGeneratedBridge() {
        assertThrows(NoSuchMethodException.class, () -> AirCoreMethods.unique(Renamed.class, void.class, Object.class));
    }

    @Test public void rejectsAmbiguousSignaturesEvenWithAKnownName() {
        assertThrows(NoSuchMethodException.class, () -> AirCoreMethods.unique(Conflict.class, void.class, String.class));
    }
}
