package net.sbo.mod.test

import net.sbo.mod.utils.overlay.HudBounds
import net.sbo.mod.utils.overlay.chatBounds
import net.sbo.mod.utils.overlay.nearestFree
import net.sbo.mod.utils.overlay.positionForChat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OverlayLayoutTest {
    private val chat = requireNotNull(chatBounds(450, 320, 1f, 20, 9))

    @Test
    fun chatUsesOnlyOccupiedRowsAndScalesThePaddedBackground() {
        assertNull(chatBounds(450, 320, 1f, 0, 9))
        assertEquals(HudBounds(0f, 230f, 332f, 180f), chat)
        assertEquals(HudBounds(0f, 398f, 166f, 12f), chatBounds(450, 160, 0.5f, 2, 12))
    }

    @Test
    fun overlappingStatsAndChainsStayPutAboveChat() {
        val stats = HudBounds(198.42f, 10.722656f, 240f, 130f)
        val chains = HudBounds(201.26f, 140.16992f, 120f, 30f)
        assertTrue(stats.intersects(chains))
        val bases = listOf(stats, chains, HudBounds(332f, 230f, 100f, 90f))
        assertEquals(bases, positionForChat(bases, chat, 800f, 450f))
    }

    @Test
    fun chatReservesLaterOverlaysAndTheInputBeforeRelocating() {
        val obscuring = HudBounds(310f, 390f, 80f, 30f)
        val fixed = HudBounds(334f, 390f, 80f, 30f)
        val (moved, unchanged) = positionForChat(listOf(obscuring, fixed), chat, 800f, 450f)
        assertEquals(fixed, unchanged)
        assertFalse(moved.intersects(chat))
        assertFalse(moved.intersects(fixed))
        assertTrue(moved.bottom <= 434f)
    }

    @Test
    fun stackedEditorElementsGetDistinctSpotsWhenSpacePermits() {
        val existing = HudBounds(0f, 0f, 100f, 50f)
        val second = requireNotNull(existing.nearestFree(800f, 450f, listOf(existing)))
        assertEquals(existing.copy(y = 52f), second)
        val third = requireNotNull(existing.nearestFree(800f, 450f, listOf(existing, second)))
        assertFalse(third.intersects(existing))
        assertFalse(third.intersects(second))
        assertNull(existing.nearestFree(100f, 50f, listOf(existing)))
    }
}
