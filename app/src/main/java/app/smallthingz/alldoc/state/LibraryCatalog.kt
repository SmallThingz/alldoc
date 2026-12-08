package app.smallthingz.alldoc.state

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import android.os.CancellationSignal
import android.os.Looper
import app.smallthingz.alldoc.core.takeScalarSafe
import app.smallthingz.alldoc.core.NativeFuzzy
import app.smallthingz.alldoc.core.DocumentFormats
import app.smallthingz.alldoc.core.DocumentProbe
import java.util.Locale
import kotlinx.coroutines.suspendCancellableCoroutine

/** Run one catalog read on its caller's worker with cancellation wired before SQLite starts. */
internal suspend fun <T> cancellableCatalogRead(read: (CancellationSignal) -> T): T =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        continuation.resumeWith(runCatching {
            signal.throwIfCanceled()
            read(signal)
        })
    }

/** Disposable location index, separate from hash-bound reading history. All calls require a worker. */
class LibraryCatalog(context: Context, name: String = "library.db", private val maxEntries: Int = MAX_ENTRIES) : LibraryTypeStore {
    init { require(maxEntries in 1..MAX_ENTRIES) }
    private var closed = false
    private val helper = object : SQLiteOpenHelper(context.applicationContext, name, null, 10,
        DatabaseErrorHandler { throw SQLiteDatabaseCorruptException("The library index is damaged.") }) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            db.rawQuery("PRAGMA journal_size_limit=1048576", null).use { check(it.moveToFirst()) }
            db.rawQuery("PRAGMA wal_autocheckpoint=256", null).use { check(it.moveToFirst()) }
        }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE ledger (id INTEGER PRIMARY KEY CHECK(id=1), documents INTEGER NOT NULL, locations INTEGER NOT NULL, revision INTEGER NOT NULL)")
            db.execSQL("INSERT INTO ledger VALUES(1,0,0,0)")
            db.execSQL("CREATE TABLE documents (id INTEGER PRIMARY KEY AUTOINCREMENT, hash TEXT UNIQUE, uri TEXT NOT NULL, title TEXT NOT NULL COLLATE NOCASE, category INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX library_title ON documents(category,title COLLATE NOCASE,id)")
            db.execSQL("""CREATE TABLE locations (uri TEXT PRIMARY KEY, document INTEGER NOT NULL REFERENCES documents(id) ON DELETE CASCADE,
                title TEXT NOT NULL, mime TEXT, bytes INTEGER NOT NULL CHECK(bytes>=-1), modified INTEGER NOT NULL,
                revision INTEGER NOT NULL, pinned INTEGER NOT NULL, stamp BLOB) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX library_locations ON locations(document,uri)")
            createSortIndexes(db)
            db.execSQL("CREATE TABLE roots (uri TEXT PRIMARY KEY, generation INTEGER NOT NULL, configured INTEGER NOT NULL) WITHOUT ROWID")
            db.execSQL("""CREATE TABLE membership (root TEXT NOT NULL REFERENCES roots(uri) ON DELETE CASCADE,
                uri TEXT NOT NULL REFERENCES locations(uri) ON DELETE CASCADE, generation INTEGER NOT NULL, checked INTEGER NOT NULL DEFAULT 0, expected_hash TEXT,
                PRIMARY KEY(root,uri)) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX library_membership_uri ON membership(uri)")
            db.execSQL("CREATE INDEX library_membership_generation ON membership(root,generation,uri)")
            createHierarchy(db)
            db.execSQL("CREATE TABLE configuration(id INTEGER PRIMARY KEY CHECK(id=1), hidden INTEGER NOT NULL, scan INTEGER NOT NULL)")
            db.execSQL("INSERT INTO configuration VALUES(1,0,0)")
            for (table in listOf("documents", "locations")) {
                db.execSQL("CREATE TRIGGER ${table}_insert AFTER INSERT ON $table BEGIN UPDATE ledger SET $table=$table+1 WHERE id=1; END")
                db.execSQL("CREATE TRIGGER ${table}_delete AFTER DELETE ON $table BEGIN UPDATE ledger SET $table=$table-1 WHERE id=1; END")
            }
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion in 1..9 && newVersion == 10)
            if (oldVersion < 9) createHierarchy(db)
            if (oldVersion < 7) db.execSQL("ALTER TABLE membership ADD COLUMN expected_hash TEXT")
            if (oldVersion == 1) {
                db.execSQL("ALTER TABLE documents ADD COLUMN category INTEGER NOT NULL DEFAULT 8")
                db.execSQL("ALTER TABLE locations ADD COLUMN stamp BLOB")
                db.execSQL("ALTER TABLE membership ADD COLUMN checked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE TABLE configuration(id INTEGER PRIMARY KEY CHECK(id=1), hidden INTEGER NOT NULL, scan INTEGER NOT NULL)")
                db.execSQL("INSERT INTO configuration VALUES(1,0,0)")
                db.execSQL("DROP INDEX library_title")
            } else if (oldVersion == 2) db.execSQL("ALTER TABLE configuration ADD COLUMN scan INTEGER NOT NULL DEFAULT 0")
            // v1/v2 issued scan IDs from the page ledger; v3 already owns an independent counter.
            if (oldVersion < 3) db.execSQL("UPDATE configuration SET scan=max(0,(SELECT revision FROM ledger WHERE id=1)," +
                "(SELECT coalesce(max(generation),0) FROM roots)) WHERE id=1")
            var changed = false
            var afterUri = ""
            while (true) {
                val batch = rows(db, "$LOCATION_SELECT WHERE l.uri>? ORDER BY l.uri LIMIT 128", afterUri)
                if (batch.isEmpty()) break
                val affected = HashSet<Long>()
                for (item in batch) {
                    if (!DocumentProbe.supportedRecord(item.title, item.mimeType) &&
                        !DocumentFormats.excludedName(item.title) && !DocumentFormats.excludedMime(item.mimeType)) {
                        db.delete("locations", "uri=?", arrayOf(item.uri))
                        affected.add(item.id)
                        changed = true
                    }
                    afterUri = item.uri
                }
                affected.forEach { repair(db, it) }
            }
            // Only the disposable index changes; reading history and physical files remain intact.
            db.execSQL("UPDATE configuration SET hidden=hidden&15 WHERE id=1")
            changed = reclassifyCategories(db) || changed
            if (oldVersion == 1) db.execSQL("CREATE INDEX library_title ON documents(category,title COLLATE NOCASE,id)")
            if (changed) nextRevision(db)
            createSortIndexes(db)
        }
        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            // Scope is app metadata, not a schema version: v10 rollback APKs can still open this DB.
            // The marker and all category/revision updates commit together or are retried together.
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS format_scope (id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL, ledger_revision INTEGER NOT NULL DEFAULT -1)")
                val currentLedger = scalar(db, "SELECT revision FROM ledger WHERE id=1")
                val scopeCurrent = scalar(db, "SELECT count(*) FROM format_scope WHERE id=1 AND revision=? AND ledger_revision=?",
                    FORMAT_SCOPE_REVISION.toString(), currentLedger.toString()) != 0L
                if (!scopeCurrent) {
                    if (reclassifyCategories(db)) nextRevision(db)
                    db.execSQL("INSERT OR REPLACE INTO format_scope(id,revision,ledger_revision) SELECT 1,?,revision FROM ledger WHERE id=1",
                        arrayOf<Any?>(FORMAT_SCOPE_REVISION))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        /** Bounded keyset walk; neither scope changes nor this helper delete persisted rows. */
        private fun reclassifyCategories(db: SQLiteDatabase): Boolean {
            var changed = false
            var after = 0L
            while (true) {
                val batch = rows(db, "$SELECT WHERE d.id>? ORDER BY d.id LIMIT 128", after.toString())
                if (batch.isEmpty()) break
                for (item in batch) {
                    val representative = supportedRepresentative(db, item.id, item) ?: item
                    val category = LibraryCategory.of(representative.title, representative.mimeType)
                    if (item.category != category || item.uri != representative.uri || item.title != representative.title) {
                        db.execSQL("UPDATE documents SET uri=?,title=?,category=? WHERE id=?",
                            arrayOf<Any?>(representative.uri, representative.title, category.code, item.id))
                        changed = true
                    }
                    after = item.id
                }
            }
            return changed
        }
        private fun createHierarchy(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE folder_scans(root TEXT NOT NULL REFERENCES roots(uri) ON DELETE CASCADE,
                generation INTEGER NOT NULL, uri TEXT NOT NULL, complete INTEGER NOT NULL,
                nodes INTEGER NOT NULL DEFAULT 0, links INTEGER NOT NULL DEFAULT 0, files INTEGER NOT NULL DEFAULT 0, differences INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(root,generation)) WITHOUT ROWID""")
            db.execSQL("""CREATE TABLE folders(root TEXT NOT NULL, generation INTEGER NOT NULL, uri TEXT NOT NULL, title TEXT,
                PRIMARY KEY(root,generation,uri), FOREIGN KEY(root,generation) REFERENCES folder_scans(root,generation) ON DELETE CASCADE) WITHOUT ROWID""")
            db.execSQL("""CREATE TABLE folder_links(root TEXT NOT NULL, generation INTEGER NOT NULL, parent TEXT NOT NULL, uri TEXT NOT NULL, title TEXT,
                PRIMARY KEY(root,generation,parent,uri),
                FOREIGN KEY(root,generation,parent) REFERENCES folders(root,generation,uri) ON DELETE CASCADE,
                FOREIGN KEY(root,generation,uri) REFERENCES folders(root,generation,uri) ON DELETE CASCADE) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX folder_links_child ON folder_links(root,generation,uri,parent)")
            db.execSQL("CREATE INDEX folder_links_order ON folder_links(root,generation,parent,title COLLATE NOCASE,uri)")
            db.execSQL("""CREATE TABLE folder_files(root TEXT NOT NULL, generation INTEGER NOT NULL, parent TEXT NOT NULL,
                uri TEXT NOT NULL, PRIMARY KEY(root,generation,parent,uri),
                FOREIGN KEY(root,generation,parent) REFERENCES folders(root,generation,uri) ON DELETE CASCADE) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX folder_files_location ON folder_files(uri)")
        }
        private fun createSortIndexes(db: SQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS library_name ON documents(title COLLATE NOCASE,id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS library_modified ON locations(modified,document)")
        }
        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Refusing destructive library downgrade")
    }.apply { setWriteAheadLoggingEnabled(true) }

    fun page(offset: Int, limit: Int): List<LibraryDocument> = pageSnapshot(offset, limit).rows
    fun pageSnapshot(offset: Int, limit: Int): LibraryPage = pageSnapshot(offset, limit, LibraryQuery())

    fun pageSnapshot(offset: Int, limit: Int, query: LibraryQuery, checkCancelled: () -> Unit = {}): LibraryPage =
        pageSnapshot(offset, limit, query, null, checkCancelled)

    internal suspend fun readPage(offset: Int, limit: Int, query: LibraryQuery, checkCancelled: () -> Unit): LibraryPage =
        cancellableCatalogRead { signal -> pageSnapshot(offset, limit, query, signal, checkCancelled) }

    /** Indexed groups remain stable while fuzzy matching filters bounded batches off the UI thread. */
    internal fun pageSnapshot(offset: Int, limit: Int, query: LibraryQuery, signal: CancellationSignal?,
        checkCancelled: () -> Unit): LibraryPage {
        require(offset >= 0 && offset <= MAX_ENTRIES && limit in 1..200)
        require(query.text.length <= 128)
        query.rootUri?.checkedUri()
        query.folderUri?.checkedUri()
        require(query.folderUri == null || query.rootUri != null)
        worker(); checkCancelled()
        val checked = query.copy(text = query.text.trim(), excluded = query.excluded.toSet())
        val title = if (checked.rootUri == null) "d.title" else "l.title"
        val order = when (checked.sort) {
            LibrarySort.TYPE -> "d.category,$title COLLATE NOCASE,d.id"
            LibrarySort.NAME_ASC -> "$title COLLATE NOCASE,d.id"
            LibrarySort.NAME_DESC -> "$title COLLATE NOCASE DESC,d.id DESC"
            LibrarySort.MODIFIED_DESC -> "l.modified DESC,l.document DESC"
        }
        val filter = buildList {
            add("d.category IN (0,1,2,3)")
            add(ELIGIBLE_LOCATION)
            checked.category?.let { add("d.category=${it.code}") }
            if (checked.excluded.isNotEmpty()) add("d.category NOT IN (${checked.excluded.joinToString { it.code.toString() }})")
        }.joinToString(" AND ").ifEmpty { "1" }
        val filterArgs = listOfNotNull(checked.rootUri, checked.folderUri).toTypedArray()
        val (generation, select) = synchronized(this) {
            checkCancelled()
            val db = database()
            val revision = scalar(db, "SELECT revision FROM ledger WHERE id=1", signal = signal)
            if (checked.excluded.containsAll(LibraryCategory.available)) {
                verifyGeneration(revision, signal)
                return LibraryPage(revision, emptyList())
            }
            val selection = pageSelect(db, checked, signal)
            if (checked.text.isEmpty()) {
                val nameSelect = if (offset == 0) openingNameSelect(checked) else null
                val sql = nameSelect ?: "$selection WHERE $filter ORDER BY $order"
                val result = rows(db, "$sql LIMIT ? OFFSET ?", *filterArgs, limit.toString(), offset.toString(), signal = signal)
                verifyGeneration(revision, signal)
                return LibraryPage(revision, result)
            }
            revision to selection
        }
        // Search never holds the catalog monitor while matching, so discovery can keep publishing.
        return synchronized(searchLock) {
            checkCancelled()
            if (search?.query != checked || search?.generation != generation) search = Search(checked, generation)
            val state = requireNotNull(search)
            var position = state.positions.lastOrNull { it.offset <= offset } ?: Position(0, null)
            var matched = position.offset
            val result = ArrayList<LibraryDocument>(limit)
            while (result.size < limit) {
                checkCancelled()
                val last = position.last
                val batch = synchronized(this) {
                    verifyGeneration(generation, signal)
                    val key = if (last == null) "" else when (checked.sort) {
                        LibrarySort.TYPE -> " AND (d.category,$title COLLATE NOCASE,d.id) > (?,?,?)"
                        LibrarySort.NAME_ASC -> " AND ($title COLLATE NOCASE,d.id) > (?,?)"
                        LibrarySort.NAME_DESC -> " AND ($title COLLATE NOCASE,d.id) < (?,?)"
                        LibrarySort.MODIFIED_DESC -> " AND (l.modified,l.document) < (?,?)"
                    }
                    val args = if (last == null) emptyArray() else when (checked.sort) {
                        LibrarySort.TYPE -> arrayOf(last.category.code.toString(), last.title, last.id.toString())
                        LibrarySort.NAME_ASC, LibrarySort.NAME_DESC -> arrayOf(last.title, last.id.toString())
                        LibrarySort.MODIFIED_DESC -> arrayOf(last.modifiedAt.toString(), last.id.toString())
                    }
                    rows(database(), "$select WHERE $filter$key ORDER BY $order LIMIT 128", *filterArgs, *args, signal = signal)
                }
                if (batch.isEmpty()) break
                val matches = matchingLocations(batch, checked.text, generation, checkCancelled, checked.rootUri, checked.folderUri, signal)
                var lastConsumed = batch.lastIndex
                for (i in batch.indices) {
                    val match = matches[i]
                    if (match != null) {
                        if (matched >= offset) result.add(match)
                        matched++
                    }
                    if (result.size == limit) {
                        lastConsumed = i
                        break
                    }
                }
                // A matching alias keeps its real name/date; the selected representative owns
                // ordering (global or root-local), including unknown dates sorting last.
                val item = batch[lastConsumed]
                position = Position(matched, Key(item.category, item.title, item.id, item.modifiedAt))
            }
            synchronized(this) { verifyGeneration(generation, signal) }
            // Fixed-size checkpoints avoid rescanning from row zero for normal forward paging.
            state.positions.removeAll { it.offset == position.offset }
            state.positions.add(position)
            state.positions.sortBy { it.offset }
            if (state.positions.size > 128) state.positions.removeAt(0)
            LibraryPage(generation, result)
        }
    }
    private fun openingNameSelect(query: LibraryQuery): String? {
        if (query.rootUri != null || query.category != null) return null
        val direction = when (query.sort) {
            LibrarySort.NAME_ASC -> "ASC"
            LibrarySort.NAME_DESC -> "DESC"
            else -> return null
        }
        val categories = LibraryCategory.available.filterNot { it in query.excluded }
        if (categories.size < 2) return null
        // Merge the ordered category ranges using library_title. The joined location supplies
        // the displayed title, while the catalog title determines the global order.
        val branches = categories.joinToString(" UNION ALL ") { "$NAME_SELECT WHERE d.category=${it.code} AND $ELIGIBLE_LOCATION" }
        return "$branches ORDER BY catalog_title COLLATE NOCASE $direction,d.id $direction"
    }

    private fun pageSelect(db: SQLiteDatabase, query: LibraryQuery, signal: CancellationSignal?): String {
        if (query.rootUri == null && query.sort == LibrarySort.MODIFIED_DESC &&
            query.category == null && query.excluded.isEmpty()) return MODIFIED_SELECT
        val root = query.rootUri ?: return SELECT
        val folder = query.folderUri
        // For broad scopes, the existing query can stop early in sort order. Probe only the
        // scoped membership indexes before choosing the bounded grouping plan for small scopes.
        return if (folder == null) {
            if (folderExists(db, ROOT_SCOPE_PROBE, root, signal = signal)) ROOT_SELECT else SMALL_ROOT_SELECT
        } else {
            if (folderExists(db, FOLDER_SCOPE_PROBE, root, folder, signal = signal)) FOLDER_SELECT else SMALL_FOLDER_SELECT
        }
    }

    /** Match alternate names without changing the canonical order or returning a document twice. */
    private fun matchingLocations(batch: List<LibraryDocument>, query: String, generation: Long,
        checkCancelled: () -> Unit, root: String?, folder: String?, signal: CancellationSignal?): Array<LibraryDocument?> {
        // Root queries must not match or open a name that exists only outside that root.
        val canonical = if (root == null) NativeFuzzy.matches(query, batch.map { it.title }, checkCancelled)
            else BooleanArray(batch.size)
        val matches = arrayOfNulls<LibraryDocument>(batch.size)
        val pending = LinkedHashMap<Long, Int>()
        for (i in batch.indices) {
            if (canonical[i]) matches[i] = batch[i] else pending[batch[i].id] = i
        }
        var after: LibraryDocument? = null
        while (pending.isNotEmpty()) {
            checkCancelled()
            val last = after
            val aliases = synchronized(this) {
                verifyGeneration(generation, signal)
                val key = if (last == null) "" else " AND (l.document,l.uri) > (?,?)"
                val args = pending.keys.map { it.toString() } + listOfNotNull(root, folder) +
                    if (last == null) emptyList() else listOf(last.id.toString(), last.uri)
                val locationFilter = when {
                    folder != null -> " AND EXISTS(SELECT 1 FROM folder_files fm JOIN folder_scans fs ON fs.root=fm.root AND fs.generation=fm.generation " +
                        "WHERE fm.uri=l.uri AND fm.root=? AND fm.parent=? AND fs.complete=1 " +
                        "AND EXISTS(SELECT 1 FROM membership live WHERE live.root=fm.root AND live.uri=l.uri))"
                    root != null -> " AND EXISTS(SELECT 1 FROM membership rm WHERE rm.uri=l.uri AND rm.root=?)"
                    else -> " AND l.uri<>d.uri"
                }
                val rows = rows(database(), "$LOCATION_SELECT WHERE l.document IN (${pending.keys.joinToString { "?" }})" +
                    "$locationFilter AND $ELIGIBLE_LOCATION$key ORDER BY l.document,l.uri LIMIT 128", *args.toTypedArray(), signal = signal)
                verifyGeneration(generation, signal)
                rows
            }
            checkCancelled()
            if (aliases.isEmpty()) break
            val selected = if (query.isEmpty()) BooleanArray(aliases.size) { true }
                else NativeFuzzy.matches(query, aliases.map { it.title }, checkCancelled)
            for (i in aliases.indices) {
                if (!selected[i]) continue
                val alias = aliases[i]
                val index = pending.remove(alias.id) ?: continue
                // Opening keeps the actual matching source. Primary label/date use the selected
                // representative; root queries chose that representative from their own membership.
                val representative = batch[index]
                matches[index] = alias.copy(representative = LibraryRepresentative(representative.title, representative.modifiedAt))
            }
            after = aliases.last()
        }
        return matches
    }
    private data class Key(val category: LibraryCategory, val title: String, val id: Long, val modifiedAt: Long)
    private data class Position(val offset: Int, val last: Key?)
    private data class Search(val query: LibraryQuery, val generation: Long, val positions: MutableList<Position> = ArrayList())
    private val searchLock = Any()
    private var search: Search? = null
    private fun verifyGeneration(expected: Long, signal: CancellationSignal?) {
        if (scalar(database(), "SELECT revision FROM ledger WHERE id=1", signal = signal) != expected)
            throw ConcurrentModificationException("Library changed while reading a page.")
    }
    @Synchronized override fun hiddenTypes(): Set<LibraryCategory> {
        val mask = scalar(database(), "SELECT hidden FROM configuration WHERE id=1").toInt()
        return LibraryCategory.available.filterTo(linkedSetOf()) { mask and (1 shl it.code) != 0 }
    }
    /** Filter preferences do not change the rows of any explicit LibraryQuery. */
    @Synchronized override fun setHiddenTypes(categories: Set<LibraryCategory>) = transaction { db ->
        val mask = categories.filter { it in LibraryCategory.available }.fold(0) { value, category -> value or (1 shl category.code) }
        if (scalar(db, "SELECT hidden FROM configuration WHERE id=1") != mask.toLong()) {
            db.execSQL("UPDATE configuration SET hidden=? WHERE id=1", arrayOf(mask))
        }
        Unit
    }
    @Synchronized fun count(): Int = scalar(database(), "SELECT documents FROM ledger WHERE id=1").toInt()
    @Synchronized fun get(id: Long): LibraryDocument? = rows(database(), "$SELECT WHERE d.id=?", id.toString()).firstOrNull()
    @Synchronized fun find(hash: String): LibraryDocument? = rows(database(), "$SELECT WHERE d.hash=?", checkedHash(hash)).firstOrNull()
    @Synchronized fun location(uri: String): LibraryDocument? = location(database(), uri.checkedUri())
    @Synchronized fun locationsForHash(hash: String, limit: Int = 16): List<String> {
        require(limit in 1..128)
        val db = database()
        val digest = checkedHash(hash)
        val select = "SELECT l.uri FROM locations l JOIN documents d ON d.id=l.document WHERE d.hash=?"
        // Prefer local files before spending the bounded admission window on provider aliases.
        val files = strings(db, "$select AND l.uri GLOB 'file:*' ORDER BY l.uri LIMIT ?", digest, limit.toString())
        return if (files.size == limit) files else files + strings(db,
            "$select AND l.uri NOT GLOB 'file:*' ORDER BY l.uri LIMIT ?", digest, (limit - files.size).toString())
    }
    @Synchronized fun pending(afterId: Long = 0, limit: Int = 128): List<LibraryDocument> {
        require(afterId >= 0 && limit in 1..128)
        return rows(database(), "$SELECT WHERE d.hash IS NULL AND d.id>? ORDER BY d.id LIMIT ?", afterId.toString(), limit.toString())
    }
    @Synchronized fun scanPending(root: String, generation: Long, afterUri: String = "", limit: Int = 128, verifiedOnly: Boolean = false): List<LibraryDocument> {
        require(limit in 1..128)
        val db = database()
        if (!currentScan(db, root, generation)) return emptyList()
        return rows(db, "$LOCATION_SELECT JOIN membership m ON m.uri=l.uri WHERE m.root=? AND m.generation=? AND m.uri>?${if (verifiedOnly) " AND m.checked=l.revision" else ""} ORDER BY m.uri LIMIT ?",
            root, generation.toString(), afterUri, limit.toString())
    }

    /** Probes commit together; a late result cannot replace a newer discovery or grant hash admission. */
    @Synchronized fun verifyBatch(documents: List<Pair<LibraryDocument, String?>>, root: String, generation: Long,
        onChanged: () -> Unit = {}): Int {
        require(documents.size <= 128)
        var changed = false
        val count = transaction { db ->
            if (!currentScan(db, root, generation)) return@transaction 0
            var accepted = 0
            for ((discovered, mime) in documents) {
                require(mime == null || mime.length <= 128 && '\u0000' !in mime)
                val current = location(db, discovered.uri) ?: continue
                if (current.id != discovered.id || current.revision != discovered.revision) continue
                val matched = db.update("membership", ContentValues().apply { put("checked", current.revision) },
                    "root=? AND uri=? AND generation=?", arrayOf(root, current.uri, generation.toString()))
                if (matched == 0) continue
                if (current.mimeType != mime) {
                    changed = true
                    val id = if (hasOtherLocation(db, current.id, current.uri)) newDocument(db, current.uri, current.title, mime = mime)
                    else {
                        db.execSQL("UPDATE documents SET hash=NULL,category=? WHERE id=?",
                            arrayOf<Any?>(LibraryCategory.of(current.title, mime).code, current.id))
                        current.id
                    }
                    val revision = nextRevision(db)
                    db.execSQL("UPDATE locations SET document=?,mime=?,revision=? WHERE uri=?",
                        arrayOf<Any?>(id, mime, revision, current.uri))
                    db.execSQL("UPDATE membership SET checked=? WHERE root=? AND uri=? AND generation=?",
                        arrayOf<Any?>(revision, root, current.uri, generation))
                    if (id != current.id) repair(db, current.id)
                }
                accepted++
            }
            accepted
        }
        if (changed) onChanged()
        return count
    }
    fun verified(document: LibraryDocument, root: String, generation: Long): Boolean =
        verifyBatch(listOf(document to document.mimeType), root, generation) == 1

    fun discover(file: LibraryFile, root: String? = null, generation: Long? = null): LibraryDocument? =
        discoverBatch(listOf(file), root, generation).firstOrNull()

    /** Returns no rows for a superseded scan; each transaction admits at most 128 locations. */
    fun discoverBatch(files: List<LibraryFile>, root: String? = null, generation: Long? = null,
        provisional: Boolean = false, onChanged: () -> Unit = {}): List<LibraryDocument> {
        val rows = ArrayList<LibraryDocument>()
        storeDiscovery(files, root, generation, provisional, onChanged, rows)
        return rows
    }

    /** A successfully prepared open can preserve an already recorded stamp for matching bytes. */
    internal fun discoverOpened(file: LibraryFile, hash: String): LibraryDocument? {
        val rows = ArrayList<LibraryDocument>(1)
        storeDiscovery(listOf(file), null, null, false, {}, rows, openedHash = checkedHash(hash))
        return rows.firstOrNull()
    }

    /** The scanner consumes only the count. Avoid rereading and decoding every committed location. */
    internal fun recordScanBatch(files: List<LibraryFile>, root: String, generation: Long,
        provisional: Boolean = false, onChanged: () -> Unit = {}): Int =
        storeDiscovery(files, root, generation, provisional, onChanged, null)

    @Synchronized private fun storeDiscovery(files: List<LibraryFile>, root: String?, generation: Long?,
        provisional: Boolean, onChanged: () -> Unit, rows: MutableList<LibraryDocument>?, openedHash: String? = null): Int {
        require(files.size <= 128 && (root == null) == (generation == null))
        val checked = files.mapNotNull { supplied ->
            supplied.checked().takeIf { DocumentProbe.supportedRecord(it.title, it.mimeType) }
        }
        var metadataChanged = false
        val count = transaction { db ->
            if (root != null && !currentScan(db, root, requireNotNull(generation))) return@transaction 0
            for (supplied in checked) {
                val previous = location(db, supplied.uri)
                val file = when {
                    openedHash != null -> {
                        // Keep the prior stamp only for the same prepared bytes. The scanner still
                        // checks it against the live file before reusing that hash.
                        val stamp = previous?.takeIf { it.hash == openedHash && it.title == supplied.title &&
                            it.mimeType == supplied.mimeType && it.sizeBytes == supplied.sizeBytes }?.stamp
                        supplied.copy(modifiedAt = previous?.modifiedAt ?: 0, stamp = stamp)
                    }
                    provisional && root != null && previous != null && supplied.title == previous.title &&
                        supplied.sizeBytes == previous.sizeBytes && supplied.modifiedAt == previous.modifiedAt &&
                        supplied.stamp == previous.stamp -> supplied.copy(mimeType = previous.mimeType)
                    else -> supplied
                }
                val changed = previous == null || previous.title != file.title || previous.mimeType != file.mimeType ||
                    previous.sizeBytes != file.sizeBytes || previous.modifiedAt != file.modifiedAt || previous.stamp != file.stamp
                if (changed) {
                    metadataChanged = true
                    if (previous == null) check(scalar(db, "SELECT locations FROM ledger WHERE id=1") < maxEntries) { "Library limit reached." }
                    val id = if (previous != null && !hasOtherLocation(db, previous.id, previous.uri)) {
                        db.execSQL("UPDATE documents SET hash=NULL,title=?,category=? WHERE id=?", arrayOf<Any?>(file.title, LibraryCategory.of(file.title, file.mimeType).code, previous.id))
                        previous.id
                    } else newDocument(db, file.uri, file.title, mime = file.mimeType)
                    val values = ContentValues().apply {
                        put("document", id); put("title", file.title); put("mime", file.mimeType); put("bytes", file.sizeBytes)
                        put("modified", file.modifiedAt); put("revision", nextRevision(db)); put("stamp", file.stamp?.encode())
                    }
                    if (previous == null) {
                        values.put("uri", file.uri); values.put("pinned", if (root == null) 1 else 0)
                        db.insertOrThrow("locations", null, values)
                    } else db.update("locations", values, "uri=?", arrayOf(file.uri))
                    if (previous != null && previous.id != id) repair(db, previous.id)
                }
                if (root == null) db.execSQL("UPDATE locations SET pinned=1 WHERE uri=?", arrayOf<Any?>(file.uri))
                else {
                    if (!changed && scalar(db, "SELECT count(*) FROM membership WHERE root=? AND uri=?", root, file.uri) == 0L) {
                        // Root-filtered pages changed even when the existing location metadata did not.
                        metadataChanged = true
                        db.execSQL("UPDATE locations SET revision=? WHERE uri=?", arrayOf<Any?>(nextRevision(db), file.uri))
                    }
                    db.execSQL("INSERT OR REPLACE INTO membership(root,uri,generation) VALUES(?,?,?)", arrayOf<Any?>(root, file.uri, generation))
                    recordFileParent(db, root, requireNotNull(generation), file)
                }
                rows?.add(requireNotNull(location(db, file.uri)))
            }
            checked.size
        }
        if (metadataChanged) onChanged()
        return count
    }

    /** Reuse a subtype only after the same bytes were read again; metadata alone is not proof. */
    @Synchronized fun rediscoverKnown(previous: LibraryDocument, metadata: LibraryFile, hash: String,
        root: String, generation: Long): LibraryDocument? {
        val file = metadata.copy(mimeType = previous.mimeType).checked()
        val digest = checkedHash(hash)
        require(file.uri == previous.uri)
        return transaction { db ->
            if (previous.hash != digest || !currentScan(db, root, generation)) return@transaction null
            val current = location(db, file.uri) ?: return@transaction null
            if (current.id != previous.id || current.revision != previous.revision || current.hash != digest)
                return@transaction null
            if (current.title != file.title || current.sizeBytes != file.sizeBytes ||
                current.modifiedAt != file.modifiedAt || current.stamp != file.stamp ||
                scalar(db, "SELECT count(*) FROM membership WHERE root=? AND uri=?", root, file.uri) == 0L) {
                db.update("locations", ContentValues().apply {
                    put("title", file.title); put("bytes", file.sizeBytes); put("modified", file.modifiedAt)
                    put("stamp", file.stamp?.encode()); put("revision", nextRevision(db))
                }, "uri=?", arrayOf(file.uri))
                repair(db, current.id)
            }
            db.execSQL("INSERT OR REPLACE INTO membership(root,uri,generation,expected_hash) VALUES(?,?,?,?)",
                arrayOf<Any?>(root, file.uri, generation, digest))
            recordFileParent(db, root, generation, file)
            requireNotNull(location(db, file.uri))
        }
    }

    @Synchronized fun expectedScanHash(document: LibraryDocument, root: String, generation: Long): String? {
        val db = database()
        if (!currentScan(db, root, generation)) return null
        return db.rawQuery("SELECT m.expected_hash FROM membership m JOIN locations l ON l.uri=m.uri " +
            "WHERE m.root=? AND m.generation=? AND m.uri=? AND l.document=? AND l.revision=? AND m.checked=l.revision",
            arrayOf(root, generation.toString(), document.uri, document.id.toString(), document.revision.toString())).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    /** The discovery token prevents late digests from attaching to replaced files or newer scans. */
    @Synchronized fun resolve(discovered: LibraryDocument, hash: String, root: String? = null, generation: Long? = null,
        mime: String? = discovered.mimeType): LibraryDocument? {
        require((root == null) == (generation == null))
        require(mime == null || mime.length <= 128 && '\u0000' !in mime)
        val digest = checkedHash(hash)
        return transaction { db ->
            if (root != null && (!currentScan(db, root, requireNotNull(generation)) ||
                scalar(db, "SELECT count(*) FROM membership WHERE root=? AND uri=? AND generation=?", root, discovered.uri, generation.toString()) == 0L))
                return@transaction null
            val current = location(db, discovered.uri) ?: return@transaction null
            if (current.id != discovered.id || current.revision != discovered.revision) return@transaction null
            if (current.hash != null && current.hash != discovered.hash && current.hash != digest) return@transaction null
            if (current.hash == digest && current.mimeType == mime) return@transaction current
            val revision = nextRevision(db)
            val existing = rows(db, "$SELECT WHERE d.hash=?", digest).firstOrNull()
            val id = existing?.id ?: if (current.hash == null || !hasOtherLocation(db, current.id, current.uri)) {
                db.execSQL("UPDATE documents SET hash=? WHERE id=?", arrayOf<Any?>(digest, current.id)); current.id
            } else newDocument(db, current.uri, current.title, digest, mime)
            val values = ContentValues().apply {
                put("document", id); put("mime", mime)
                if (current.hash != null || current.mimeType != mime) put("revision", revision)
            }
            db.update("locations", values, "uri=?", arrayOf(current.uri))
            if (id != current.id) repair(db, current.id)
            if (id != current.id || current.mimeType != mime) repair(db, id)
            requireNotNull(location(db, current.uri))
        }
    }

    @Synchronized fun invalidate(document: LibraryDocument): Boolean = transaction { db ->
        val current = location(db, document.uri) ?: return@transaction false
        if (current.id != document.id || current.revision != document.revision) return@transaction false
        val id = if (hasOtherLocation(db, current.id, current.uri)) newDocument(db, current.uri, current.title, mime = current.mimeType)
        else { db.execSQL("UPDATE documents SET hash=NULL WHERE id=?", arrayOf<Any?>(current.id)); current.id }
        db.execSQL("UPDATE locations SET document=?,bytes=-1,modified=0,stamp=NULL,revision=? WHERE uri=?",
            arrayOf<Any?>(id, nextRevision(db), current.uri))
        if (id != current.id) repair(db, current.id)
        true
    }
    /** Scope changes hide rows without deleting their hashes, locations or original documents. */
    @Synchronized fun excludeFormat(document: LibraryDocument, detectedMime: String? = null): Boolean = transaction { db ->
        val current = location(db, document.uri) ?: return@transaction false
        if (current.id != document.id || current.revision != document.revision) return@transaction false
        val mime = detectedMime ?: current.mimeType
        if (!DocumentFormats.excludedName(current.title) && !DocumentFormats.excludedMime(mime)) return@transaction false
        if (current.category == LibraryCategory.OTHER && current.mimeType == mime) return@transaction false
        db.execSQL("UPDATE locations SET mime=?,revision=? WHERE uri=?", arrayOf<Any?>(mime, nextRevision(db), current.uri))
        repair(db, current.id)
        true
    }
    @Synchronized fun removeLocation(uri: String, expectedHash: String? = null): Boolean = transaction { db ->
        val digest = expectedHash?.let(::checkedHash)
        val current = location(db, uri.checkedUri()) ?: return@transaction false
        if (digest != null && current.hash != digest) return@transaction false
        remove(db, uri, current.id); true
    }
    @Synchronized fun removeLocation(document: LibraryDocument): Boolean = transaction { db ->
        val current = location(db, document.uri.checkedUri()) ?: return@transaction false
        if (current.id != document.id || current.revision != document.revision) return@transaction false
        remove(db, current.uri, current.id); true
    }
    @Synchronized fun roots(): List<String> = strings(database(), "SELECT uri FROM roots WHERE configured=1 ORDER BY uri")
    @Synchronized fun knownRoots(): List<String> = strings(database(),
        "SELECT uri FROM roots r WHERE configured=1 OR EXISTS(SELECT 1 FROM membership m WHERE m.root=r.uri) ORDER BY uri")
    /** Grant availability is checked by the caller; counting never opens a provider or document. */
    @Synchronized fun rootSummaries(): List<LibraryRoot> = database().rawQuery(
        "SELECT r.uri,r.configured,count(DISTINCT d.id) FROM roots r " +
            "LEFT JOIN membership m ON m.root=r.uri LEFT JOIN locations l ON l.uri=m.uri " +
            "LEFT JOIN documents d ON d.id=l.document AND d.category IN (0,1,2,3) AND $ELIGIBLE_LOCATION " +
            "WHERE r.configured=1 OR EXISTS(SELECT 1 FROM membership known WHERE known.root=r.uri) " +
            "GROUP BY r.uri,r.configured ORDER BY r.uri", null).use { cursor ->
        buildList { while (cursor.moveToNext()) add(LibraryRoot(cursor.getString(0), cursor.getInt(1) != 0, cursor.getLong(2))) }
    }.map { it.copy(hierarchy = folderSnapshot(database(), it.uri)) }
    @Synchronized fun addRoot(root: String) = transaction { db ->
        ensureRoot(db, root.checkedUri())
        db.execSQL("UPDATE roots SET configured=1 WHERE uri=?", arrayOf<Any?>(root))
    }
    /** Starts staging one observed hierarchy; a previous complete snapshot remains readable. */
    @Synchronized fun beginFolderScan(root: String, generation: Long, folderUri: String, displayName: String?): Boolean = transaction { db ->
        if (!currentScan(db, root.checkedUri(), generation)) return@transaction false
        folderUri.checkedUri()
        val name = displayName?.takeScalarSafe(256)?.takeIf { it.isNotBlank() }
        require(name == null || '\u0000' !in name)
        db.delete("folder_scans", "root=? AND complete=0", arrayOf(root))
        db.execSQL("INSERT INTO folder_scans(root,generation,uri,complete) VALUES(?,?,?,0)", arrayOf<Any?>(root, generation, folderUri))
        db.execSQL("INSERT INTO folders(root,generation,uri,title) VALUES(?,?,?,?)", arrayOf<Any?>(root, generation, folderUri, name))
        val previous = folderSnapshot(db, root)
        val same = previous != null && previous.rootFolderUri == folderUri && previous.rootDisplayName == name
        db.execSQL("UPDATE folder_scans SET nodes=1,differences=? WHERE root=? AND generation=?",
            arrayOf<Any?>(if (same) 0 else 1, root, generation))
        true
    }

    /** Observed edges may share a child identity; a provider's graph is not assumed to be a tree. */
    @Synchronized fun recordFolders(root: String, generation: Long, values: List<LibraryFolderObservation>): Boolean = transaction { db ->
        require(values.size <= 128)
        val scanGeneration = generation.toString()
        if (!currentScan(db, root.checkedUri(), generation) ||
            scalar(db, "SELECT count(*) FROM folder_scans WHERE root=? AND generation=? AND complete=0", root, scanGeneration) == 0L)
            return@transaction false
        if (values.isEmpty()) return@transaction true
        val previous = folderSnapshot(db, root)?.generation?.toString() ?: "0"
        var addedNodes = 0
        var addedLinks = 0
        var differenceDelta = 0
        for (value in values) {
            value.parentUri.checkedUri(); value.uri.checkedUri()
            val title = value.displayName?.takeScalarSafe(256)?.takeIf { it.isNotBlank() }
            require(title == null || '\u0000' !in title)
            require(scalar(db, "SELECT count(*) FROM folders WHERE root=? AND generation=? AND uri=?", root, scanGeneration, value.parentUri) == 1L)
            val newNode = !folderExists(db, "SELECT 1 FROM folders WHERE root=? AND generation=? AND uri=?", root, scanGeneration, value.uri)
            if (newNode) {
                addedNodes++
                // Non-root labels belong to observed parent edges, not first traversal order.
                db.execSQL("INSERT INTO folders(root,generation,uri,title) VALUES(?,?,?,?)", arrayOf<Any?>(root, generation, value.uri, null))
                if (!folderExists(db, "SELECT 1 FROM folders WHERE root=? AND generation=? AND uri=?", root, previous, value.uri)) differenceDelta++
            }
            val newLink = !folderExists(db, "SELECT 1 FROM folder_links WHERE root=? AND generation=? AND parent=? AND uri=?",
                root, scanGeneration, value.parentUri, value.uri)
            if (newLink) addedLinks++
            else if (!folderExists(db, "SELECT 1 FROM folder_links a JOIN folder_links b ON b.root=a.root AND b.generation=? " +
                    "AND b.parent=a.parent AND b.uri=a.uri AND b.title IS a.title WHERE a.root=? AND a.generation=? AND a.parent=? AND a.uri=?",
                    previous, root, scanGeneration, value.parentUri, value.uri)) differenceDelta--
            if (!folderTitleExists(db, "SELECT 1 FROM folder_links WHERE root=? AND generation=? AND parent=? AND uri=?",
                    title, root, previous, value.parentUri, value.uri)) differenceDelta++
            db.execSQL("INSERT OR REPLACE INTO folder_links(root,generation,parent,uri,title) VALUES(?,?,?,?,?)",
                arrayOf<Any?>(root, generation, value.parentUri, value.uri, title))
        }
        db.execSQL("UPDATE folder_scans SET nodes=nodes+?,links=links+?,differences=differences+? WHERE root=? AND generation=?",
            arrayOf<Any?>(addedNodes, addedLinks, differenceDelta, root, generation))
        true
    }

    private fun recordFileParent(db: SQLiteDatabase, root: String, generation: Long, file: LibraryFile) {
        val parent = file.parentUri ?: return
        parent.checkedUri()
        // Only this scan's observed directory can own the file; no URI-prefix inference.
        require(scalar(db, "SELECT count(*) FROM folders f JOIN folder_scans s ON s.root=f.root AND s.generation=f.generation " +
            "WHERE f.root=? AND f.generation=? AND f.uri=? AND s.complete=0", root, generation.toString(), parent) == 1L)
        if (!folderExists(db, "SELECT 1 FROM folder_files WHERE root=? AND generation=? AND parent=? AND uri=?",
                root, generation.toString(), parent, file.uri)) {
            db.execSQL("INSERT INTO folder_files(root,generation,parent,uri) VALUES(?,?,?,?)",
                arrayOf<Any?>(root, generation, parent, file.uri))
            db.execSQL("""UPDATE folder_scans SET files=files+1, differences=differences+NOT EXISTS (
                SELECT 1 FROM folder_files WHERE root=? AND generation=COALESCE((
                    SELECT s.generation $COMPLETE_FOLDER_FROM
                ),0) AND parent=? AND uri=?
            ) WHERE root=? AND generation=?""", arrayOf<Any?>(root, root, parent, file.uri, root, generation))
        }
    }

    private fun folderExists(db: SQLiteDatabase, sql: String, vararg args: String,
        signal: CancellationSignal? = null): Boolean = db.rawQuery(sql, args, signal).use { it.moveToFirst() }

    private fun folderTitleExists(db: SQLiteDatabase, sql: String, title: String?, vararg args: String): Boolean =
        if (title == null) folderExists(db, "$sql AND title IS NULL", *args)
        else folderExists(db, "$sql AND title IS ?", *args, title)

    @Synchronized fun folderSnapshot(root: String, signal: CancellationSignal? = null): LibraryFolderSnapshot? {
        signal?.throwIfCanceled()
        return folderSnapshot(database(), root.checkedUri(), signal)
    }
    private fun folderSnapshot(db: SQLiteDatabase, root: String, signal: CancellationSignal? = null): LibraryFolderSnapshot? = db.rawQuery(
        "SELECT s.generation,s.uri,f.title,r.generation $COMPLETE_FOLDER_FROM",
        arrayOf(root), signal).use { cursor ->
        if (!cursor.moveToFirst()) null else LibraryFolderSnapshot(root, cursor.getLong(0), cursor.getString(1), cursor.getString(2),
            if (cursor.getLong(0) == cursor.getLong(3)) LibraryHierarchyState.CURRENT else LibraryHierarchyState.PREVIOUS_COMPLETE)
    }

    /** Observed topology is stable until promotion; document rows still join current eligible locations. */
    // folder_files deliberately has no locations FK: pruning/invalidation must not mutate an old
    // observed parent snapshot. A missing live location is nevertheless neither displayed nor opened.
    /** A bounded immediate-child page. Unknown old indexes return UNAVAILABLE, never a fabricated empty live folder. */
    @Synchronized fun folderChildren(root: String, parent: String, offset: Int = 0, limit: Int = 48,
        signal: CancellationSignal? = null): LibraryFolderPage {
        signal?.throwIfCanceled()
        require(offset in 0..MAX_ENTRIES && limit in 1..200)
        root.checkedUri(); parent.checkedUri()
        val db = database()
        val snapshot = folderSnapshot(db, root, signal) ?: return LibraryFolderPage(null, false, emptyList(), false)
        val known = folderExists(db, "SELECT 1 FROM folders WHERE root=? AND generation=? AND uri=?",
            root, snapshot.generation.toString(), parent, signal = signal)
        val entries = db.rawQuery("SELECT uri,title FROM folder_links branch WHERE root=?1 AND generation=?2 AND parent=?3 AND $HAS_DOCUMENT " +
            "ORDER BY title COLLATE NOCASE,uri LIMIT ? OFFSET ?",
            arrayOf(root, snapshot.generation.toString(), parent, (limit + 1).toString(), offset.toString()), signal).use { cursor ->
            buildList { while (cursor.moveToNext()) add(LibraryFolderEntry(LibraryFolderKey(root, parent, cursor.getString(0)), cursor.getString(1), snapshot.generation)) }
        }
        return LibraryFolderPage(snapshot, known, entries.take(limit), entries.size > limit)
    }

    /** Resolve an actually observed child key in the same indexed order used by child pages. */
    @Synchronized fun folderChildOffset(path: LibraryFolderPath, key: LibraryFolderKey, signal: CancellationSignal? = null): Int? {
        signal?.throwIfCanceled()
        if (key.rootUri != path.snapshot.rootUri || key.parentUri != path.segments.lastOrNull()?.uri) return null
        val current = folderPath(key.rootUri, path.segments.map { it.uri }, signal) ?: return null
        if (current.snapshot.generation != path.snapshot.generation) return null
        val db = database()
        val args = arrayOf(key.rootUri, current.snapshot.generation.toString(), key.parentUri)
        val before = "(branch.title IS NULL AND target.title IS NOT NULL OR " +
            "branch.title COLLATE NOCASE < target.title OR " +
            "branch.title COLLATE NOCASE IS target.title AND branch.uri < target.uri)"
        // A missing anchor returns no row. Count only eligible siblings that precede it.
        return db.rawQuery("SELECT (SELECT count(*) FROM folder_links branch WHERE branch.root=?1 " +
            "AND branch.generation=?2 AND branch.parent=?3 AND $before AND $HAS_DOCUMENT) " +
            "FROM folder_links target WHERE target.root=?1 AND target.generation=?2 AND target.parent=?3 " +
            "AND target.uri=?4 AND " + hasDocumentBelow("target.uri"), args + key.uri.checkedUri(), signal).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else null
        }
    }

    /** Validate a caller's actual visited path; no unique-parent rule or URI parsing is used for Back. */
    @Synchronized fun folderPath(root: String, visited: List<String>, signal: CancellationSignal? = null): LibraryFolderPath? {
        signal?.throwIfCanceled()
        require(visited.size <= 65)
        val db = database(); val snapshot = folderSnapshot(db, root.checkedUri(), signal) ?: return null
        if (visited.isEmpty() || visited.first() != snapshot.rootFolderUri || visited.distinct().size != visited.size) return null
        // One live descendant check also qualifies every ancestor along the validated edges.
        if (visited.size > 1 && !folderExists(db, "SELECT 1 WHERE " + hasDocumentBelow("?3"),
                root, snapshot.generation.toString(), visited.last().checkedUri(), signal = signal)) return null
        val segments = arrayListOf(LibraryFolderSegment(snapshot.rootFolderUri, snapshot.rootDisplayName))
        for (index in 1 until visited.size) {
            val parent = visited[index - 1].checkedUri(); val child = visited[index].checkedUri()
            val segment = db.rawQuery("SELECT title FROM folder_links WHERE root=? AND generation=? AND parent=? AND uri=?",
                arrayOf(root, snapshot.generation.toString(), parent, child), signal).use { cursor ->
                if (cursor.moveToFirst()) LibraryFolderSegment(child, cursor.getString(0)) else null
            } ?: return null
            segments += segment
        }
        return LibraryFolderPath(snapshot, segments)
    }

    private fun finishFolderScan(root: String, generation: Long, signal: CancellationSignal?, onChanged: () -> Unit): Boolean {
        signal?.throwIfCanceled()
        var changed = false
        val accepted = synchronized(this) { transaction { db ->
            if (!currentScan(db, root, generation)) return@transaction false
            // Legacy callers do not have hierarchy staging; retain their existing root-only semantics.
            if (scalar(db, "SELECT count(*) FROM folder_scans WHERE root=? AND generation=? AND complete=0", root, generation.toString()) == 0L)
                return@transaction true
            val previous = folderSnapshot(db, root)
            // Bounded discovery batches compare indexed identities/labels and count unique edges.
            // Equal counts plus no differing new entry also detect removed old entries, without a
            // whole-snapshot EXCEPT scan at publication. Old-snapshot cascade cleanup remains here.
            changed = previous == null || !folderExists(db,
                "SELECT 1 FROM folder_scans a JOIN folder_scans b ON b.root=a.root AND b.generation=? " +
                    "WHERE a.root=? AND a.generation=? AND a.differences=0 AND a.nodes=b.nodes AND a.links=b.links AND a.files=b.files",
                previous.generation.toString(), root, generation.toString())
            signal?.throwIfCanceled()
            db.execSQL("UPDATE folder_scans SET complete=1 WHERE root=? AND generation=?", arrayOf<Any?>(root, generation))
            db.delete("folder_scans", "root=? AND generation<>?", arrayOf(root, generation.toString()))
            if (changed) nextRevision(db)
            true
        } }
        if (changed) onChanged()
        return accepted
    }

    @Synchronized fun beginScan(root: String): Long = transaction { db ->
        ensureRoot(db, root.checkedUri())
        nextScan(db, root)
    }

    /** Call only after a complete traversal. Locations still indexed by other roots survive. */
    fun finishScan(root: String, generation: Long, signal: CancellationSignal? = null, onChanged: () -> Unit = {}): Boolean {
        if (!prune(root, generation, false, signal, onChanged)) return false
        return finishFolderScan(root, generation, signal, onChanged)
    }
    fun removeRoot(root: String, signal: CancellationSignal? = null): Boolean {
        val generation = synchronized(this) {
            transaction { db ->
                if (scalar(db, "SELECT count(*) FROM roots WHERE uri=?", root.checkedUri()) == 0L) return@transaction null
                val next = nextScan(db, root)
                db.execSQL("UPDATE roots SET configured=0 WHERE uri=?", arrayOf<Any?>(root))
                next
            }
        } ?: return false
        return prune(root, generation, true, signal)
    }
    private fun prune(root: String, generation: Long, removeRoot: Boolean, signal: CancellationSignal?, onChanged: () -> Unit = {}): Boolean {
        val orphan = "SELECT count(*) FROM locations WHERE uri=?" + (if (removeRoot) " AND pinned=0" else "") +
            " AND NOT EXISTS(SELECT 1 FROM membership WHERE membership.uri=locations.uri)"
        while (true) {
            signal?.throwIfCanceled()
            var changed = false
            val remaining = synchronized(this) {
                transaction { db ->
                    if (!currentScan(db, root, generation)) return@transaction -1
                    val uris = strings(db, "SELECT uri FROM membership WHERE root=? AND generation<? ORDER BY generation,uri LIMIT 128", root, generation.toString())
                    if (uris.isNotEmpty()) { nextRevision(db); changed = true }
                    for (uri in uris) {
                        db.delete("membership", "root=? AND uri=?", arrayOf(root, uri))
                        if (scalar(db, orphan, uri) != 0L)
                            location(db, uri)?.let {
                                if (removeRoot || !DocumentFormats.excludedName(it.title) && !DocumentFormats.excludedMime(it.mimeType)) {
                                    remove(db, uri, it.id); changed = true
                                }
                            }
                    }
                    if (uris.isEmpty() && removeRoot) db.delete("roots", "uri=? AND generation=?", arrayOf(root, generation.toString()))
                    uris.size
                }
            }
            if (changed) onChanged()
            if (remaining <= 0) return remaining == 0
        }
    }

    @Synchronized override fun close() { worker(); closed = true; helper.close() }
    private fun database(): SQLiteDatabase { worker(); check(!closed) { "Library catalog is closed." }; return helper.writableDatabase }
    private inline fun <T> transaction(action: (SQLiteDatabase) -> T): T {
        val db = database(); db.beginTransaction()
        try {
            val result = action(db)
            // Every runtime write commits its ledger watermark with the data. Rollback APKs do
            // not know this marker, so their later ledger changes force a scope pass on reopen.
            db.execSQL("UPDATE format_scope SET ledger_revision=(SELECT revision FROM ledger WHERE id=1) WHERE id=1")
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }
    private fun newDocument(db: SQLiteDatabase, uri: String, title: String, hash: String? = null, mime: String? = null) =
        db.insertOrThrow("documents", null, ContentValues().apply { put("hash", hash); put("uri", uri); put("title", title); put("category", LibraryCategory.of(title, mime).code) })
    private fun hasOtherLocation(db: SQLiteDatabase, id: Long, uri: String) =
        scalar(db, "SELECT EXISTS(SELECT 1 FROM locations WHERE document=? AND uri<>? LIMIT 1)", id.toString(), uri) != 0L
    private fun remove(db: SQLiteDatabase, uri: String, id: Long) {
        if (db.delete("locations", "uri=?", arrayOf(uri)) > 0) { nextRevision(db); repair(db, id) }
    }
    /** Keep an eligible canonical location; otherwise choose the first eligible alias in bounded batches. */
    private fun supportedRepresentative(db: SQLiteDatabase, id: Long, current: LibraryDocument?): LibraryDocument? {
        if (current != null && DocumentProbe.supportedRecord(current.title, current.mimeType)) return current
        var first: LibraryDocument? = current
        var after = ""
        while (true) {
            val batch = rows(db, "$LOCATION_SELECT WHERE d.id=? AND l.uri>? ORDER BY l.uri LIMIT 128", id.toString(), after)
            if (batch.isEmpty()) return first
            if (first == null) first = batch.first()
            batch.firstOrNull { DocumentProbe.supportedRecord(it.title, it.mimeType) }?.let { return it }
            after = batch.last().uri
        }
    }
    private fun repair(db: SQLiteDatabase, id: Long) {
        val current = rows(db, "$SELECT WHERE d.id=? AND l.document=d.id", id.toString()).firstOrNull()
        val replacement = supportedRepresentative(db, id, current)
        if (replacement == null) db.delete("documents", "id=?", arrayOf(id.toString()))
        else db.execSQL("UPDATE documents SET uri=?,title=?,category=? WHERE id=?", arrayOf<Any?>(replacement.uri, replacement.title, LibraryCategory.of(replacement.title, replacement.mimeType).code, id))
    }
    private fun ensureRoot(db: SQLiteDatabase, root: String) {
        if (scalar(db, "SELECT count(*) FROM roots WHERE uri=?", root) == 0L) {
            check(scalar(db, "SELECT count(*) FROM roots") < 256) { "Library folder limit reached." }
            db.execSQL("INSERT INTO roots(uri,generation,configured) VALUES(?,0,0)", arrayOf<Any?>(root))
        }
    }
    private fun nextScan(db: SQLiteDatabase, root: String): Long {
        val previous = scalar(db, "SELECT scan FROM configuration WHERE id=1")
        check(previous < Long.MAX_VALUE) { "Library scan generation limit reached." }
        val generation = previous + 1
        db.execSQL("UPDATE configuration SET scan=? WHERE id=1", arrayOf(generation))
        db.execSQL("UPDATE roots SET generation=? WHERE uri=?", arrayOf<Any?>(generation, root))
        return generation
    }
    private fun currentScan(db: SQLiteDatabase, root: String, generation: Long): Boolean =
        generation > 0 && scalar(db, "SELECT count(*) FROM roots WHERE uri=? AND generation=?", root, generation.toString()) != 0L
    private fun nextRevision(db: SQLiteDatabase): Long {
        val previous = scalar(db, "SELECT revision FROM ledger WHERE id=1")
        check(previous < Long.MAX_VALUE) { "Library revision limit reached." }
        db.execSQL("UPDATE ledger SET revision=revision+1 WHERE id=1")
        return previous + 1
    }
    private fun location(db: SQLiteDatabase, uri: String) = rows(db, "$LOCATION_SELECT WHERE l.uri=?", uri).firstOrNull()
    private fun rows(db: SQLiteDatabase, sql: String, vararg args: String,
        signal: CancellationSignal? = null): List<LibraryDocument> =
        db.rawQuery(sql, args, signal).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.document()) } }
    private fun strings(db: SQLiteDatabase, sql: String, vararg args: String): List<String> =
        db.rawQuery(sql, args).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    private fun scalar(db: SQLiteDatabase, sql: String, vararg args: String, signal: CancellationSignal? = null): Long =
        db.rawQuery(sql, args, signal).use { check(it.moveToFirst()); it.getLong(0) }
    private fun Cursor.document(offset: Int = 0) = LibraryDocument(getLong(offset), getString(offset + 1), getString(offset + 2),
        getString(offset + 3), getLong(offset + 4), getString(offset + 5), getLong(offset + 6), getLong(offset + 7), LibraryCategory.fromCode(getInt(offset + 8)), LibraryStamp.decode(getBlob(offset + 9)))
    private fun LibraryFile.checked() = copy(uri = uri.checkedUri(), title = title.takeScalarSafe(256), modifiedAt = modifiedAt.coerceAtLeast(0)).also {
        require(it.title.isNotBlank() && '\u0000' !in it.title && it.sizeBytes >= -1 && it.modifiedAt >= 0)
        require(it.mimeType == null || it.mimeType.length <= 128 && '\u0000' !in it.mimeType)
    }
    private fun String.checkedUri() = also { require(length in 1..4096 && '\u0000' !in this) { "Invalid library location." } }
    private fun checkedHash(value: String): String {
        require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
        return value.lowercase(Locale.ROOT)
    }
    private fun worker() { check(Looper.myLooper() != Looper.getMainLooper()) { "Library persistence must run off the main thread" } }
    companion object {
        const val MAX_ENTRIES = 1_000_000
        private const val FORMAT_SCOPE_REVISION = 2
        private val ELIGIBLE_LOCATION = DocumentFormats.nonExcludedLocationSql("l")
        private val ELIGIBLE_CANDIDATE = DocumentFormats.nonExcludedLocationSql("candidate")
        // Drive the join from the scan so the folder lookup includes its generation and URI.
        private const val COMPLETE_FOLDER_FROM = "FROM folder_scans s CROSS JOIN roots r ON r.uri=s.root " +
            "CROSS JOIN folders f ON f.root=s.root AND f.generation=s.generation AND f.uri=s.uri WHERE s.root=? AND s.complete=1"
        // Begin at one candidate folder. EXISTS stops at its first live document. UNION
        // deduplicates shared descendants and terminates on cyclic provider graphs.
        private fun hasDocumentBelow(uri: String) = "EXISTS(WITH RECURSIVE descendants(uri) AS (SELECT $uri " +
            "UNION SELECT edge.uri FROM descendants CROSS JOIN folder_links edge " +
            "ON edge.root=?1 AND edge.generation=?2 AND edge.parent=descendants.uri) " +
            "SELECT 1 FROM descendants CROSS JOIN folder_files f ON f.root=?1 AND f.generation=?2 AND f.parent=descendants.uri " +
            "CROSS JOIN membership m ON m.root=f.root AND m.uri=f.uri CROSS JOIN locations l ON l.uri=f.uri " +
            "CROSS JOIN documents d ON d.id=l.document WHERE d.category IN (0,1,2,3) AND $ELIGIBLE_LOCATION)"
        private val HAS_DOCUMENT = hasDocumentBelow("branch.uri")
        private const val COLUMNS = "d.id,d.hash,l.title,l.mime,l.bytes,l.uri,l.modified,l.revision,d.category,l.stamp"
        private const val REPRESENTATIVE_FROM = "FROM documents d JOIN locations l ON l.uri=d.uri AND l.document=d.id"
        private const val SELECT = "SELECT $COLUMNS $REPRESENTATIVE_FROM"
        // Walk the modified-date index to the page boundary, keeping only canonical locations.
        private const val MODIFIED_SELECT = "SELECT $COLUMNS FROM locations l CROSS JOIN documents d " +
            "ON d.id=l.document AND d.uri=l.uri"
        private const val NAME_SELECT = "SELECT $COLUMNS,d.title AS catalog_title $REPRESENTATIVE_FROM"
        private val ROOT_SELECT = "SELECT $COLUMNS FROM documents d JOIN locations l ON l.document=d.id AND l.uri=" +
            "(SELECT candidate.uri FROM locations candidate JOIN membership member ON member.uri=candidate.uri " +
            "WHERE candidate.document=d.id AND member.root=? AND $ELIGIBLE_CANDIDATE ORDER BY candidate.uri LIMIT 1)"
        private val FOLDER_SELECT = "SELECT $COLUMNS FROM documents d JOIN locations l ON l.document=d.id AND l.uri=" +
            "(SELECT candidate.uri FROM locations candidate JOIN folder_files member ON member.uri=candidate.uri " +
            "JOIN folder_scans fs ON fs.root=member.root AND fs.generation=member.generation " +
            "WHERE candidate.document=d.id AND member.root=? AND member.parent=? AND fs.complete=1 " +
            "AND EXISTS(SELECT 1 FROM membership live WHERE live.root=member.root AND live.uri=candidate.uri) AND $ELIGIBLE_CANDIDATE ORDER BY candidate.uri LIMIT 1)"
        private const val SMALL_SCOPE_LIMIT = 512
        private const val FOLDER_SCOPE = "FROM folder_scans fs CROSS JOIN folder_files member " +
            "ON member.root=fs.root AND member.generation=fs.generation"
        private const val FOLDER_SCOPE_FILTER = "WHERE fs.root=? AND member.parent=? AND fs.complete=1"
        private const val ROOT_SCOPE_PROBE = "SELECT 1 FROM membership WHERE root=? LIMIT 1 OFFSET $SMALL_SCOPE_LIMIT"
        private const val FOLDER_SCOPE_PROBE = "SELECT 1 $FOLDER_SCOPE $FOLDER_SCOPE_FILTER LIMIT 1 OFFSET $SMALL_SCOPE_LIMIT"
        private const val SELECT_SCOPED = "SELECT $COLUMNS FROM (SELECT candidate.document, MIN(candidate.uri) AS uri"
        private const val SELECT_SCOPED_LOCATIONS = "GROUP BY candidate.document) scoped " +
            "JOIN documents d ON d.id=scoped.document JOIN locations l ON l.uri=scoped.uri AND l.document=d.id"
        private val SMALL_ROOT_SELECT = "$SELECT_SCOPED FROM membership member " +
            "JOIN locations candidate ON candidate.uri=member.uri WHERE member.root=? AND $ELIGIBLE_CANDIDATE $SELECT_SCOPED_LOCATIONS"
        private val SMALL_FOLDER_SELECT = "$SELECT_SCOPED $FOLDER_SCOPE " +
            "JOIN locations candidate ON candidate.uri=member.uri " +
            "JOIN membership live ON live.root=member.root AND live.uri=candidate.uri " +
            "$FOLDER_SCOPE_FILTER AND $ELIGIBLE_CANDIDATE $SELECT_SCOPED_LOCATIONS"
        private const val LOCATION_SELECT = "SELECT $COLUMNS FROM locations l JOIN documents d ON d.id=l.document"
    }
}
