package com.jarvis.ui.themes

import com.jarvis.ui.theme.JarvisThemeModule

/** 当前唯一可选的界面。旧主题 id 由调用方统一回落到此主题，用户数据不变。 */
internal object JarvisThemes {
    val all: List<JarvisThemeModule> = listOf<JarvisThemeModule>(
        MistNightTheme()
    )

    /** 未知 id（含已删除赛博主题的历史持久化值）返回 null，调用方必须回落到 [default]。 */
    fun byId(id: String): JarvisThemeModule? = all.firstOrNull { it.id == id }

    fun default(): JarvisThemeModule = all.first()
}
