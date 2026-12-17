package com.usefulunpacker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewFilterTest {
    private fun entry(path: String, name: String = path.substringAfterLast('/')) =
        ArchiveEntry(path, name, 42, false, false, path.count { it == '/' })

    @Test fun matchesNameAndPathIgnoringCaseAndWhitespace() {
        val nested = entry("scenario/start.ks")
        assertTrue(previewEntryMatches(nested, ""))
        assertTrue(previewEntryMatches(nested, "   "))
        assertTrue(previewEntryMatches(nested, "START"))
        assertTrue(previewEntryMatches(nested, " scenario "))
        assertTrue(previewEntryMatches(nested, ".ks"))
        assertFalse(previewEntryMatches(nested, "readme"))
    }

    @Test fun emptyQueryMatchesDirectoryEntriesToo() {
        val dir = ArchiveEntry("images", "images", 0, true, false, 0)
        assertTrue(previewEntryMatches(dir, "imag"))
        assertTrue(previewEntryMatches(dir, " "))
        assertFalse(previewEntryMatches(dir, "nested"))
    }
}
