package app.smallthingz.alldoc.state

import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.alldoc.theme.ImageTreatment
import app.smallthingz.alldoc.theme.ReadingMode
import app.smallthingz.alldoc.theme.ThemeSettings
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentStoreTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun hash(value: Int) = value.toString(16).padStart(64, '0')
    private fun metadata(title: String = "Original", source: String? = null, imported: String? = null) =
        DocumentMetadata(title, "text/markdown", 123, source, imported)
    private inline fun database(test: (String) -> Unit) {
        val name = "store-test-${UUID.randomUUID()}.db"
        try { test(name) } finally { context.deleteDatabase(name) }
    }

    @Test fun recentDismissalSurvivesReopenWithoutDeletingStateSourcesOrCurrentResumeData() = database { name ->
        val savedState = DocumentState(page = 7, notesVisible = true, textPosition = TextPosition(80, .25f))
        var revision = 0L
        DocumentStore(context, name).use { store ->
            val original = store.open(hash(41), metadata("History.md", "content://original/41", "content://retained/41"), savedState)
            revision = original.recentRevision
            val dismissed = requireNotNull(store.dismissRecent(original.hash, revision))
            assertTrue(store.recentDocuments().isEmpty())
            assertEquals(original.lastOpenedAt, store.get(original.hash)!!.lastOpenedAt)
            assertEquals(1L, store.count())
            assertEquals(listOf(original.hash), store.recent().map { it.hash })
            assertTrue(store.saveState(original.hash, savedState.copy(page = 8)))
            assertEquals(dismissed.revision, store.get(original.hash)!!.recentRevision)
            assertFalse(store.get(original.hash)!!.recentVisible)
        }
        DocumentStore(context, name).use { store ->
            val hidden = requireNotNull(store.get(hash(41)))
            assertEquals(8, hidden.state.page)
            assertTrue(hidden.state.notesVisible)
            assertEquals("content://original/41", hidden.metadata.sourceUri)
            assertEquals("content://retained/41", hidden.metadata.importUri)
            val automatic = store.open(hidden.hash, hidden.metadata, addToRecents = false)
            assertFalse(automatic.recentVisible)
            assertEquals(hidden.recentRevision, automatic.recentRevision)
            assertTrue(store.recentDocuments().isEmpty())
            val explicit = store.open(hidden.hash, hidden.metadata)
            assertTrue(explicit.recentVisible)
            assertTrue(explicit.recentRevision > revision)
            assertEquals(listOf(explicit.hash), store.recentDocuments().map { it.hash })
            assertNull(store.dismissRecent(explicit.hash, revision))
        }
    }

    @Test fun undoAffectsOnlyItsOwnDismissalAndDoesNotChangeReadingRecency() = database { name ->
        DocumentStore(context, name).use { store ->
            val first = store.open(hash(42), metadata("Undo.md"))
            val old = requireNotNull(store.dismissRecent(first.hash, first.recentRevision))
            val reopened = store.open(first.hash, first.metadata)
            val newer = requireNotNull(store.dismissRecent(reopened.hash, reopened.recentRevision))
            assertFalse(store.undoRecentDismissal(old))
            assertFalse(store.get(first.hash)!!.recentVisible)
            val stamp = store.get(first.hash)!!.lastOpenedAt
            assertTrue(store.undoRecentDismissal(newer))
            assertEquals(stamp, store.get(first.hash)!!.lastOpenedAt)
            assertTrue(store.get(first.hash)!!.recentVisible)
            assertFalse(store.undoRecentDismissal(newer))
            assertNull(store.dismissRecent(first.hash, reopened.recentRevision))
            assertEquals(1L, store.count())
        }
    }

    @Test fun hiddenRecentsAreFilteredBeforeThePageLimitAndSchemaEightDataIsPreserved() = database { name ->
        legacyDatabase(name, 8)
        DocumentStore(context, name).use { store ->
            val original = requireNotNull(store.get(hash(1)))
            assertTrue(original.recentVisible)
            assertEquals(7, original.state.page)
            assertEquals(0L, original.recentRevision)
            for (value in 2..140) {
                val entry = store.open(hash(value), metadata("Hidden-$value.md"))
                assertNotNull(store.dismissRecent(entry.hash, entry.recentRevision))
            }
            assertEquals(listOf(hash(1)), store.recentDocuments(1).map { it.hash })
            assertEquals(140L, store.count())
            assertEquals(original.state, store.get(hash(1))!!.state)
        }
    }

    @Test fun sameContentMergesMetadataWithoutResettingStateAndSurvivesReopen() = database { name ->
        val state = DocumentState(19, ViewportState(3f, .2f, .8f, 3), TextPosition(4800, .25f),
            DocumentViewMode.TEXT, ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.RECOLOR, paper = true, tint = true))
        DocumentStore(context, name).use { store ->
            store.open(hash(10), metadata(source = "content://documents/original", imported = "content://copies/retained"))
            // Old callers may still submit SEPIA; storage returns its canonical independent controls.
            assertTrue(store.saveState(hash(10), state.copy(
                appearance = ThemeSettings(ReadingMode.SEPIA, ImageTreatment.RECOLOR))))
            val alias = store.open(hash(10).uppercase(), metadata("Renamed"), DocumentState(page = 2))
            assertEquals(state, alias.state)
            assertEquals("Renamed", alias.title)
            assertEquals("content://documents/original", alias.metadata.sourceUri)
            assertEquals("content://copies/retained", alias.metadata.importUri)
            val moved = store.open(hash(10), metadata("Second location", source = "content://documents/second"))
            assertEquals(state, moved.state)
            assertEquals("content://documents/second", moved.metadata.sourceUri)
            assertTrue(store.rename(hash(10), "Chosen name"))
            assertTrue(store.saveState(hash(10), state.copy(page = 20)))
            assertEquals("Chosen name", store.get(hash(10))!!.title)
            assertEquals(1L, store.count())
        }
        DocumentStore(context, name).use { store ->
            val saved = store.get(hash(10))!!
            assertEquals(state.copy(page = 20), saved.state)
            assertEquals("Chosen name", saved.title)
            assertEquals("content://documents/second", saved.metadata.sourceUri)
        }
    }

    @Test fun boundedLruUsesActivityAndRejectsLateWritesToEvictedRows() = database { name ->
        DocumentStore(context, name, maxEntries = 2, clock = { 100L }).use { store ->
            store.open(hash(1), metadata("One")); store.open(hash(2), metadata("Two"))
            store.saveState(hash(1), DocumentState(page = 3))
            val unchanged = store.get(hash(1))!!.lastOpenedAt
            store.saveState(hash(1), DocumentState(page = 3))
            assertEquals(unchanged, store.get(hash(1))!!.lastOpenedAt)
            store.open(hash(3), metadata("Three"))
            assertNull(store.get(hash(2)))
            assertFalse(store.saveState(hash(2), DocumentState(page = 99)))
            assertEquals(listOf(hash(3), hash(1)), store.recent().map { it.hash })
            assertEquals(2L, store.count())
            assertEquals(3, store.get(hash(1))!!.state.page)
        }
        DocumentStore(context, name, maxEntries = 2).use { assertEquals(2L, it.count()) }
    }

    @Test fun copyReferenceInvalidationPreservesOriginalAndReadingPreferences() = database { name ->
        DocumentStore(context, name).use { store ->
            store.open(hash(1), metadata(source = "content://original/1", imported = "content://copy/1"))
            store.saveState(hash(1), DocumentState(page = 7))
            store.open(hash(1), metadata(imported = "content://copy/replacement"))
            assertFalse(store.clearImport(hash(1), "content://copy/1"))
            assertEquals("content://copy/replacement", store.get(hash(1))!!.metadata.importUri)
            assertEquals(1, store.clearMatchingImports(listOf(hash(1) to "content://copy/replacement", hash(2) to "content://copy/missing")))
            val saved = store.open(hash(1), metadata("Alias"))
            assertNull(saved.metadata.importUri)
            assertEquals("content://original/1", saved.metadata.sourceUri)
            assertEquals(7, saved.state.page)
            store.clearImports(listOf(hash(1), hash(2)))
            assertEquals(1L, store.count())
        }
    }

    @Test fun settingsAndNormalizedViewportPersistWithCompactKeysAndNoWal() = database { name ->
        val settings = CopySettings(false, 64L * 1024 * 1024, 7, "content://documents/tree/alldoc")
        DocumentStore(context, name).use { store ->
            assertEquals(CopySettings(), store.copySettings())
            store.saveCopySettings(settings)
            store.open(hash(1), metadata(), DocumentState(-1, ViewportState(Float.NaN, Float.NEGATIVE_INFINITY, 4f, -1), TextPosition(-9, Float.NaN), pageFraction = Float.NaN))
            assertEquals(DocumentState(viewport = ViewportState(1f, .5f, 1f, 3)), store.get(hash(1))!!.state)
            for ((fraction, expected) in listOf(2f to 1f, -2f to 0f, -1f to -1f, Float.POSITIVE_INFINITY to 0f)) {
                store.saveState(hash(1), DocumentState(pageFraction = fraction))
                assertEquals(expected, store.get(hash(1))!!.state.pageFraction, 0f)
            }
            assertThrows(IllegalArgumentException::class.java) { store.open("short", metadata()) }
            assertThrows(IllegalArgumentException::class.java) { store.saveCopySettings(settings.copy(maxCount = 0)) }
            assertThrows(IllegalArgumentException::class.java) { store.recent(1_000_000) }
        }
        DocumentStore(context, name).use { assertEquals(settings, it.copySettings()) }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT typeof(hash),length(hash) FROM documents", null).use {
                assertTrue(it.moveToFirst()); assertEquals("blob", it.getString(0)); assertEquals(32, it.getInt(1))
            }
            db.rawQuery("PRAGMA journal_mode", null).use { assertTrue(it.moveToFirst()); assertNotEquals("wal", it.getString(0)) }
            db.rawQuery("PRAGMA auto_vacuum", null).use { assertTrue(it.moveToFirst()); assertEquals(2, it.getInt(0)) }
        }
        assertFalse(context.getDatabasePath("$name-wal").exists())
    }

    @Test fun versionOneUpgradePreservesRowsAndNewAppearanceAndMarginPreferencesRoundTrip() = database { name ->
        legacyDatabase(name, 1)
        val legacy = DocumentState(7, ViewportState(2.5f, .2f, .8f, 3), TextPosition(400, .25f),
            DocumentViewMode.TEXT, ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.RECOLOR, paperRoughness = 0, paper = true, tint = true))
        DocumentStore(context, name).use { store ->
            val saved = requireNotNull(store.get(hash(1)))
            assertEquals(legacy, saved.state)
            assertEquals("content://original/1", saved.metadata.sourceUri)
            assertEquals(1L, store.count())
            for (mode in ReadingMode.entries) {
                store.open(hash(mode.ordinal + 2), metadata(), legacy.copy(appearance = ThemeSettings(mode), hideMargins = true))
            }
        }
        DocumentStore(context, name).use { store ->
            assertEquals(legacy, store.get(hash(1))!!.state)
            for (mode in ReadingMode.entries) {
                val restored = store.get(hash(mode.ordinal + 2))!!.state
                val expectedAppearance = if (mode == ReadingMode.SEPIA)
                    ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, paper = true, tint = true) else ThemeSettings(mode)
                assertEquals(expectedAppearance, restored.appearance)
                assertTrue(restored.hideMargins)
                assertEquals(legacy.viewport, restored.viewport)
                assertEquals(legacy.textPosition, restored.textPosition)
            }
            assertEquals(1L + ReadingMode.entries.size, store.count())
        }
    }

    @Test fun versionTwoZoomedPageKeepsItsFocalAnchorUntilContinuousLayoutResolvesIt() = database { name ->
        legacyDatabase(name, 2)
        val legacy = DocumentState(7, ViewportState(2.5f, .2f, .8f, 3), TextPosition(400, .25f),
            DocumentViewMode.PAGES, ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, paperRoughness = 0, paper = true, tint = true), pageFraction = -1f)
        val resolved = legacy.copy(pageFraction = .375f, horizontalPages = true)
        DocumentStore(context, name).use { store ->
            assertEquals("Upgrade must preserve the old focal coordinates until layout is known", legacy, store.get(hash(1))!!.state)
            assertEquals("content://original/1", store.get(hash(1))!!.metadata.sourceUri)
            assertEquals(1L, store.count())
            assertTrue(store.saveState(hash(1), resolved))
        }
        DocumentStore(context, name).use { store ->
            assertEquals("Resolved offset must replace the one-time migration marker", resolved, store.get(hash(1))!!.state)
        }
    }

    @Test fun versionThreeUpgradeDefaultsNotesHiddenAndPreservesPresentationAnchor() = database { name ->
        legacyDatabase(name, 3)
        val legacy = DocumentState(page = 7, viewport = ViewportState(2.5f, .2f, .8f, 3),
            textPosition = TextPosition(400, .25f), appearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, paperRoughness = 0, paper = true, tint = true),
            pageFraction = .375f, horizontalPages = true)
        DocumentStore(context, name).use { store ->
            assertEquals(legacy, store.get(hash(1))!!.state)
            assertTrue(store.saveState(hash(1), legacy.copy(notesVisible = true)))
            store.open(hash(2), metadata("Different bytes"))
            val alias = store.open(hash(1), metadata("Duplicate source", source = "content://alias/1"))
            assertEquals(legacy.copy(notesVisible = true), alias.state)
            assertFalse(store.get(hash(2))!!.state.notesVisible)
            assertFalse(store.get(hash(2))!!.state.horizontalPages)
        }
        DocumentStore(context, name).use { store ->
            assertEquals(legacy.copy(notesVisible = true), store.get(hash(1))!!.state)
            assertEquals(DocumentState(), store.get(hash(2))!!.state)
            assertEquals(2L, store.count())
        }
    }

    @Test fun versionFourUpgradePreservesStateAndRoughnessFollowsHash() = database { name ->
        legacyDatabase(name, 4)
        val legacy = DocumentState(page = 7, viewport = ViewportState(2.5f, .2f, .8f, 3),
            textPosition = TextPosition(400, .25f), appearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, paperRoughness = 0, paper = true, tint = true),
            pageFraction = .375f, horizontalPages = true, notesVisible = true)
        DocumentStore(context, name).use { store ->
            assertEquals(legacy, store.get(hash(1))!!.state)
            store.saveState(hash(1), legacy.copy(appearance = legacy.appearance.copy(paperRoughness = 67)))
            store.open(hash(2), metadata("Other"))
            val alias = store.open(hash(1), metadata("Renamed", source = "content://alias/1"))
            assertEquals(67, alias.state.appearance.paperRoughness)
            assertEquals("A new document starts with the new Paper intensity", 20, store.get(hash(2))!!.state.appearance.paperRoughness)
        }
        DocumentStore(context, name).use { store ->
            assertEquals(legacy.copy(appearance = legacy.appearance.copy(paperRoughness = 67)), store.get(hash(1))!!.state)
            assertEquals("The new-document default survives reopen", 20, store.get(hash(2))!!.state.appearance.paperRoughness)
            for ((requested, expected) in listOf(-20 to 0, 200 to 100)) {
                store.saveState(hash(1), legacy.copy(appearance = legacy.appearance.copy(paperRoughness = requested)))
                assertEquals(expected, store.get(hash(1))!!.state.appearance.paperRoughness)
            }
        }
    }

    @Test fun versionSixAddsIndependentTextZoomAndPreservesPageAndSheetState() = database { name ->
        legacyDatabase(name, 6)
        val text = TextPosition(400, .25f, 3f)
        DocumentStore(context, name).use { store ->
            val old = store.get(hash(1))!!.state
            assertEquals(1f, old.textPosition.zoom, 0f)
            assertEquals(2.5f, old.viewport.zoom, 0f)
            store.saveState(hash(1), old.copy(textPosition = text,
                viewport = old.viewport.copy(zoom = 24f), sheetPosition = SheetPosition(3, 90.5, 120.5, 28f)))
        }
        DocumentStore(context, name).use { store ->
            val alias = store.open(hash(1), metadata("Renamed", source = "content://alias/1"))
            assertEquals(text, alias.state.textPosition)
            assertEquals(24f, alias.state.viewport.zoom, 0f)
            assertEquals(SheetPosition(3, 90.5, 120.5, 28f), alias.state.sheetPosition)
        }
    }

    @Test fun versionSevenAddsAbsentHorizontalAnchorWithoutChangingReadingState() = database { name ->
        legacyDatabase(name, 7)
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("UPDATE documents SET text_zoom=3,sheet=3,sheet_x=90.5,sheet_y=120.5,sheet_zoom=28")
        }
        DocumentStore(context, name).use { store ->
            val old = store.get(hash(1))!!.state
            assertEquals(TextPosition(400, .25f, 3f), old.textPosition)
            assertEquals(7, old.page)
            assertEquals(ViewportState(2.5f, .2f, .8f, 3), old.viewport)
            assertEquals(.375f, old.pageFraction, 0f)
            assertTrue(old.horizontalPages)
            assertEquals(SheetPosition(3, 90.5, 120.5, 28f), old.sheetPosition)
            assertTrue(store.saveState(hash(1), old.copy(textPosition = old.textPosition.copy(
                horizontalOffset = 1200, horizontalFraction = -.375f))))
        }
        DocumentStore(context, name).use { store ->
            val saved = store.get(hash(1))!!.state
            assertEquals(TextPosition(400, .25f, 3f, 1200, -.375f), saved.textPosition)
            assertEquals(ViewportState(2.5f, .2f, .8f, 3), saved.viewport)
            assertEquals(SheetPosition(3, 90.5, 120.5, 28f), saved.sheetPosition)
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(12, db.version)
        }
    }

    @Test fun versionNineBackfillsPaperAndTintWithoutChangingSavedContentState() {
        for ((legacyCode, canonicalMode) in listOf(2 to ReadingMode.ADAPTIVE_LIGHT, 1 to ReadingMode.ADAPTIVE)) database { name ->
            legacyDatabase(name, 9)
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                assertEquals(9, db.version)
                db.execSQL("""UPDATE documents SET appearance=?,paper_roughness=67,
                    text_zoom=3,text_horizontal_offset=1200,text_horizontal_fraction=-.375,
                    sheet=3,sheet_x=90.5,sheet_y=120.5,sheet_zoom=28,
                    recent_revision=73,recent_visible=0""", arrayOf<Any>(legacyCode))
            }
            val legacyPaper = legacyCode == 2
            val state = DocumentState(page = 7, viewport = ViewportState(2.5f, .2f, .8f, 3),
                textPosition = TextPosition(400, .25f, 3f, 1200, -.375f),
                appearance = ThemeSettings(canonicalMode, ImageTreatment.KEEP, 67,
                    paper = legacyPaper, tint = legacyPaper),
                pageFraction = .375f, horizontalPages = true, notesVisible = true,
                sheetPosition = SheetPosition(3, 90.5, 120.5, 28f))
            val expected = StoredDocument(hash(1),
                DocumentMetadata("Legacy", "application/pdf", 123, "content://original/1"),
                state, 17L, 73L, false)
            DocumentStore(context, name).use { store ->
                assertEquals("Migration must preserve all metadata, anchors and recency", expected, store.get(hash(1)))
                assertEquals(1L, store.count())
            }
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                assertEquals(12, db.version)
                db.rawQuery("SELECT appearance,paper_enabled,tint_enabled,paper_roughness FROM documents", null).use { row ->
                    assertTrue(row.moveToFirst())
                    assertEquals(if (legacyCode == 2) 5 else 1, row.getInt(0))
                    assertEquals(if (legacyPaper) 1 else 0, row.getInt(1))
                    assertEquals(if (legacyPaper) 1 else 0, row.getInt(2))
                    assertEquals("Dormant non-Paper roughness is retained too", 67, row.getInt(3))
                    assertFalse(row.moveToNext())
                }
            }
            val disabled = state.copy(appearance = state.appearance.copy(paper = false, tint = false))
            DocumentStore(context, name, clock = { 100L }).use { store -> assertTrue(store.saveState(hash(1), disabled)) }
            val afterWrite = expected.copy(state = disabled, lastOpenedAt = if (legacyPaper) 100L else 17L)
            DocumentStore(context, name).use { store ->
                assertEquals("Explicit false must survive; only a changed state advances recency", afterWrite, store.get(hash(1)))
            }
        }
    }

    @Test fun versionTenUpgradeLeavesPageTotalsUnknownAndPreservesAllSavedState() = database { name ->
        legacyDatabase(name, 10)
        val expected = StoredDocument(hash(1),
            DocumentMetadata("Legacy", "application/pdf", 123, "content://original/1"),
            DocumentState(page = 7, viewport = ViewportState(2.5f, .2f, .8f, 3),
                textPosition = TextPosition(400, .25f),
                appearance = ThemeSettings(ReadingMode.ADAPTIVE_LIGHT, ImageTreatment.KEEP, 0, paper = true, tint = true),
                pageFraction = .375f, horizontalPages = true, notesVisible = true), 17L)
        DocumentStore(context, name).use { store ->
            assertEquals(expected, store.get(hash(1)))
            assertNull(store.get(hash(1))!!.savedPageTotal)
            assertEquals(1L, store.count())
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(12, db.version)
            db.rawQuery("SELECT fixed_page_format,fixed_page_count FROM documents", null).use { row ->
                assertTrue(row.moveToFirst()); assertTrue(row.isNull(0)); assertTrue(row.isNull(1))
                assertFalse(row.moveToNext())
            }
        }
        DocumentStore(context, name).use { store ->
            assertEquals(expected, store.get(hash(1)))
            assertTrue(store.recordFixedPageTotal(hash(1), 17L, "pdf", "application/pdf", "ORIGINAL_LAYOUT", 12))
            assertEquals(expected.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PDF, 12)), store.get(hash(1)))
            assertNull(store.get(hash(1))!!.savedPageTotal)
        }
        DocumentStore(context, name).use { store ->
            assertEquals(expected.copy(fixedPageTotal = FixedPageTotal(FixedPageFormat.PDF, 12)), store.get(hash(1)))
            assertNull(store.open(hash(2), metadata("Fresh.pdf").copy(mimeType = "application/pdf")).fixedPageTotal)
        }
    }

    @Test fun fixedPageObservationPreservesRecencyAndRejectsNewerOpenOrInterpretation() = database { name ->
        val mime = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val initial = DocumentState(page = 4, visiblePage = 5, viewport = ViewportState(2f, .3f, .7f, 1),
            textPosition = TextPosition(88, .4f), pageFraction = .6f,
            appearance = ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.DIM, 37, paper = true, tint = false))
        DocumentStore(context, name, clock = { 100L }).use { store ->
            val opened = store.open(hash(81), metadata("Authored.pptx").copy(mimeType = mime), initial)
            val total = FixedPageTotal(FixedPageFormat.PPTX, 10)
            assertTrue(store.recordFixedPageTotal(opened.hash, opened.lastOpenedAt, "PPTX", mime, "VISUAL_BEST_EFFORT", 10))
            assertEquals(opened.copy(fixedPageTotal = total), store.get(opened.hash))
            assertTrue(store.recordFixedPageTotal(opened.hash, opened.lastOpenedAt, "PPTX", mime, "VISUAL_BEST_EFFORT", 10))
            assertEquals(opened.copy(fixedPageTotal = total), store.get(opened.hash))

            val textState = initial.copy(mode = DocumentViewMode.TEXT, page = 6)
            assertTrue(store.saveState(opened.hash, textState))
            val newer = store.get(opened.hash)!!
            assertEquals(total, newer.fixedPageTotal)
            assertNull("Text-page positions must not borrow an authored slide total", newer.savedPageTotal)
            assertFalse(store.recordFixedPageTotal(opened.hash, opened.lastOpenedAt, "PPTX", mime, "TEXT_STRUCTURE", 9))
            assertEquals("A stale fallback cannot clear a newer observation", newer, store.get(opened.hash))
            assertTrue(store.recordFixedPageTotal(opened.hash, newer.lastOpenedAt, "PPTX", mime, "TEXT_STRUCTURE", 9))
            assertEquals("An admitted fallback clears only its fixed-page metadata", newer.copy(fixedPageTotal = null), store.get(opened.hash))

            assertTrue(store.recordFixedPageTotal(opened.hash, newer.lastOpenedAt, "PPTX", mime, "VISUAL_BEST_EFFORT", 10))
            val alias = store.open(opened.hash, metadata("Renamed.pptx").copy(mimeType = mime))
            assertEquals(total, alias.fixedPageTotal)
            assertFalse(store.recordFixedPageTotal(opened.hash, newer.lastOpenedAt, "PPTX", mime, "TEXT_STRUCTURE", 1))
            assertEquals(alias, store.get(opened.hash))
            val reinterpreted = store.open(opened.hash, metadata("As Markdown.md"))
            assertNull(reinterpreted.state.visiblePage)
            assertNull(reinterpreted.fixedPageTotal)
            assertFalse(store.recordFixedPageTotal(opened.hash, reinterpreted.lastOpenedAt, "PPTX", mime, "VISUAL_BEST_EFFORT", 10))
            assertEquals(reinterpreted, store.get(opened.hash))
            assertFalse(store.recordFixedPageTotal(hash(82), 1L, "pdf", "application/pdf", "ORIGINAL_LAYOUT", 5))
            assertNull(store.get(hash(82))); assertEquals(1L, store.count())
        }
    }

    @Test fun fixedPageQualificationPreservesWholeRowsAndRawStorageContracts() = database { name ->
        val key = hash(0xab)
        val mixedMime = " Application/PDF ; charset=binary "
        val initial = DocumentState(page = 4, visiblePage = 5, viewport = ViewportState(2f, .3f, .7f, 1),
            textPosition = TextPosition(120, .25f, 1.5f, 80, -.125f),
            appearance = ThemeSettings(ReadingMode.ADAPTIVE, ImageTreatment.DIM, 67, paper = true, tint = true),
            hideMargins = true, pageFraction = .375f, horizontalPages = true, notesVisible = true,
            sheetPosition = SheetPosition(2, 19.5, 27.5, 1.25f))
        DocumentStore(context, name, clock = { 100L }).use { store ->
            val opened = store.open(key, metadata("Hidden.pdf", "content://original/pdf", "content://retained/pdf")
                .copy(mimeType = mixedMime), initial, addToRecents = false)
            assertEquals(initial, opened.state)
            assertFalse(opened.recentVisible)
            val visible = store.open(hash(0xac), metadata("Visible.md"))
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                // Observe real writes and failure rollback, not the implementation's SELECT text.
                db.execSQL("CREATE TABLE qualification_writes (id INTEGER)")
                db.execSQL("CREATE TRIGGER qualification_write AFTER UPDATE ON documents BEGIN INSERT INTO qualification_writes VALUES(1); END")
                fun scalar(sql: String): Long = db.rawQuery(sql, null).use { row ->
                    assertTrue(row.moveToFirst()); row.getLong(0)
                }
                fun raw(): Map<String, Pair<Int, String?>> = db.rawQuery(
                    "SELECT * FROM documents WHERE hash=X'$key'", null).use { row ->
                    assertTrue(row.moveToFirst())
                    (0 until row.columnCount).associate { index ->
                        row.getColumnName(index) to (row.getType(index) to when (row.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_BLOB -> row.getBlob(index).joinToString("") { "%02x".format(it.toInt() and 255) }
                            else -> row.getString(index)
                        })
                    }
                }
                val total = FixedPageTotal(FixedPageFormat.PDF, 12)
                val fixedColumns = setOf("fixed_page_format", "fixed_page_count")
                fun observe(count: Int, expectedTotal: FixedPageTotal?, writes: Int,
                    stamp: Long = opened.lastOpenedAt, mime: String = "application/pdf", accepted: Boolean = true) {
                    val before = requireNotNull(store.get(key))
                    val rawBefore = raw()
                    val stampBefore = scalar("SELECT stamp FROM ledger WHERE id=1")
                    val writesBefore = scalar("SELECT COUNT(*) FROM qualification_writes")
                    assertEquals(accepted, store.recordFixedPageTotal(key.uppercase(), stamp, "pDf", mime, "ORIGINAL_LAYOUT", count))
                    assertEquals(before.copy(fixedPageTotal = expectedTotal), store.get(key))
                    val rawAfter = raw()
                    assertEquals(rawBefore - fixedColumns, rawAfter - fixedColumns)
                    assertEquals(writes.toLong(), scalar("SELECT COUNT(*) FROM qualification_writes") - writesBefore)
                    if (writes == 0) assertEquals("No-op/rejection must preserve even malformed raw cells", rawBefore, rawAfter)
                    else {
                        assertEquals(if (expectedTotal == null) Cursor.FIELD_TYPE_NULL to null
                            else Cursor.FIELD_TYPE_INTEGER to expectedTotal.format.code.toString(), rawAfter["fixed_page_format"])
                        assertEquals(if (expectedTotal == null) Cursor.FIELD_TYPE_NULL to null
                            else Cursor.FIELD_TYPE_INTEGER to expectedTotal.count.toString(), rawAfter["fixed_page_count"])
                    }
                    assertEquals(stampBefore, scalar("SELECT stamp FROM ledger WHERE id=1"))
                    assertEquals(2L, store.count())
                    assertEquals(listOf(visible), store.recentDocuments())
                }
                observe(12, total, 1)
                observe(12, total, 0, mime = "APPLICATION/pdf; ignored=value")
                observe(0, total, 0, stamp = opened.lastOpenedAt - 1, accepted = false)
                observe(0, total, 0, mime = "application/epub+zip", accepted = false)
                observe(0, null, 1)
                observe(0, null, 0)
                assertFalse(store.recordFixedPageTotal(hash(0xad), 1L, "pdf", "application/pdf", "ORIGINAL_LAYOUT", 12))
                assertNull(store.get(hash(0xad)))
                assertThrows(IllegalArgumentException::class.java) {
                    store.recordFixedPageTotal("bad'key", opened.lastOpenedAt, "pdf", "application/pdf", "ORIGINAL_LAYOUT", 12)
                }
                assertEquals(opened, store.get(key))
                assertEquals(2L, store.count())

                data class RawTotal(val format: Any?, val count: Any?, val formatType: Int, val countType: Int,
                    val decoded: FixedPageTotal? = null)
                val integer = Cursor.FIELD_TYPE_INTEGER
                val nil = Cursor.FIELD_TYPE_NULL
                val real = Cursor.FIELD_TYPE_FLOAT
                val text = Cursor.FIELD_TYPE_STRING
                val blob = Cursor.FIELD_TYPE_BLOB
                val cells = listOf(
                    RawTotal(null, null, nil, nil), RawTotal(0, null, integer, nil), RawTotal(null, 12, nil, integer),
                    RawTotal(1, 12, integer, integer), RawTotal(-1, 12, integer, integer),
                    RawTotal(0, 0, integer, integer), RawTotal(0, -1, integer, integer),
                    RawTotal(0, Int.MAX_VALUE.toLong() + 1, integer, integer),
                    RawTotal(.5, 12, real, integer), RawTotal("not-code", 12, text, integer),
                    RawTotal(byteArrayOf(0), 12, blob, integer), RawTotal(0, 12.5, integer, real),
                    RawTotal(0, "not-count", integer, text), RawTotal(0, byteArrayOf(12), integer, blob),
                    RawTotal(0, 12, integer, integer, total), RawTotal("0", "12", integer, integer, total),
                    RawTotal(0, Int.MAX_VALUE, integer, integer, FixedPageTotal(FixedPageFormat.PDF, Int.MAX_VALUE)))
                for ((index, cell) in cells.withIndex()) {
                    // Only this UUID fixture connection bypasses CHECKs to simulate retained malformed cells.
                    // Reset in finally before any production call; no global or production DB setting changes.
                    assertEquals(0L, scalar("PRAGMA ignore_check_constraints"))
                    db.execSQL("PRAGMA ignore_check_constraints=ON")
                    try {
                        db.execSQL("UPDATE documents SET fixed_page_format=?,fixed_page_count=? WHERE hash=X'$key'",
                            arrayOf<Any?>(cell.format, cell.count))
                    } finally { db.execSQL("PRAGMA ignore_check_constraints=OFF") }
                    val seeded = raw()
                    assertEquals("Nonvacuous storage class for format case $index", cell.formatType, seeded.getValue("fixed_page_format").first)
                    assertEquals("Nonvacuous storage class for count case $index", cell.countType, seeded.getValue("fixed_page_count").first)
                    assertEquals("Full-row decoder case $index", opened.copy(fixedPageTotal = cell.decoded), store.get(key))
                    observe(0, cell.decoded, 0, stamp = opened.lastOpenedAt - 1, accepted = false)
                    observe(0, null, if (cell.decoded == null) 0 else 1)
                    observe(12, total, 1)
                    observe(12, total, 0)
                }
                db.execSQL("UPDATE documents SET mime=NULL WHERE hash=X'$key'")
                val nullMime = opened.copy(metadata = opened.metadata.copy(mimeType = null))
                assertEquals(nullMime, store.get(key))
                observe(12, null, 0, accepted = false)
                db.execSQL("UPDATE documents SET mime=? WHERE hash=X'$key'", arrayOf(mixedMime))
                assertEquals(opened.copy(fixedPageTotal = total), store.get(key))

                val beforeFailure = raw()
                val writesBeforeFailure = scalar("SELECT COUNT(*) FROM qualification_writes")
                val stampBeforeFailure = scalar("SELECT stamp FROM ledger WHERE id=1")
                // FAIL after the row changes requires the store transaction to roll back, not just statement ABORT.
                db.execSQL("CREATE TRIGGER qualification_abort AFTER UPDATE ON documents BEGIN SELECT RAISE(FAIL,'qualification fixture failure'); END")
                try {
                    assertThrows(SQLiteConstraintException::class.java) {
                        store.recordFixedPageTotal(key, opened.lastOpenedAt, "pdf", "application/pdf", "ORIGINAL_LAYOUT", 13)
                    }
                } finally { db.execSQL("DROP TRIGGER qualification_abort") }
                assertEquals(beforeFailure, raw())
                assertEquals(writesBeforeFailure, scalar("SELECT COUNT(*) FROM qualification_writes"))
                assertEquals(stampBeforeFailure, scalar("SELECT stamp FROM ledger WHERE id=1"))
                observe(13, FixedPageTotal(FixedPageFormat.PDF, 13), 1) // Failed transaction/cursor did not strand the store.
                observe(0, null, 1)
            }
        }
        DocumentStore(context, name).use { store ->
            val saved = requireNotNull(store.get(key))
            assertEquals(initial, saved.state)
            assertEquals(metadata("Hidden.pdf", "content://original/pdf", "content://retained/pdf").copy(mimeType = mixedMime), saved.metadata)
            assertFalse(saved.recentVisible)
            assertNull(saved.fixedPageTotal)
            assertEquals(listOf(hash(0xac)), store.recentDocuments().map { it.hash })
            assertEquals(2L, store.count())
        }
    }

    @Test fun positionedOdpTotalRoundTripsAndItsSemanticFallbackClearsIt() = database { name ->
        val mime = "application/vnd.oasis.opendocument.presentation"
        assertEquals(0, FixedPageFormat.PDF.code)
        assertEquals(1, FixedPageFormat.PPTX.code)
        assertEquals(1, FixedPageFormat.ODP.code)
        DocumentStore(context, name).use { store ->
            val opened = store.open(hash(92), metadata("Deck").copy(mimeType = mime), DocumentState(visiblePage = 1))
            assertTrue(store.recordFixedPageTotal(opened.hash, opened.lastOpenedAt, "ODP", mime, "POSITIONED_TEXT", 4))
            assertEquals(FixedPageTotal(FixedPageFormat.ODP, 4), store.get(opened.hash)?.fixedPageTotal)
            assertEquals(4, store.get(opened.hash)?.savedPageTotal)
            assertTrue(store.recordFixedPageTotal(opened.hash, opened.lastOpenedAt, "ODP", mime, "TEXT_STRUCTURE", 3))
            assertNull(store.get(opened.hash)?.fixedPageTotal)
            assertNull(store.get(opened.hash)?.savedPageTotal)
            val flatMime = "application/vnd.oasis.opendocument.presentation-flat-xml"
            val flat = store.open(hash(93), metadata("Flat deck").copy(mimeType = flatMime), DocumentState(visiblePage = 1))
            assertTrue(store.recordFixedPageTotal(flat.hash, flat.lastOpenedAt, "ODP", flatMime, "POSITIONED_TEXT", 4))
            assertEquals(FixedPageTotal(FixedPageFormat.FODP, 4), store.get(flat.hash)?.fixedPageTotal)
            val reinterpreted = store.open(flat.hash, flat.metadata.copy(mimeType = mime))
            assertNull(reinterpreted.fixedPageTotal)
            assertNull(reinterpreted.state.visiblePage)
        }
    }

    @Test fun onlyQualifiedFixedFormatsExposeTotalsForSavedPagePositions() = database { name ->
        val pptx = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        val cases = listOf(
            Triple("pdf", "application/pdf", "ORIGINAL_LAYOUT") to FixedPageFormat.PDF,
            Triple("PPTX", pptx, "VISUAL_BEST_EFFORT") to FixedPageFormat.PPTX,
            Triple("PPTX", "application/vnd.ms-powerpoint.presentation.macroEnabled.12", "VISUAL_BEST_EFFORT") to FixedPageFormat.PPTX,
            Triple("PPT", "application/vnd.ms-powerpoint", "TEXT_STRUCTURE") to null,
            Triple("PPTX", pptx, "TEXT_STRUCTURE") to null,
            Triple("DOCX", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "VISUAL_BEST_EFFORT") to null,
            Triple("XLSX", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "VISUAL_BEST_EFFORT") to null,
            Triple("pdf", pptx, "ORIGINAL_LAYOUT") to null)
        DocumentStore(context, name).use { store ->
            cases.forEachIndexed { index, (source, expectedFormat) ->
                val (format, mime, fidelity) = source
                val opened = store.open(hash(100 + index), metadata("Qualified").copy(mimeType = mime), DocumentState(page = 0, visiblePage = 1))
                assertTrue(store.recordFixedPageTotal(opened.hash, opened.lastOpenedAt, format, mime, fidelity, 3))
                val total = expectedFormat?.let { FixedPageTotal(it, 3) }
                assertEquals(opened.copy(fixedPageTotal = total), store.get(opened.hash))
                assertEquals(total?.count, store.get(opened.hash)!!.savedPageTotal)
            }
            val valid = store.get(hash(100))!!
            assertTrue(store.saveState(valid.hash, valid.state.copy(visiblePage = 3)))
            val outside = store.get(valid.hash)!!
            assertEquals(valid.fixedPageTotal, outside.fixedPageTotal)
            assertNull("Out-of-range saved pages stay unknown instead of clamping reported progress", outside.savedPageTotal)
            assertTrue(store.recordFixedPageTotal(valid.hash, outside.lastOpenedAt, "pdf", "application/pdf", "ORIGINAL_LAYOUT", 0))
            assertEquals(outside.copy(fixedPageTotal = null), store.get(valid.hash))
        }
    }

    @Test fun horizontalAnchorFollowsContentAcrossReopenAndAliasIndependentlyOfVerticalPosition() = database { name ->
        val initial = DocumentState(page = 7, viewport = ViewportState(4f, .3f, .7f, 2),
            textPosition = TextPosition(400, .25f, 3f, 1200, -.375f), mode = DocumentViewMode.TEXT,
            sheetPosition = SheetPosition(3, 90.5, 120.5, 28f))
        val moved = initial.copy(textPosition = initial.textPosition.copy(offset = 640, fraction = .75f, zoom = 2f))
        DocumentStore(context, name).use { store ->
            store.open(hash(10), metadata(source = "content://original/markdown"), initial)
            store.open(hash(11), metadata("Other content"))
        }
        DocumentStore(context, name).use { store ->
            val alias = store.open(hash(10).uppercase(), metadata("Alias", source = "content://alias/markdown"),
                DocumentState(textPosition = TextPosition(0, 0f, 1f, 99, .5f)))
            assertEquals(initial, alias.state)
            assertEquals("content://alias/markdown", alias.metadata.sourceUri)
            assertEquals(TextPosition(), store.get(hash(11))!!.state.textPosition)
            assertTrue(store.saveState(hash(10), moved))
        }
        DocumentStore(context, name).use { store ->
            assertEquals(moved, store.get(hash(10))!!.state)
            assertTrue(store.saveState(hash(10), moved.copy(textPosition =
                moved.textPosition.copy(horizontalOffset = -1, horizontalFraction = 0f))))
        }
        DocumentStore(context, name).use { store ->
            assertEquals(moved.copy(textPosition = TextPosition(640, .75f, 2f)), store.get(hash(10))!!.state)
            assertEquals(TextPosition(), store.get(hash(11))!!.state.textPosition)
        }
    }

    @Test fun horizontalAnchorNormalizesAbsentAndNonFiniteValuesBeforePersistence() = database { name ->
        val invalid = listOf(
            TextPosition(400, .25f, 3f, -9, .5f) to TextPosition(400, .25f, 3f),
            TextPosition(400, .25f, 3f, -1, -.5f) to TextPosition(400, .25f, 3f),
            TextPosition(400, .25f, 3f, 1200, Float.NaN) to TextPosition(400, .25f, 3f, 1200, 0f),
            TextPosition(400, .25f, 3f, 1200, Float.POSITIVE_INFINITY) to TextPosition(400, .25f, 3f, 1200, 0f))
        DocumentStore(context, name).use { store ->
            invalid.forEachIndexed { index, (input, _) ->
                store.open(hash(index + 1), metadata(), DocumentState(textPosition = input))
            }
        }
        DocumentStore(context, name).use { store ->
            invalid.forEachIndexed { index, (_, expected) ->
                assertEquals(expected, store.get(hash(index + 1))!!.state.textPosition)
            }
        }
    }

    @Test fun disabledAndUnlimitedCopyLimitsPersistWithoutClearingReferences() = database { name ->
        val uri = "content://retained/document"
        for (settings in listOf(CopySettings(false, 0), CopySettings(true, Long.MAX_VALUE), CopySettings(false, 1024))) {
            DocumentStore(context, name).use { store ->
                store.open(hash(1), metadata().copy(importUri = uri))
                store.saveCopySettings(settings)
                assertEquals(uri, store.get(hash(1))!!.metadata.importUri)
                assertThrows(IllegalArgumentException::class.java) { store.saveCopySettings(CopySettings(true, 0)) }
                assertThrows(IllegalArgumentException::class.java) { store.saveCopySettings(CopySettings(true, -1)) }
            }
            DocumentStore(context, name).use { assertEquals(settings, it.copySettings()) }
        }
    }

    @Test fun everyDiscreteFiniteCapPersistsAtTheMillionCopyBoundary() = database { name ->
        val megabytes = listOf<Long>(1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 768,
            1024, 1280, 1536, 1792, 2048, 2560, 3072, 3584, 4096)
        for (limit in megabytes) {
            val settings = CopySettings(true, limit * 1024 * 1024, 1_000_000, "content://documents/tree/alldoc")
            settings.validate()
            DocumentStore(context, name).use { it.saveCopySettings(settings) }
            DocumentStore(context, name).use { assertEquals(settings, it.copySettings()) }
        }
        DocumentStore(context, name).use { store ->
            for (invalid in listOf(CopySettings(maxCount = 1_000_001), CopySettings(maxCount = 0),
                CopySettings(maxBytes = 0), CopySettings(maxBytes = -1))) {
                assertThrows(IllegalArgumentException::class.java) { invalid.validate() }
                assertThrows(IllegalArgumentException::class.java) { store.saveCopySettings(invalid) }
            }
        }
    }

    private fun legacyDatabase(name: String, version: Int) {
        val path = context.getDatabasePath(name).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL("CREATE TABLE ledger (id INTEGER PRIMARY KEY CHECK(id=1), entries INTEGER NOT NULL, stamp INTEGER NOT NULL)")
            db.execSQL("INSERT INTO ledger VALUES(1,0,17)")
            db.execSQL("""CREATE TABLE documents (
                hash BLOB PRIMARY KEY CHECK(length(hash)=32), title TEXT NOT NULL, mime TEXT, size INTEGER NOT NULL CHECK(size>=0),
                source_uri TEXT, import_uri TEXT, opened INTEGER NOT NULL,
                page INTEGER NOT NULL, zoom REAL NOT NULL, cx REAL NOT NULL, cy REAL NOT NULL, rotation INTEGER NOT NULL,
                text_offset INTEGER NOT NULL, text_fraction REAL NOT NULL, view INTEGER NOT NULL,
                appearance INTEGER NOT NULL, preserve_images INTEGER NOT NULL) WITHOUT ROWID""")
            db.execSQL("CREATE INDEX documents_recency ON documents(opened DESC,hash DESC)")
            db.execSQL("CREATE TRIGGER document_insert AFTER INSERT ON documents BEGIN UPDATE ledger SET entries=entries+1 WHERE id=1; END")
            db.execSQL("CREATE TRIGGER document_delete AFTER DELETE ON documents BEGIN UPDATE ledger SET entries=entries-1 WHERE id=1; END")
            db.execSQL("CREATE TABLE settings (id INTEGER PRIMARY KEY CHECK(id=1), enabled INTEGER NOT NULL, bytes INTEGER NOT NULL, count INTEGER NOT NULL, tree TEXT)")
            db.execSQL("INSERT INTO settings VALUES(1,1,268435456,1000,NULL)")
            db.execSQL("INSERT INTO documents VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", arrayOf<Any?>(
                hash(1).hexToByteArray(), "Legacy", "application/pdf", 123, "content://original/1", null,
                17, 7, 2.5f, .2f, .8f, 3, 400, .25f, 1, 2, 0))
            if (version >= 2) {
                db.execSQL("ALTER TABLE documents ADD COLUMN hide_margins INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE documents SET view=0,preserve_images=1")
            }
            if (version >= 3) {
                db.execSQL("ALTER TABLE documents ADD COLUMN page_fraction REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE documents ADD COLUMN horizontal_pages INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE documents SET page_fraction=.375,horizontal_pages=1")
            }
            if (version >= 4) db.execSQL("ALTER TABLE documents ADD COLUMN notes_visible INTEGER NOT NULL DEFAULT 1")
            if (version >= 5) db.execSQL("ALTER TABLE documents ADD COLUMN paper_roughness INTEGER NOT NULL DEFAULT 0")
            if (version >= 6) {
                db.execSQL("ALTER TABLE documents ADD COLUMN sheet INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE documents ADD COLUMN sheet_x REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE documents ADD COLUMN sheet_y REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE documents ADD COLUMN sheet_zoom REAL NOT NULL DEFAULT 1")
            }
            if (version >= 7) db.execSQL("ALTER TABLE documents ADD COLUMN text_zoom REAL NOT NULL DEFAULT 1")
            if (version >= 8) {
                db.execSQL("ALTER TABLE documents ADD COLUMN text_horizontal_offset INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE documents ADD COLUMN text_horizontal_fraction REAL NOT NULL DEFAULT 0")
            }
            if (version >= 9) {
                db.execSQL("ALTER TABLE documents ADD COLUMN recent_revision INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE documents ADD COLUMN recent_visible INTEGER NOT NULL DEFAULT 1 CHECK(recent_visible IN (0,1))")
                db.execSQL("CREATE INDEX documents_visible_recency ON documents(recent_visible,opened DESC,hash DESC)")
            }
            if (version >= 10) {
                db.execSQL("ALTER TABLE documents ADD COLUMN paper_enabled INTEGER NOT NULL DEFAULT 0 CHECK(paper_enabled IN (0,1))")
                db.execSQL("ALTER TABLE documents ADD COLUMN tint_enabled INTEGER NOT NULL DEFAULT 0 CHECK(tint_enabled IN (0,1))")
                db.execSQL("UPDATE documents SET paper_enabled=1,tint_enabled=1,appearance=5 WHERE appearance=2")
            }
            db.version = version
        }
    }

    @Test fun paperAndTintRoundTripIndependentlyForEveryReadingMode() = database { name ->
        val expected = LinkedHashMap<String, DocumentState>()
        DocumentStore(context, name).use { store ->
            var nextHash = 20
            for (mode in ReadingMode.entries) for (paper in listOf(false, true)) for (tint in listOf(false, true)) {
                val key = hash(nextHash++)
                val requested = DocumentState(page = 4, viewport = ViewportState(2f, .3f, .6f, 1),
                    textPosition = TextPosition(120, .25f, 1.5f, 80, -.125f),
                    appearance = ThemeSettings(mode, ImageTreatment.DIM, 67, paper = paper, tint = tint),
                    hideMargins = true, pageFraction = .375f, horizontalPages = true, notesVisible = true,
                    sheetPosition = SheetPosition(2, 19.5, 27.5, 1.25f))
                val canonicalMode = if (mode == ReadingMode.SEPIA) ReadingMode.ADAPTIVE_LIGHT else mode
                val canonical = requested.copy(appearance = ThemeSettings(canonicalMode, ImageTreatment.DIM, 67,
                    paper = paper, tint = tint))
                expected[key] = canonical
                assertEquals("Legacy canonicalization must retain explicit flags", canonical,
                    store.open(key, metadata("$mode paper=$paper tint=$tint"), requested).state)
            }
            assertEquals(DocumentState(), store.open(hash(99), metadata("New document defaults")).state)
        }
        DocumentStore(context, name).use { store ->
            for ((key, state) in expected) {
                assertEquals("Stored controls, images and positions must survive reopen for $key", state, store.get(key)!!.state)
            }
            assertEquals(DocumentState(), store.get(hash(99))!!.state)
            assertEquals(expected.size.toLong() + 1, store.count())
        }
    }

    @Test fun imageTreatmentsRoundTripWithoutChangingReadingPosition() = database { name ->
        val viewport = ViewportState(2f, .3f, .6f, 1)
        DocumentStore(context, name).use { store ->
            for (treatment in ImageTreatment.entries) {
                store.open(hash(treatment.code + 1), metadata(), DocumentState(page = 4, viewport = viewport,
                    appearance = ThemeSettings(ReadingMode.SYSTEM, treatment), pageFraction = .375f, horizontalPages = true))
            }
        }
        DocumentStore(context, name).use { store ->
            for (treatment in ImageTreatment.entries) {
                val state = store.get(hash(treatment.code + 1))!!.state
                assertEquals(ThemeSettings(ReadingMode.SYSTEM, treatment), state.appearance)
                assertEquals(viewport, state.viewport)
                assertEquals(4, state.page)
                assertEquals(.375f, state.pageFraction, 0f)
                assertTrue(state.horizontalPages)
            }
        }
    }

    @Test fun mainThreadCannotOpenTheDatabase() = database { name ->
        val blocked = AtomicBoolean(false)
        DocumentStore(context, name).use { store ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                try { store.get(hash(1)) } catch (_: IllegalStateException) { blocked.set(true) }
            }
            assertTrue(blocked.get())
            assertFalse(context.getDatabasePath(name).exists())
        }
    }
}
