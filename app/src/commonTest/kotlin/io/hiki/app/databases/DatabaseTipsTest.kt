package io.hiki.app.databases

import io.hiki.app.data.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Shift+click "+ New" tip's counter and its "Don't show again" ([DatabaseTips]). */
class DatabaseTipsTest {
    @Test
    fun theTipShowsAtMostThreeTimes() {
        val tips = DatabaseTips()
        repeat(DatabaseTips.MAX_SHOWN) { assertTrue(tips.takeShiftNewTip()) }
        assertFalse(tips.takeShiftNewTip())
    }

    @Test
    fun hidingTheTipIsForever() {
        val storage = InMemoryKeyValueStorage()
        val tips = DatabaseTips(storage)
        assertTrue(tips.takeShiftNewTip())
        tips.hideShiftNewTip()
        assertFalse(tips.takeShiftNewTip())
        // A new session on the same device reads it back.
        assertFalse(DatabaseTips(storage).takeShiftNewTip())
    }
}
