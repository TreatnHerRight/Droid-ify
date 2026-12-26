package com.looker.droidify.work

import android.content.Context
import android.provider.DocumentsContract
import io.mockk.mockk
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class AutoBackupManagerTest {

    @Test
    fun `filterBackupEntries skips directory entries and non-matching names`() {
        val context = mockk<Context>(relaxed = true)
        val manager = AutoBackupManager(context)
        val entries = listOf(
            Triple("droidify-backup-2026-12-26.json", "doc-1", "application/json"),
            Triple("droidify-backup-2026-12-25.json", "doc-2", DocumentsContract.Document.MIME_TYPE_DIR),
            Triple("unrelated.txt", "doc-3", "text/plain"),
            Triple("droidify-backup-2026-12-24.json", "doc-4", null),
        )

        val filtered = manager.filterBackupEntries(entries)
        assertEquals(
            listOf(
                "droidify-backup-2026-12-26.json" to "doc-1",
                "droidify-backup-2026-12-24.json" to "doc-4",
            ),
            filtered,
        )
    }
}
