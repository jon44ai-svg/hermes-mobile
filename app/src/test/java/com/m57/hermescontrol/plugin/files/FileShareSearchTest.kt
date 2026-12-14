package com.m57.hermescontrol.plugin.files

import com.m57.hermescontrol.data.model.ManagedFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileShareSearchTest {
    private fun entry(
        name: String,
        path: String,
    ): ManagedFileEntry = ManagedFileEntry(name = name, path = path)

    @Test
    fun `blank query matches everything`() {
        assertTrue(fuzzyMatch("", "report.pdf"))
        assertTrue(fuzzyMatch("   ", "report.pdf"))
    }

    @Test
    fun `substring match is case-insensitive`() {
        assertTrue(fuzzyMatch("PORT", "report.pdf"))
        assertTrue(fuzzyMatch("pdf", "report.pdf"))
        assertFalse(fuzzyMatch("doc", "report.pdf"))
    }

    @Test
    fun `subsequence match ignores gaps and case`() {
        // Not a substring, but r-p-t appear in order.
        assertTrue(fuzzyMatch("rpt", "report.pdf"))
        assertTrue(fuzzyMatch("rt", "report.pdf"))
        assertTrue(fuzzyMatch("pdf", "report.PDF"))
        // Characters out of order must not match: p appears after the only t, with no r after it.
        assertFalse(fuzzyMatch("ptr", "report.pdf"))
        // Missing characters must not match.
        assertFalse(fuzzyMatch("xlsx", "report.pdf"))
    }

    @Test
    fun `filter matches on name or path and keeps order`() {
        val entries =
            listOf(
                entry("notes.md", "docs/notes.md"),
                entry("report.pdf", "docs/2026/report.pdf"),
                entry("image.png", "assets/image.png"),
            )
        // Name match only.
        assertEquals(listOf("report.pdf"), entries.filterByFuzzyQuery("rep").map { it.name })
        // Path-only match: "2026" appears in the directory, not in any name.
        assertEquals(listOf("report.pdf"), entries.filterByFuzzyQuery("2026").map { it.name })
        // Several matches keep the listing order.
        assertEquals(listOf("notes.md", "image.png"), entries.filterByFuzzyQuery("m").map { it.name })
        // Blank query returns the list untouched.
        assertEquals(entries, entries.filterByFuzzyQuery("  "))
        // No match.
        assertTrue(entries.filterByFuzzyQuery("zzz").isEmpty())
    }
}
