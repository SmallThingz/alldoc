package app.smallthingz.alldoc.core

import android.os.Looper
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Nucleo matching in bounded batches; Kotlin never retains a second full library index. */
internal object NativeFuzzy {
    fun matches(query: String, names: List<String>, checkCancelled: () -> Unit): BooleanArray {
        check(Looper.myLooper() != Looper.getMainLooper())
        require(query.length <= 128 && names.size <= 128)
        checkCancelled()
        check(NativeDocuments.isAvailable()) { "Library search is unavailable." }
        val encodedNames = ArrayList<ByteArray>(names.size)
        var size = Short.SIZE_BYTES
        for (name in names) {
            require(name.length <= 256)
            val encoded = name.toByteArray(Charsets.UTF_8)
            encodedNames.add(encoded)
            size += Short.SIZE_BYTES + encoded.size
        }
        val wire = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        wire.putShort(encodedNames.size.toShort())
        for (encoded in encodedNames) {
            wire.putShort(encoded.size.toShort())
            wire.put(encoded)
        }
        val result = matchesNative(wire.array(), query, NativeDocuments.Cancellation {
            checkCancelled(); Thread.currentThread().isInterrupted
        })
        checkCancelled()
        check(result != null && result.size == names.size && result.all { it == 0.toByte() || it == 1.toByte() }) {
            "Library search failed."
        }
        return BooleanArray(names.size) { result[it] != 0.toByte() }
    }
    @JvmStatic private external fun matchesNative(input: ByteArray, query: String,
        cancellation: NativeDocuments.Cancellation): ByteArray?
}
