package dev.hndr.echomuse.household

import android.content.SharedPreferences

// Recreate the preferences facade from saved values to simulate process restarts.
internal fun householdPreferences(
    saved: java.util.concurrent.ConcurrentHashMap<String, Any>, commitSucceeds: Boolean = true, onRemove: () -> Unit = {},
): SharedPreferences {
    val type = SharedPreferences::class.java
    val changes = mutableMapOf<String, Any?>()
    return java.lang.reflect.Proxy.newProxyInstance(type.classLoader,
        arrayOf(type, SharedPreferences.Editor::class.java)) { proxy, method, args ->
        when (method.name) {
            "getAll" -> saved.toMap()
            "edit" -> proxy
            "putString", "putBoolean" -> { changes[args[0] as String] = args[1]; proxy }
            "remove" -> { changes[args[0] as String] = null; proxy }
            "apply", "commit" -> {
                changes.forEach { (key, value) -> if (value == null) saved.remove(key) else saved[key] = value }
                val removing = "resume" in changes && changes["resume"] == null
                changes.clear()
                if (removing) onRemove()
                method.name == "apply" || commitSucceeds
            }
            else -> error("Unexpected preference call: ${method.name}")
        }
    } as SharedPreferences
}
