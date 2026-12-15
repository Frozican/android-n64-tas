package de.frozican.n64tas

/** In-code localization. Default German; switch in hamburger menu settings. */
object L {
    var lang: String = "de"
    val isEn get() = lang == "en"
    fun t(de: String, en: String): String = if (isEn) en else de
}
