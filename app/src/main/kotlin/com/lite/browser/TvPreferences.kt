package com.lite.browser

object TvPreferences {
    fun wrap(base: android.content.Context): android.content.Context {
        val mode = base.getSharedPreferences("lite", 0).getString("tv_theme", "dark")
        val config = android.content.res.Configuration(base.resources.configuration)
        config.uiMode = (config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (mode == "light") android.content.res.Configuration.UI_MODE_NIGHT_NO else android.content.res.Configuration.UI_MODE_NIGHT_YES
        return base.createConfigurationContext(config)
    }
    fun exceptions(context: android.content.Context): Set<String> =
        context.getSharedPreferences("lite", 0).getStringSet("tv_http_origins", emptySet())!!.toSet()
    fun allows(context: android.content.Context, url: String): Boolean =
        exceptions(context).any { HttpExceptionRules.matches(it, url) }
    fun save(context: android.content.Context, origins: Set<String>) {
        context.getSharedPreferences("lite", 0).edit().putStringSet("tv_http_origins", origins.toSet()).apply()
    }
}
