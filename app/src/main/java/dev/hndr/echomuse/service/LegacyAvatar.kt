package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.AvatarAssets
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Read 0.1 media until the SDK replaces the manifest. Never rewrite a live SDK cache. */
internal fun AvatarAssets.withLegacyMedia(dir: File, owner: String): AvatarAssets {
    if (hasAnyMedia || owner.isBlank()) return this
    val avatar = dir.resolve("avatar")
    val manifest = avatar.resolve("manifest.json")
    if (!Files.isRegularFile(manifest.toPath(), LinkOption.NOFOLLOW_LINKS)) return this
    val data = try {
        JSONObject(manifest.readText())
    } catch (_: IOException) {
        return this
    } catch (_: JSONException) {
        return this
    }
    if (data.opt("owner_key") != owner || listOf("still", "idle", "waking", "working").any(data::has)) return this

    fun media(kind: String, filename: String): File? = avatar.resolve(filename).takeIf {
        data.opt("has_$kind") == true && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) && it.length() > 0
    }
    val still = media("still", "still.bin")
    val idle = media("idle", "idle.mp4")
    val legacy = AvatarAssets(
        ownerKey = owner,
        revision = data.optString("revision", ""),
        stillFile = still,
        idleClip = idle,
        wakingClip = media("waking", "waking.mp4"),
        workingClip = media("working", "working.mp4"),
        stillVersion = if (still == null) 0 else data.optLong("still_version", 0),
        idleVersion = if (idle == null) 0 else data.optLong("idle_version", 0),
    )
    return if (legacy.hasAnyMedia) legacy else this
}
