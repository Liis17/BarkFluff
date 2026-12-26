package com.barkfluff.client.view

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPlacementTest {
    private val safe = MenuBounds(6, 30, 394, 770)
    private val button = MenuBounds(340, 40, 388, 88)

    @Test fun overflowAlignsWithTopAndEndOfButton() {
        assertEquals(MenuPlacement(168, 40, false), placeMenu(safe, button, 220, 300, true, 1f))
    }

    @Test fun bottomButtonOpensUpwardsAgainstItsBottomEdge() {
        val bottom = MenuBounds(10, 690, 58, 738)
        assertEquals(MenuPlacement(10, 438, true), placeMenu(safe, bottom, 220, 300, false, 1f))
    }

    @Test fun shortMenuStartsBesideTouchRegardlessOfBubbleWidth() {
        val tap = 350 to 300
        val expected = MenuPlacement(110, 300, false)
        assertEquals(expected, placeMenu(safe, button, 220, 120, true, 1f, tap))
        assertEquals(expected, placeMenu(safe, safe, 220, 120, false, 1f, tap))
    }

    @Test fun tallMenuKeepsLowerActionsWithinReachAtScreenDensity() {
        val large = MenuBounds(12, 60, 788, 1540)
        assertEquals(MenuPlacement(220, 584, true),
            placeMenu(large, button, 440, 800, true, 2f, 700 to 1000))
    }

    @Test fun keyboardAndCutoutConstrainTouchAndOpeningDirection() {
        val window = MenuBounds(65, 40, 685, 280)
        assertEquals(MenuPlacement(65, 80, true),
            placeMenu(window, button, 200, 200, false, 1f, 20 to 310))
        assertEquals(MenuPlacement(485, 40, false),
            placeMenu(window, button, 200, 200, false, 1f, 750 to 10))
    }

    @Test fun measuredMenusAlwaysStayInsideEvenWhenTheyFillTheViewport() {
        for (h in listOf(1, 55, 250, 740)) for (w in listOf(1, 210, 388)) {
            for (x in listOf(-10, 150, 420)) for (y in listOf(-10, 390, 805)) {
                val anchor = MenuBounds(x, y, x + 48, y + 48)
                for (point in listOf(null, x to y)) {
                    val p = placeMenu(safe, anchor, w, h, true, 1f, point)
                    assertTrue(p.x >= safe.left && p.x + w <= safe.right)
                    assertTrue(p.y >= safe.top && p.y + h <= safe.bottom)
                }
            }
        }
    }
}
