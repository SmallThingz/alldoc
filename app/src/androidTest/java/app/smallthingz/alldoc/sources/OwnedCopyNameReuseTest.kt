package app.smallthingz.alldoc.sources

import android.content.*
import android.database.DatabaseErrorHandler
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.state.CopySettings
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OwnedCopyNameReuseTest {
    private class FixtureContext(base: Context, val root: File, val resolver: ContentResolver) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getContentResolver() = resolver
        override fun getFilesDir() = File(root, "files").apply { mkdirs() }
        override fun getDatabasePath(name: String) = File(root, name)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, handler: DatabaseErrorHandler?) =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, handler)
    }
    private class OwnedFixture(
        val logicalName: String = "Saved.md", val mime: String = "text/markdown",
        body: String = "# Owned complete bytes\n",
    ) : AutoCloseable {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(base.cacheDir, "owned-name-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val token = UUID.randomUUID().toString()
        val owned = Uri.parse("content://media/external_primary/file/5164")
        val external = Uri.parse("content://external-name-fixture/shared/payload")
        val payload = File(root, "payload-$token.md").apply { writeText(body) }
        var physicalName = logicalName.substringBeforeLast('.') + "-$token-$token." + logicalName.substringAfterLast('.')
        var incomingName = physicalName
        var nameWrites = 0
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = mime
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                check(mode == "r")
                check(uri == owned || uri == external)
                return ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) =
                MatrixCursor(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                    if (uri == owned || uri == external) addRow(columnNames.map {
                        when (it) {
                            OpenableColumns.DISPLAY_NAME -> if (uri == external) incomingName else physicalName
                            OpenableColumns.SIZE -> payload.length()
                            MediaStore.MediaColumns._ID -> 5164L
                            MediaStore.MediaColumns.MIME_TYPE -> mime
                            MediaStore.MediaColumns.OWNER_PACKAGE_NAME -> base.packageName
                            else -> null
                        }
                    }.toTypedArray<Any?>())
                }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
                check(uri == owned)
                if (values?.containsKey(MediaStore.MediaColumns.DISPLAY_NAME) == true) {
                    nameWrites++
                    physicalName = requireNotNull(values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
                }
                return 1
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected new copy")
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected delete")
        }
        val context = FixtureContext(base, root, ContentResolver.wrap(provider))
        val sources = DocumentSources(context)
        val identity get() = MessageDigest.getInstance("SHA-256").digest(payload.readBytes()).hex()
        init {
            sources.status(CopySettings())
            database { db ->
                db.execSQL("INSERT INTO copies(hash,name,mime,bytes,uri,target,token,pending,owner,touched) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(identity, logicalName, mime, payload.length(), owned.toString(), "media", token, 0, Process.myPid(), 1L))
            }
        }
        fun database(work: (SQLiteDatabase) -> Unit) = SQLiteDatabase.openDatabase(context.getDatabasePath("imports.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use(work)
        fun assertOwnedName(name: String) = database { db ->
            db.rawQuery("SELECT name,uri,pending FROM copies WHERE hash=?", arrayOf(identity)).use {
                assertTrue(it.moveToFirst()); assertEquals(name, it.getString(0)); assertEquals(owned.toString(), it.getString(1)); assertEquals(0, it.getInt(2))
            }
        }
        override fun close() { sources.close(); root.deleteRecursively() }
    }

    @Test fun repeatedExternalPhysicalNameDoesNotRenameExistingOwnedCopy() {
        OwnedFixture().use { f ->
            val originalName = f.physicalName
            val originalBytes = f.payload.readBytes()
            for (name in listOf(originalName, "Legitimate-${UUID.randomUUID()}.md", originalName)) {
                f.incomingName = name
                f.sources.open(f.external, CopySettings(), CancellationSignal()).use {
                    assertEquals(f.identity, it.hash)
                    assertEquals(f.owned, it.importUri)
                    assertTrue(it.importVerified)
                    assertEquals(name, it.displayName)
                }
                f.assertOwnedName("Saved.md")
                assertEquals("VIEW must preserve the current physical source key", originalName, f.physicalName)
                assertEquals(0, f.nameWrites)
                assertArrayEquals(originalBytes, f.payload.readBytes())
            }
        }
    }

    @Test fun provenOwnedSourceMetadataUpdateStillRenamesOnce() {
        OwnedFixture().use { f ->
            val copies = ImportCopies(f.context)
            try {
                val result = copies.retain(f.payload, f.identity, "Renamed.md", "text/markdown", f.owned, true, CopySettings(), CancellationSignal())
                assertEquals(f.owned, result.uri)
                assertTrue(result.verified)
                assertTrue(result.ownSource)
                assertEquals(1, f.nameWrites)
                assertEquals("Renamed-${f.token}.md", f.physicalName)
                f.assertOwnedName("Renamed.md")
            } finally { copies.close() }
        }
    }
    @Test fun provenPhysicalAliasKeepsRenameAuthorityAfterOwnedBytesChange() {
        OwnedFixture().use { f ->
            val previousIdentity = f.identity
            f.payload.appendText("Edited owned bytes\n")
            assertNotEquals(previousIdentity, f.identity)
            val copies = ImportCopies(f.context)
            try {
                val result = copies.retain(f.payload, f.identity, "Edited.md", "text/markdown", Uri.fromFile(f.payload), true, CopySettings(), CancellationSignal())
                assertEquals(f.owned, result.uri)
                assertTrue(result.verified)
                assertTrue(result.ownSource)
                assertEquals(1, f.nameWrites)
                assertEquals("Edited-${f.token}.md", f.physicalName)
                f.assertOwnedName("Edited.md")
                f.database { db ->
                    db.rawQuery("SELECT COUNT(*) FROM copies WHERE hash=?", arrayOf(previousIdentity)).use {
                        assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0))
                    }
                }
            } finally { copies.close() }
        }
    }

    @Test fun ownedFictionBookReopensKeepPhysicalPathAndRichInterpretation() {
        val body = "<FictionBook><body><title><p>Authored title</p></title><section><p>Keep literal source.</p></section></body></FictionBook>"
        OwnedFixture("Authored.fb2", "application/x-fictionbook+xml", body).use { f ->
            val physicalName = f.physicalName
            var savedFormat: SavedFormat? = null
            repeat(2) {
                f.sources.open(f.owned, CopySettings(), CancellationSignal()).use {
                    assertFalse(it.session.info.windowedText)
                    assertEquals("application/x-fictionbook+xml", it.mimeType)
                    assertEquals("Authored.fb2", it.displayName)
                    assertEquals("Authored.fb2", it.session.info.title)
                    assertTrue(it.session.bodyText(CancellationSignal()).contains("Authored title"))
                    assertEquals(f.owned, it.importUri)
                    assertTrue(it.importVerified)
                    savedFormat = SavedFormat(it.hash, it.displayName, it.mimeType)
                }
                f.assertOwnedName("Authored.fb2")
                assertEquals("Reopening must preserve the current physical source key", physicalName, f.physicalName)
                assertEquals(0, f.nameWrites)
                assertEquals(body, f.payload.readText())
            }
            val saved = requireNotNull(savedFormat)
            f.sources.open(f.owned, CopySettings(), CancellationSignal(), savedFormat = saved).use {
                assertFalse(it.session.info.windowedText)
                assertEquals("Authored.fb2", it.session.info.title)
                assertTrue(it.session.bodyText(CancellationSignal()).contains("Authored title"))
            }
            f.sources.open(f.owned, CopySettings(), CancellationSignal()).use {
                assertFalse("Fresh ordinary FictionBook open must still restore rich interpretation", it.session.info.windowedText)
                assertEquals("application/x-fictionbook+xml", it.mimeType)
                assertEquals("Authored.fb2", it.displayName)
                assertTrue(it.session.bodyText(CancellationSignal()).contains("Authored title"))
            }
            f.assertOwnedName("Authored.fb2")
            assertEquals(physicalName, f.physicalName)
            assertEquals(0, f.nameWrites)
            assertEquals(body, f.payload.readText())
        }
    }

    @Test fun oldPlainTextCopyKeepsItsOwnedNameAndBytesAfterRejectedOpen() {
        val body = "Literal <tag> & source\nKeep punctuation and lines.\n"
        OwnedFixture("Authored.txt", "text/plain", body).use { f ->
            val physicalName = f.physicalName
            for (raw in listOf(false, true)) {
                assertThrows(java.io.IOException::class.java) {
                    f.sources.open(f.owned, CopySettings(), CancellationSignal(), rawText = raw).close()
                }
                f.assertOwnedName("Authored.txt")
                assertEquals(physicalName, f.physicalName)
                assertEquals(0, f.nameWrites)
                assertEquals(body, f.payload.readText())
            }
        }
    }
}
