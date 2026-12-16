package com.zhusijiao.app.ui.eams.automation

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.zhusijiao.app.MainApplication
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** 密文放在系统排除备份的私有目录。调用方在 IO 线程读写。 */
internal object EamsCredentials {
    private const val ALIAS = "eams_login_v1"
    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private val file by lazy { AtomicFile(File(MainApplication.appContext.noBackupFilesDir, ALIAS)) }

    class Account(val username: String, val password: String)

    fun exists(): Boolean = file.baseFile.exists()

    @Synchronized
    fun load(): Account? = runCatching {
        val secret = keyStore().getKey(ALIAS, null) as? SecretKey ?: return null
        val encrypted = file.readFully()
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, encrypted, 0, IV_BYTES))
        val clear = cipher.doFinal(encrypted, IV_BYTES, encrypted.size - IV_BYTES)
        try {
            val data = JSONObject(clear.toString(Charsets.UTF_8))
            Account(data.getString("username"), data.getString("password"))
        } finally {
            clear.fill(0)
        }
    }.getOrNull()

    @Synchronized
    fun save(username: String, password: String) {
        require(username.isNotBlank() && password.isNotBlank())
        val cipher = Cipher.getInstance(ALGORITHM)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        check(cipher.iv.size == IV_BYTES)
        val clear = JSONObject().put("username", username).put("password", password).toString().toByteArray()
        val encrypted = try { cipher.iv + cipher.doFinal(clear) } finally { clear.fill(0) }
        val stream = file.startWrite()
        try {
            stream.write(encrypted)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    @Synchronized
    fun delete() {
        // 任一部分成功删除，剩下的部分也无法还原密码。
        val removedKey = runCatching { keyStore().deleteEntry(ALIAS) }
        file.delete()
        if (exists()) removedKey.getOrThrow()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun getOrCreateKey(): SecretKey {
        val existing = keyStore().getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }
}
