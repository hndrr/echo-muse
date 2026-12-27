package dev.hndr.echomuse.youtube

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.security.MessageDigest

/** Private, non-backed-up device preferences. Names and search credentials follow the pairing. */
internal class YouTubeLibrary(private val context: Context, owner: String) {
    private val prefs = context.getSharedPreferences("youtube", Context.MODE_PRIVATE)
    private val prefix = "$owner/"
    private val names = prefix + "alias/"

    var apiKey: String
        get() = prefs.getString(prefix + "api", "").orEmpty()
        set(value) { prefs.edit().putString(prefix + "api", value).apply() }

    fun saved() = prefs.all.filterKeys { it.startsWith(names) }.values.mapNotNull { value ->
        runCatching {
            val json = JSONObject(value as String)
            Selection(Kind.valueOf(json.getString("kind")), json.getString("id"), json.getString("name"))
        }.getOrNull()
    }.sortedBy { it.title }

    fun save(item: Selection, name: String) {
        val json = JSONObject().put("kind", item.kind.name).put("id", item.id).put("name", name)
        prefs.edit().putString(names + aliasKey(name), json.toString()).apply()
    }

    fun remove(name: String) {
        prefs.edit().remove(names + aliasKey(name)).apply()
    }

    fun clear() {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        editor.apply()
    }

    fun search(key: String): YouTubeSearch {
        val pkg = context.packageName
        val signer = context.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners?.firstOrNull()
        val fingerprint = signer?.let {
            MessageDigest.getInstance("SHA-1").digest(it.toByteArray()).joinToString("") { byte -> "%02X".format(byte) }
        }.orEmpty()
        return YouTubeSearch(key, pkg, fingerprint)
    }
}
