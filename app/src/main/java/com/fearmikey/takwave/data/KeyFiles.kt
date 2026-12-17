// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.data

import android.content.Context
import android.net.Uri
import com.fearmikey.takwave.core.codec.AeadAlgorithm
import com.fearmikey.takwave.core.codec.AeadCipher
import com.fearmikey.takwave.core.codec.EciesCipher
import com.fearmikey.takwave.core.codec.KeyLoader
import com.fearmikey.takwave.core.codec.PayloadCipher
import java.io.File

/**
 * The keys the operator can import. Each lives in one app-private file. ECDH and ECIES each have
 * their own pair of files: an ECDH peer's public key is not a team key, and switching modes must
 * never put one in the other's place.
 */
enum class KeySlot(val fileName: String, val label: String, val kind: Kind) {
    SYMMETRIC("symmetric.key", "Shared key", Kind.SYMMETRIC),
    ECDH_PRIVATE("ecdh-private.pem", "Private key", Kind.PRIVATE),
    ECDH_PUBLIC("ecdh-peer-public.pem", "Peer's public key", Kind.PUBLIC),
    TEAM_PUBLIC("team-public.pem", "Team public key", Kind.PUBLIC),
    TEAM_PRIVATE("team-private.pem", "Team private key", Kind.PRIVATE),
    ;

    enum class Kind { SYMMETRIC, PRIVATE, PUBLIC }
}

/**
 * Imported key material. Files are kept in the app's private storage (`files/keys`), which other
 * apps cannot read and which is excluded from backups (`allowBackup="false"`). Keys are
 * validated on import, so a slot never holds something that cannot be used.
 */
class KeyFiles(context: Context) {
    private val appContext = context.applicationContext
    private val dir = File(appContext.filesDir, "keys")

    private fun file(slot: KeySlot) = File(dir, slot.fileName)

    private fun read(slot: KeySlot): ByteArray? = file(slot).takeIf { it.isFile }?.readBytes()

    /**
     * Reads the document at [uri], checks that it is a usable key for [slot] and stores it.
     * Returns a description of the key. Throws [IllegalArgumentException] with an operator-readable
     * reason when the file is not acceptable. Does file I/O: call off the main thread.
     */
    fun import(slot: KeySlot, uri: Uri): String {
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(KeyLoader.MAX_KEY_FILE_BYTES + 1)
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            buf.copyOf(n)
        } ?: throw IllegalArgumentException("could not open the selected file")
        require(bytes.size <= KeyLoader.MAX_KEY_FILE_BYTES) { "the file is too large to be a key" }
        // Store the canonical form for symmetric keys so hex/Base64 text is only parsed once.
        val toStore = if (slot.kind == KeySlot.Kind.SYMMETRIC) KeyLoader.symmetricKey(bytes) else bytes
        val description = describe(slot, toStore)
        dir.mkdirs()
        file(slot).writeBytes(toStore)
        return description
    }

    fun clear(slot: KeySlot) {
        file(slot).delete()
    }

    /** A non-secret description of the stored key, or null when the slot is empty. Does file I/O. */
    fun info(slot: KeySlot): String? {
        val bytes = read(slot) ?: return null
        return try {
            describe(slot, bytes)
        } catch (e: Exception) {
            "unreadable (${e.message})"
        }
    }

    private fun describe(slot: KeySlot, bytes: ByteArray): String = when (slot.kind) {
        KeySlot.Kind.SYMMETRIC -> KeyLoader.symmetricKey(bytes).let { "${it.size * 8}-bit key, id ${KeyLoader.fingerprint(it)}" }
        // Never fingerprint a private key: the id would be derived from secret material.
        KeySlot.Kind.PRIVATE -> "${KeyLoader.describe(KeyLoader.privateKey(bytes))} private key"
        KeySlot.Kind.PUBLIC -> KeyLoader.publicKey(bytes).let { "${KeyLoader.describe(it)} public key, id ${KeyLoader.fingerprint(it)}" }
    }

    /**
     * Up to 0.4.1, ECDH and ECIES shared one private and one public key file, so switching modes
     * silently reused an ECDH peer key as the team key. Those files are handed to [mode] the first
     * time it is shown or used: the mode that is selected when the operator next opens Security
     * or starts the gateway, which is the mode they were imported for unless the operator switched
     * modes before updating. A slot of [mode] that already holds a key keeps it. Does file I/O.
     */
    @Synchronized
    fun adoptLegacyKeys(mode: EncryptionMode) {
        val (private, public) = when (mode) {
            EncryptionMode.ECDH_PAIR -> KeySlot.ECDH_PRIVATE to KeySlot.ECDH_PUBLIC
            EncryptionMode.ECIES_TEAM -> KeySlot.TEAM_PRIVATE to KeySlot.TEAM_PUBLIC
            else -> return
        }
        adopt(File(dir, LEGACY_PRIVATE), file(private))
        adopt(File(dir, LEGACY_PUBLIC), file(public))
    }

    private fun adopt(legacy: File, target: File) {
        if (legacy.isFile && !target.exists()) legacy.renameTo(target)
    }

    /**
     * Builds the payload cipher for the current settings, or null when encryption is off.
     * Throws [IllegalArgumentException] describing what is missing or wrong.
     */
    fun buildCipher(settings: Settings): PayloadCipher? {
        val algorithm = when (settings.cipher) {
            CipherChoice.AES_GCM -> AeadAlgorithm.AES_GCM
            CipherChoice.CHACHA20_POLY1305 -> AeadAlgorithm.CHACHA20_POLY1305
        }
        fun need(slot: KeySlot): ByteArray =
            read(slot) ?: throw IllegalArgumentException("no ${slot.label.lowercase()} has been imported")
        adoptLegacyKeys(settings.encryption)
        return try {
            when (settings.encryption) {
                EncryptionMode.OFF -> null
                EncryptionMode.PASSPHRASE -> {
                    require(settings.passphrase.isNotEmpty()) { "no passphrase is set" }
                    AeadCipher(KeyLoader.fromPassphrase(settings.passphrase.toCharArray()), algorithm, "passphrase")
                }
                EncryptionMode.KEY_FILE -> AeadCipher(KeyLoader.symmetricKey(need(KeySlot.SYMMETRIC)), algorithm, "key file")
                EncryptionMode.ECDH_PAIR -> {
                    val peer = KeyLoader.publicKey(need(KeySlot.ECDH_PUBLIC))
                    val own = KeyLoader.privateKey(need(KeySlot.ECDH_PRIVATE))
                    AeadCipher(KeyLoader.ecdhSharedKey(own, peer), algorithm, "ECDH with peer ${KeyLoader.fingerprint(peer)}")
                }
                EncryptionMode.ECIES_TEAM -> {
                    val team = KeyLoader.publicKey(need(KeySlot.TEAM_PUBLIC))
                    val own = read(KeySlot.TEAM_PRIVATE)?.let { KeyLoader.privateKey(it) }
                    EciesCipher(team, own)
                }
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            // Typically NoSuchAlgorithmException: the platform lacks X25519 or ChaCha20.
            throw IllegalArgumentException("this Android version does not support the selected algorithm (${e.message})")
        }
    }

    private companion object {
        /** The shared key files of 0.4.1 and earlier; see [adoptLegacyKeys]. */
        const val LEGACY_PRIVATE = "private.pem"
        const val LEGACY_PUBLIC = "public.pem"
    }
}
