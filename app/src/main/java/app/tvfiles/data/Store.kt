package app.tvfiles.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

val AppJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun atomicWrite(file: File, text: String) {
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(file)) {
        file.writeText(text)
        tmp.delete()
    }
}

enum class Proto(val label: String, val short: String, val defaultPort: Int) {
    SMB("SMB (Windows / Samba / NAS share)", "SMB", 445),
    FTP("FTP", "FTP", 21),
    FTPS("FTPS (FTP over TLS)", "FTPS", 21),
    SFTP("SFTP (SSH)", "SFTP", 22),
    WEBDAV("WebDAV (http)", "WebDAV", 80),
    WEBDAVS("WebDAV (https)", "WebDAVS", 443),
}

@Serializable
data class Connection(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val proto: Proto = Proto.SMB,
    val host: String = "",
    val port: Int = 0,
    val path: String = "",
    val username: String = "",
    val domain: String = "",
    val anonymous: Boolean = false,
    val savePassword: Boolean = true,
    val passwordEnc: String? = null,
    val keyPath: String = "",
    val trustAllCerts: Boolean = false,
) {
    /** The saved password, decrypted, or null if none is stored. */
    fun password(): String? =
        if (savePassword && passwordEnc != null) CryptoBox.decrypt(passwordEnc) else null

    val effectivePort: Int get() = if (port > 0) port else proto.defaultPort
}

@Serializable
data class Bookmark(val name: String, val connId: String, val path: String)

object Connections {
    private lateinit var file: File
    val list = MutableStateFlow<List<Connection>>(emptyList())

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "connections.json")
        list.value = runCatching { AppJson.decodeFromString<List<Connection>>(file.readText()) }
            .getOrDefault(emptyList())
    }

    fun get(id: String): Connection? = list.value.find { it.id == id }

    fun save(c: Connection) {
        val l = list.value.toMutableList()
        val i = l.indexOfFirst { it.id == c.id }
        if (i >= 0) l[i] = c else l += c
        list.value = l
        persist()
    }

    fun delete(id: String) {
        list.value = list.value.filter { it.id != id }
        persist()
        Bookmarks.removeForConnection(id)
    }

    private fun persist() = runCatching { atomicWrite(file, AppJson.encodeToString(list.value)) }
}

object Bookmarks {
    private lateinit var file: File
    val list = MutableStateFlow<List<Bookmark>>(emptyList())

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "bookmarks.json")
        list.value = runCatching { AppJson.decodeFromString<List<Bookmark>>(file.readText()) }
            .getOrDefault(emptyList())
    }

    fun add(b: Bookmark) {
        if (list.value.any { it.connId == b.connId && it.path == b.path }) return
        list.value = list.value + b
        persist()
    }

    fun remove(b: Bookmark) {
        list.value = list.value.filter { it != b }
        persist()
    }

    fun removeForConnection(id: String) {
        list.value = list.value.filter { it.connId != id }
        persist()
    }

    private fun persist() = runCatching { atomicWrite(file, AppJson.encodeToString(list.value)) }
}

/** Encrypts saved passwords with an AES-256-GCM key that never leaves the Android Keystore. */
object CryptoBox {
    private const val ALIAS = "tvfiles_credentials"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    fun decrypt(s: String): String? = try {
        val (iv, ct) = s.split(":", limit = 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        String(c.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}

enum class SortBy(val label: String) { NAME("Name"), SIZE("Size"), DATE("Date modified"), TYPE("Type") }

enum class Conflict(val label: String) {
    RENAME("Keep both (rename new)"), OVERWRITE("Overwrite"), SKIP("Skip existing")
}

@Serializable
data class AppSettings(
    val showHidden: Boolean = false,
    val sortBy: SortBy = SortBy.NAME,
    val sortDesc: Boolean = false,
    val foldersFirst: Boolean = true,
    val grid: Boolean = false,
    val conflict: Conflict = Conflict.RENAME,
    val confirmDelete: Boolean = true,
    val webPort: Int = 8080,
    val pinHash: String? = null,
    val thumbnails: Boolean = true,
    val resumePlayback: Boolean = true,
)

object Prefs {
    private lateinit var file: File
    val flow = MutableStateFlow(AppSettings())
    val current: AppSettings get() = flow.value

    fun init(ctx: Context) {
        file = File(ctx.filesDir, "settings.json")
        flow.value = runCatching { AppJson.decodeFromString<AppSettings>(file.readText()) }
            .getOrDefault(AppSettings())
    }

    fun update(f: (AppSettings) -> AppSettings) {
        flow.value = f(flow.value)
        runCatching { atomicWrite(file, AppJson.encodeToString(flow.value)) }
    }

    fun hashPin(pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("tvfiles:$pin".toByteArray())
            .joinToString("") { "%02x".format(it) }
}
