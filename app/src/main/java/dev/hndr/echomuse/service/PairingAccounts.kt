package dev.hndr.echomuse.service

import jp.nuits.muse.protocol.AvatarAssets
import jp.nuits.muse.protocol.AvatarSync
import jp.nuits.muse.protocol.GadgetStateStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class PairingAccount(val directory: File) {
    val store = GadgetStateStore(directory)
    val id get() = directory.name
    val identity by lazy { store.loadOrCreateIdentity() }

    private val displayName = File(directory, "muse-name")

    fun label(): String = try {
        displayName.readText().trim().ifBlank { identity.bleName }
    } catch (_: IOException) {
        identity.bleName
    }

    // Read-only, so accounts without a live connection keep their last avatar.
    fun avatar(): AvatarAssets {
        val pairing = store.loadPairing() ?: return AvatarAssets()
        return AvatarSync.loadCached(directory, pairing.pairingId).withLegacyMedia(directory, pairing.pairingId)
    }

    fun clearName() {
        displayName.delete()
    }

    fun rememberName(name: String) {
        if (name.isBlank()) return
        try {
            displayName.writeText(name)
        } catch (_: IOException) {
            // The Bluetooth name remains available if the display name cannot be cached.
        }
    }
}

// The original installation stays in files/musegadget. Each additional account
// owns an independent SDK store, including its identity and avatar cache.
internal class PairingAccounts(
    private val files: File,
    private val clearHousehold: (String) -> Unit = {},
) {
    private val folder = File(files, "accounts")
    private val selection = File(files, "selected-account")
    private val primary = PairingAccount(File(files, "musegadget"))
    private val accounts = mutableListOf(primary)
    @Volatile
    var selected: PairingAccount
        private set
    @Volatile
    var adding: PairingAccount? = null
        private set

    init {
        folder.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.forEach { dir ->
            if (File(dir, "registered").exists()) accounts.add(PairingAccount(dir))
        }
        val id = runCatching { selection.readText() }.getOrNull()
        selected = accounts.firstOrNull { it.id == id } ?: primary
    }

    // A new registration gets a different pairing ID, even in the same SDK store.
    fun clearIfRemoved(store: GadgetStateStore, owner: String) {
        if (owner.isBlank() || store.pairingMatchesOwner(owner) || store.hasUnreadablePairing()) return
        clearHousehold(owner)
        val peers = synchronized(this) { accounts.mapNotNull { it.store.loadPairing()?.pairingId } }
        DuoThreads.removeOwner(files, owner, peers)
    }

    @Synchronized
    fun available(): List<PairingAccount> = accounts.filter { it.store.loadPairing() != null }

    // Ordered from the account after the selected one, wrapping around.
    @Synchronized
    fun others(): List<PairingAccount> {
        val current = accounts.indexOf(selected)
        return (accounts.drop(current + 1) + accounts.take(current)).filter { it.store.loadPairing() != null }
    }

    @Synchronized
    fun begin(): PairingAccount {
        check(adding == null)
        val candidate = PairingAccount(File(folder, UUID.randomUUID().toString()))
        adding = candidate
        selected.store.loadSdkToken()?.let { candidate.store.saveSdkToken(it) }
        return candidate
    }

    @Synchronized
    fun cancel() {
        val candidate = adding ?: return
        adding = null
        candidate.directory.deleteRecursively()
    }

    @Synchronized
    fun register(candidate: PairingAccount, pairingId: String): Boolean {
        if (adding !== candidate || !candidate.store.pairingMatchesOwner(pairingId)) return false
        if (!File(candidate.directory, "registered").createNewFile()) return false
        accounts.add(candidate)
        adding = null
        return true
    }

    // Called only after the new control link registers. A failed switch or
    // process restart during connection must keep the last working selection.
    @Synchronized
    fun select(account: PairingAccount): Boolean {
        if (account !in accounts || account.store.loadPairing() == null) return false
        return try {
            val temp = File(files, "selected-account.tmp")
            temp.writeText(account.id)
            Files.move(temp.toPath(), selection.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            selected = account
            true
        } catch (_: IOException) {
            false
        }
    }
}
