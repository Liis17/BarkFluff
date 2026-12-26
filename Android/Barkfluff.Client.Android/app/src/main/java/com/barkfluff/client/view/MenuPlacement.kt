package com.barkfluff.client.view

import kotlin.math.roundToInt

internal data class MenuBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
internal data class MenuPlacement(val x: Int, val y: Int, val fromBottom: Boolean)

/** Coordinates are local to the window overlay. The menu has already been measured within [safe]. */
internal fun placeMenu(
    safe: MenuBounds,
    anchor: MenuBounds,
    width: Int,
    height: Int,
    alignRight: Boolean,
    density: Float,
    touch: Pair<Int, Int>? = null,
): MenuPlacement {
    val x: Int
    val y: Int
    val fromBottom: Boolean
    if (touch != null) {
        // Leave room beside the finger and keep the last actions within reach on tall menus.
        val gap = (20 * density).roundToInt()
        val reach = (192 * density).roundToInt()
        x = touch.first - gap - width
        y = touch.second - (height - reach).coerceAtLeast(0)
        fromBottom = touch.second > y.coerceIn(safe.top, safe.bottom - height) + height / 2
    } else {
        x = if (alignRight) anchor.right - width else anchor.left
        val below = safe.bottom - anchor.top
        val above = anchor.bottom - safe.top
        fromBottom = below < height && above > below
        y = if (fromBottom) anchor.bottom - height else anchor.top
    }
    return MenuPlacement(
        x.coerceIn(safe.left, safe.right - width),
        y.coerceIn(safe.top, safe.bottom - height),
        fromBottom,
    )
}
