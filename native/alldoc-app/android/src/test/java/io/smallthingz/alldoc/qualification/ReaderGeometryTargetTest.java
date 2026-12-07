// SPDX-License-Identifier: Apache-2.0
package io.smallthingz.alldoc.qualification;

import org.junit.Test;
import static org.junit.Assert.*;

public final class ReaderGeometryTargetTest {
    @Test public void migrationPairInvokesItsObservationExactlyOnce() throws Exception {
        int[] calls = {0};
        Object receipt = new Object();
        assertSame(receipt, ReaderGeometryTarget.read(ReaderGeometryTarget.APP, ReaderGeometryTarget.TEST,
                () -> { calls[0]++; return receipt; }));
        assertEquals(1, calls[0]);
    }

    @Test public void stockTargetNeverObservesEvenWithMigrationTestPackage() {
        refuses("app.smallthingz.alldoc", ReaderGeometryTarget.TEST);
    }

    @Test public void stockTestPackageCannotObserveMigration() {
        refuses(ReaderGeometryTarget.APP, "app.smallthingz.alldoc.test");
    }

    @Test public void reversedOrMissingContextsNeverObserve() {
        refuses(ReaderGeometryTarget.TEST, ReaderGeometryTarget.APP);
        refuses(null, ReaderGeometryTarget.TEST);
        refuses(ReaderGeometryTarget.APP, null);
    }

    private static void refuses(String target, String test) {
        int[] calls = {0};
        assertThrows(IllegalStateException.class, () -> ReaderGeometryTarget.read(target, test,
                () -> { calls[0]++; throw new AssertionError("wrong target reached observation"); }));
        assertEquals(0, calls[0]);
    }
}
