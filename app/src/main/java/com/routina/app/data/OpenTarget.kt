package com.routina.app.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Dot 把 App 叫出來時要直接到哪一頁；畫面看到後就清掉 */
object OpenTarget {
    enum class Page { PROGRAMS, MACROS, DOT_SETTINGS }

    var page by mutableStateOf<Page?>(null)
}
