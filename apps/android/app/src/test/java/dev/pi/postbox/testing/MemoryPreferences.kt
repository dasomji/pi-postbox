package dev.pi.postbox.testing

import android.content.SharedPreferences
import java.lang.reflect.Proxy

internal class MemoryPreferences {
    val values = mutableMapOf<String, Any?>()
    var writes = 0
    var failWrites = false
    var throwReads = false
    val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
        if (throwReads && method.name.startsWith("get")) error("unavailable")
        when (method.name) {
            "getString" -> (values[args[0]] ?: args[1]) as String?
            "getStringSet" -> values[args[0]] ?: args[1]
            "getAll" -> values.toMap()
            "contains" -> values.containsKey(args[0])
            "edit" -> editor()
            else -> error(method.name)
        }
    } as SharedPreferences
    private fun editor(): SharedPreferences.Editor {
        val pending = values.toMutableMap()
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
            when (method.name) {
                "putString", "putStringSet" -> { pending[args[0] as String] = args[1]; editor }
                "remove" -> { pending.remove(args[0]); editor }
                "clear" -> { pending.clear(); editor }
                "commit", "apply" -> {
                    writes++
                    if (!failWrites) { values.clear(); values.putAll(pending) }
                    if (method.name == "commit") !failWrites else null
                }
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        return editor
    }
}
