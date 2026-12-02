package com.hyper.podsrx.hook;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/** AirCore obfuscates names. Install a callback only for an unambiguous instance method. */
final class AirCoreMethods {
    private AirCoreMethods() {}

    static Method unique(Class<?> owner, Class<?> result, Class<?>... parameters) throws NoSuchMethodException {
        Method match = null;
        for (Method method : owner.getDeclaredMethods()) {
            if (method.isSynthetic() || method.isBridge() || Modifier.isStatic(method.getModifiers())
                || method.getReturnType() != result || !Arrays.equals(method.getParameterTypes(), parameters)) continue;
            if (match != null) throw new NoSuchMethodException("Ambiguous: " + match + " and " + method);
            match = method;
        }
        if (match == null) throw new NoSuchMethodException(owner.getName() + Arrays.toString(parameters) + " -> " + result);
        return match;
    }
}
