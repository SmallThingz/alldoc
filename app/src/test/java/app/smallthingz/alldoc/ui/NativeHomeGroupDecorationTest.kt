package app.smallthingz.alldoc.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeHomeGroupDecorationTest {
    @Test fun headingsAndRecoveryActionsBreakJoinedDocumentGroups() {
        val items = listOf(row("recent", NativeHomeKind.HEADER), row("a", NativeHomeKind.RECENT), row("b", NativeHomeKind.RECENT), row("books", NativeHomeKind.HEADER), row("c", NativeHomeKind.COVER), row("d", NativeHomeKind.COVER), row("retry", NativeHomeKind.ACTION), row("e", NativeHomeKind.COVER))
        assertEquals(listOf(1..2, 4..5, 7..7), nativeHomeDocumentGroups(items))
    }

    @Test fun membershipChangesDoNotKeepAnOldBoundary() {
        val before = listOf(row("a", NativeHomeKind.RECENT), row("b", NativeHomeKind.RECENT), row("section", NativeHomeKind.HEADER), row("c", NativeHomeKind.COVER))
        assertEquals(listOf(0..1, 3..3), nativeHomeDocumentGroups(before))
        val after = before.filterNot { it.key == "b" || it.key == "section" }
        assertEquals(listOf(0..1), nativeHomeDocumentGroups(after))
        assertEquals(emptyList<IntRange>(), nativeHomeDocumentGroups(emptyList()))
    }

    @Test fun enclosureOffsetsDependOnRowBoundariesAndFeaturedSpans() {
        val a = row("a", NativeHomeKind.RECENT)
        val b = row("b", NativeHomeKind.RECENT)
        val heading = row("section", NativeHomeKind.HEADER)
        val original = listOf(heading, a, b)
        assertTrue(sameHomeGroupLayout(original, listOf(heading, b, a.copy(title = "New caption"))))
        assertFalse(sameHomeGroupLayout(original, listOf(heading, a.copy(featured = true), b)))
        assertFalse(sameHomeGroupLayout(original, listOf(a, heading, b)))
        assertFalse(sameHomeGroupLayout(original, listOf(heading, a)))
    }

    private fun row(key: String, kind: NativeHomeKind) = NativeHomeItem(key, key, kind)
}
