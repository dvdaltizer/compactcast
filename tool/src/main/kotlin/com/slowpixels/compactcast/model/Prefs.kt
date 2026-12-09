package com.slowpixels.compactcast.model

import java.io.File
import java.util.Properties

/**
 * The few calls of Android's SharedPreferences the Kompakt's settings use, kept in a properties file of the tool's
 * own (the kit gives no SharedPreferences). Written whole or not at all ([writeWhole]), on the caller's thread: a
 * settings file is a few kilobytes.
 */
class Prefs(private val file: File) {
    private val map = LinkedHashMap<String, String>()

    init {
        runCatching {
            if (file.exists()) Properties().apply { file.reader(Charsets.UTF_8).use { load(it) } }.forEach { (k, v) -> map[k.toString()] = v.toString() }
        }
    }

    val all: Map<String, String> @Synchronized get() = HashMap(map)
    @Synchronized fun contains(k: String) = map.containsKey(k)
    @Synchronized fun getString(k: String, def: String?): String? = map[k] ?: def
    @Synchronized fun getBoolean(k: String, def: Boolean) = map[k]?.toBooleanStrictOrNull() ?: def
    @Synchronized fun getInt(k: String, def: Int) = map[k]?.toIntOrNull() ?: def
    @Synchronized fun getLong(k: String, def: Long) = map[k]?.toLongOrNull() ?: def
    @Synchronized fun getFloat(k: String, def: Float) = map[k]?.toFloatOrNull() ?: def
    @Synchronized fun getStringSet(k: String, def: Set<String>?): Set<String>? =
        map[k]?.let { s -> if (s.isEmpty()) emptySet() else s.split('\u001f').toSet() } ?: def

    fun edit() = Editor()

    inner class Editor {
        private val put = LinkedHashMap<String, String?>()
        fun putString(k: String, v: String?) = apply { put[k] = v }
        fun putBoolean(k: String, v: Boolean) = apply { put[k] = v.toString() }
        fun putInt(k: String, v: Int) = apply { put[k] = v.toString() }
        fun putLong(k: String, v: Long) = apply { put[k] = v.toString() }
        fun putFloat(k: String, v: Float) = apply { put[k] = v.toString() }
        fun putStringSet(k: String, v: Set<String>?) = apply { put[k] = v?.joinToString("\u001f") }
        fun remove(k: String) = apply { put[k] = null }
        fun apply() { commit() }
        fun commit(): Boolean = synchronized(this@Prefs) {
            for ((k, v) in put) if (v == null) map.remove(k) else map[k] = v
            val text = java.io.StringWriter().also { w -> Properties().apply { putAll(map) }.store(w, null) }.toString()
            writeWhole(file, text)
        }
    }
}
