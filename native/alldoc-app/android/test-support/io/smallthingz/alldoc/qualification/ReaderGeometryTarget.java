// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import java.util.concurrent.Callable;

/** Test-package selection, not device admission or permission to launch a reader. */
final class ReaderGeometryTarget {
    static final String APP = "app.smallthingz.alldoc.migration";
    static final String TEST = APP + ".test";

    static final String NATIVE = "android.app.NativeActivity";
    static final String MANAGED = "io.smallthingz.nativeui.DocumentActivity";

    static boolean matchesLauncher(String requested, String instance, String component) {
        String expected = requested == null ? NATIVE : requested;
        return (NATIVE.equals(expected) || MANAGED.equals(expected))
                && expected.equals(instance) && expected.equals(component);
    }

    private ReaderGeometryTarget() {}

    static <T> T read(String targetPackage, String testPackage, Callable<T> observation) throws Exception {
        if (!APP.equals(targetPackage) || !TEST.equals(testPackage)) {
            throw new IllegalStateException("Reader geometry requires the migration app/test pair");
        }
        return observation.call();
    }
}
