package app.smallthingz.alldoc.ui

import android.os.Looper
import java.util.function.BooleanSupplier
import java.util.function.IntPredicate

/** JNI-owned callbacks for one original Home observation, not a window or leave proof.
 * The native UI-local guard initializes/releases the upstream JNI Rust field exactly once.
 * No finalizer, lifecycle owner, worker, global Activity lookup or independent result pump.
 */
internal class DocumentDraftCallbacks : BooleanSupplier, IntPredicate {
    @Suppress("unused") private var state: Long = 0 // JNI only; never copy or mutate in Kotlin
    private external fun current(): Boolean
    private external fun publish(value: Int): Boolean
    override fun getAsBoolean(): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper())
        return current()
    }
    override fun test(value: Int): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper())
        return publish(value)
    }
}
