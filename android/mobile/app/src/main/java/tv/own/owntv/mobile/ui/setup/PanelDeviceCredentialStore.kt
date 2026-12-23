package tv.own.owntv.mobile.ui.setup

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Installation identity plus the bearer token. The token is always returned in memory only. */
internal data class PanelDeviceCredentials(
    val deviceId: String,
    val token: String,
    val lastActiveApprovalAtMillis: Long = 0L,
)

/**
 * Stores a random per-installation identity and token without putting the token in plaintext storage.
 *
 * The token and last successful active approval time are encrypted together with an AES-GCM key
 * generated inside Android Keystore. The key is non-exportable; the encrypted credential file
 * lives in noBackupFilesDir, so Android backup/restore cannot copy the ciphertext to an installation
 * that does not have the original Keystore key.
 *
 * Version 1 records (which encrypted only the token) are migrated automatically to version 2.
 * The existing installation ID, token and Keystore key are retained during migration.
 */
internal class PanelDeviceCredentialStore(context: Context) {
    private val appContext = context.applicationContext
    private val credentialFile = File(appContext.noBackupFilesDir, CREDENTIAL_FILE)

    @Synchronized
    fun getOrCreate(): PanelDeviceCredentials {
        if (credentialFile.exists()) return readExisting()

        val deviceId = UUID.randomUUID().toString()
        val tokenBytes = ByteArray(TOKEN_BYTES).also(SecureRandom()::nextBytes)
        val token = tokenBytes.joinToString(separator = "") {
            byte -> "%02x".format(byte.toInt() and 0xff)
        }
        tokenBytes.fill(0)

        writeAtomically(encryptedRecord(deviceId, token, 0L))
        return PanelDeviceCredentials(deviceId, token, 0L)
    }

    /**
     * Records a successful online approval. The timestamp never moves backwards, so an older
     * response cannot shorten or roll back a more recent approval lease.
     */
    @Synchronized
    fun recordActiveApproval(approvedAtMillis: Long) {
        require(approvedAtMillis > 0L) { "Approval timestamp must be positive." }

        val current = getOrCreate()
        val latest = maxOf(current.lastActiveApprovalAtMillis, approvedAtMillis)
        if (latest == current.lastActiveApprovalAtMillis) return

        writeAtomically(encryptedRecord(current.deviceId, current.token, latest))
    }

    /** Explicit non-active panel responses invalidate any previous offline approval. */
    @Synchronized
    fun clearActiveApproval() {
        val current = getOrCreate()
        if (current.lastActiveApprovalAtMillis == 0L) return
        writeAtomically(encryptedRecord(current.deviceId, current.token, 0L))
    }

    private fun readExisting(): PanelDeviceCredentials {
        try {
            val record = JSONObject(credentialFile.readText(Charsets.UTF_8))
            val version = record.optInt("version", 1)
            require(version == 1 || version == 2) { "Unsupported credential record version." }

            val deviceId = record.getString("device_id")
            UUID.fromString(deviceId)

            val key = existingKey()
            val iv = Base64.decode(record.getString("iv"), Base64.NO_WRAP)
            val ciphertext = Base64.decode(record.getString("token_ciphertext"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))

            val plaintextBytes = cipher.doFinal(ciphertext)
            val plaintext = try {
                plaintextBytes.toString(Charsets.UTF_8)
            } finally {
                plaintextBytes.fill(0)
            }

            val token: String
            val lastActiveApprovalAtMillis: Long

            if (version == 1) {
                // Version 1 encrypted the token string directly.
                token = plaintext
                lastActiveApprovalAtMillis = 0L
            } else {
                val payload = JSONObject(plaintext)
                token = payload.getString("token")
                lastActiveApprovalAtMillis =
                    payload.optLong("last_active_approval_at", 0L).coerceAtLeast(0L)
            }

            require(token.matches(Regex("[a-fA-F0-9]{64}"))) {
                "Stored device token is invalid."
            }

            val result = PanelDeviceCredentials(
                deviceId = deviceId,
                token = token.lowercase(),
                lastActiveApprovalAtMillis = lastActiveApprovalAtMillis,
            )

            // Migrate the old format without changing the device identity or bearer token.
            if (version == 1) {
                writeAtomically(
                    encryptedRecord(
                        result.deviceId,
                        result.token,
                        result.lastActiveApprovalAtMillis,
                    ),
                )
            }

            return result
        } catch (error: Exception) {
            throw IllegalStateException(
                "Saved OwnTV device credentials could not be unlocked. The app data or Android Keystore may have changed. Contact the administrator before resetting this installation.",
                error,
            )
        }
    }

    private fun encryptedRecord(
        deviceId: String,
        token: String,
        lastActiveApprovalAtMillis: Long,
    ): JSONObject {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())

        val plaintext = JSONObject()
            .put("token", token)
            .put("last_active_approval_at", lastActiveApprovalAtMillis)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val encrypted = try {
            cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }

        return JSONObject()
            .put("version", 2)
            .put("device_id", deviceId)
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("token_ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
    }

    private fun existingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw IllegalStateException("The saved Android Keystore key is missing.")
    }

    private fun getOrCreateKey(): SecretKey {
        existingKeyOrNull()?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE,
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun existingKeyOrNull(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return keyStore.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun writeAtomically(contents: JSONObject) {
        val parent = credentialFile.parentFile
            ?: error("No private app storage directory is available.")
        check(parent.exists() || parent.mkdirs()) {
            "Could not create private app storage."
        }

        val temporary = File(parent, "$CREDENTIAL_FILE.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(contents.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(temporary.renameTo(credentialFile)) {
            "Could not save encrypted device credentials."
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "owntv.panel.device-token.v1"
        const val CREDENTIAL_FILE = "owntv-panel-device.json"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TOKEN_BYTES = 32
        const val GCM_TAG_BITS = 128
    }
}
