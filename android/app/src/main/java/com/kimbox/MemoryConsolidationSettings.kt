package com.kimbox

import android.content.Context

object MemoryConsolidationSettings {
    private const val PREFS = "memory-consolidation-settings"
    private const val ENABLED = "enabled"
    private const val MODEL = "model"
    private const val THINKING = "thinking"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(ENABLED, false) }.getOrDefault(false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean =
        runCatching { prefs(context).edit().putBoolean(ENABLED, enabled).commit() }.getOrDefault(false)

    fun model(context: Context): String =
        runCatching { prefs(context).getString(MODEL, "").orEmpty() }.getOrDefault("")

    fun thinking(context: Context): String =
        runCatching { prefs(context).getString(THINKING, "").orEmpty() }.getOrDefault("")

    fun setModelConfig(context: Context, model: String, thinking: String): Boolean {
        val cleanModel = model.trim()
        val cleanThinking = thinking.trim()
        if (cleanModel.length > 200 || cleanThinking.length > 40) return false
        return runCatching {
            prefs(context).edit()
                .putString(MODEL, cleanModel)
                .putString(THINKING, cleanThinking)
                .commit()
        }.getOrDefault(false)
    }
}
