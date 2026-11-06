package com.jarvis.ui.themes

import com.jarvis.ui.theme.JarvisThemeModule

/**
 * 5 套主题的唯一装配点（晨光便当 morning_bento 已按用户要求移除并删除源文件，先例同 neon_cyber，
 * 留档见 artwork/themes-v2/README.md；新接入雾夜缠影 mist_night）。
 *
 * legacyOrder（= LegacyThemeMigration.legacyThemeOrder）是旧枚举迁移契约，一个字不许改，仍含
 * morning_bento；因此它与本列表不再逐位一致——落到 morning_bento 的旧值经装配层回落 default()。
 * 新增主题只能追加在最后，不能插队（mist_night 即追加于末位）。
 *
 * 注意 DeepNightTheme / SakuraNightTheme / MistNightTheme 是 internal class（需要实例化），
 * 其余 2 套（PaperMinimalTheme、InkMoonTheme）是 internal object（单例），按各自形态引用。
 */
internal object JarvisThemes {
    val all: List<JarvisThemeModule> = listOf<JarvisThemeModule>(
        DeepNightTheme(),      // 0 deep_night
        PaperMinimalTheme,     // 1 paper_minimal
        InkMoonTheme,          // 3 ink_moon
        SakuraNightTheme(),    // 4 sakura_night
        MistNightTheme()       // mist_night（legacyOrder 之外，追加在最后是持久化契约）
    )

    /** 未知 id（含已删除赛博主题的历史持久化值）返回 null，调用方必须回落到 [default]。 */
    fun byId(id: String): JarvisThemeModule? = all.firstOrNull { it.id == id }

    /** 默认主题：deep_night（旧 JarvisTheme 的 ordinal 0，也是迁移越界时的回落目标）。 */
    fun default(): JarvisThemeModule = byId("deep_night") ?: all.first()
}
