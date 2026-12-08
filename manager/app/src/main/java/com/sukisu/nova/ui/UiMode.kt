package com.sukisu.nova.ui

import androidx.compose.runtime.staticCompositionLocalOf

enum class UiMode(val value: String) {
    Miuix("miuix"),
    Material("material");

    companion object {
        /**
         * This build ships a single Material UI tree. The miuix widgets are still
         * compiled in, but nothing selects them any more, which is what keeps the
         * two trees from drifting apart after the DirtyFrag port.
         */
        @Suppress("UNUSED_PARAMETER")
        fun fromValue(value: String): UiMode = Material

        val DEFAULT_VALUE = Material.value
    }
}

val LocalUiMode = staticCompositionLocalOf { UiMode.Material }
