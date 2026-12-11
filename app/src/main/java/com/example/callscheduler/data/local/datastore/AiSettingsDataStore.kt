package com.example.callscheduler.data.local.datastore

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class CallFolderPreset(val label: String, val path: String)

class AiSettingsDataStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("ai_engine_settings", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_LEGACY = "gemini_api_key"
        private const val KEY_ENCRYPTED = "gemini_api_key_ciphertext_v1"
        private const val KEY_ALIAS = "callscheduler_gemini_api_key_v1"
        private const val KEY_CUSTOM_CALL_DIR = "custom_call_dir"
        private const val KEY_CUSTOM_TREE_URI = "custom_tree_uri"
        private const val KEY_PREFERRED_MODEL = "preferred_gemini_model"
        private const val KEY_MONITOR = "gemini_monitor_opt_in"
        private const val DEFAULT_MODEL = "gemini-2.5-flash-lite"

        val DEFAULT_CALL_DIR_PRESETS = listOf(
            CallFolderPreset("삼성 기본 전화", "/storage/emulated/0/Recordings/Call"),
            CallFolderPreset("T전화·에이닷 (Recordings)", "/storage/emulated/0/Recordings/TPhoneCallRecords"),
            CallFolderPreset("T전화 (Music 폴더)", "/storage/emulated/0/Music/TPhoneCallRecords"),
            CallFolderPreset("T전화 (내장메모리 루트)", "/storage/emulated/0/TPhoneCallRecords"),
            CallFolderPreset("구형 갤럭시 Call", "/storage/emulated/0/Call")
        )
        private val lock = Any()
        private val apiKeyState = MutableStateFlow("")
        private val customCallDirState = MutableStateFlow("")
        private val preferredModelState = MutableStateFlow(DEFAULT_MODEL)
        private var initialized = false
    }

    init {
        synchronized(lock) {
            if (!initialized) {
                val sealed = prefs.getString(KEY_ENCRYPTED, null)
                val legacy = prefs.getString(KEY_LEGACY, null)
                apiKeyState.value = if (sealed != null) {
                    runCatching { decrypt(sealed) }.getOrDefault("")
                } else if (!legacy.isNullOrBlank()) {
                    // Keep the old private preference if secure migration fails; never use it as a fallback.
                    if (storeKey(legacy)) legacy else ""
                } else ""
                customCallDirState.value = prefs.getString(KEY_CUSTOM_CALL_DIR, "").orEmpty()
                preferredModelState.value = prefs.getString(KEY_PREFERRED_MODEL, DEFAULT_MODEL)
                    .orEmpty().ifBlank { DEFAULT_MODEL }
                initialized = true
            }
        }
    }

    val apiKeyFlow: Flow<String> = apiKeyState
    val customCallDirFlow: Flow<String> = customCallDirState
    val preferredModelFlow: Flow<String> = preferredModelState

    fun getCurrentApiKey(): String = apiKeyState.value
    fun getCustomCallDir(): String = customCallDirState.value
    fun getCustomTreeUri(): String = prefs.getString(KEY_CUSTOM_TREE_URI, "").orEmpty()
    fun getPreferredModel(): String = preferredModelState.value
    fun isMonitoringEnabled(): Boolean = prefs.getBoolean(KEY_MONITOR, false)
    fun setMonitoringEnabled(enabled: Boolean) { prefs.edit().putBoolean(KEY_MONITOR, enabled).commit() }

    fun setPreferredModelSync(modelName: String) {
        val clean = modelName.removePrefix("models/").trim()
        if (clean.isNotBlank()) {
            prefs.edit().putString(KEY_PREFERRED_MODEL, clean).apply()
            preferredModelState.value = clean
        }
    }

    fun getActiveMonitoredDirs(): List<String> =
        (listOf(getCustomCallDir()) + DEFAULT_CALL_DIR_PRESETS.map { it.path } +
                "/storage/emulated/0/MIUI/sound_recorder/call_rec").filter { it.isNotBlank() }.distinct()

    suspend fun setGeminiApiKey(apiKey: String): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val key = apiKey.trim()
            if (storeKey(key)) { apiKeyState.value = key; true } else false
        }
    }

    suspend fun setCustomCallDir(dirPath: String, treeUriStr: String? = null) {
        val trimmed = dirPath.trim().removeSuffix("/")
        val edit = prefs.edit().putString(KEY_CUSTOM_CALL_DIR, trimmed)
        if (treeUriStr != null) edit.putString(KEY_CUSTOM_TREE_URI, treeUriStr)
        edit.apply()
        customCallDirState.value = trimmed
    }

    fun exportSettingsJson(): String = JSONObject().apply {
        put("custom_call_dir", getCustomCallDir())
        put("preferred_gemini_model", getPreferredModel())
    }.toString()

    // Old exported JSON may contain a key. Deliberately ignore it and keep the current encrypted key.
    suspend fun importSettingsJson(jsonStr: String): Boolean = runCatching {
        val obj = JSONObject(jsonStr)
        require(obj.has("custom_call_dir") || obj.has("preferred_gemini_model"))
        if (obj.has("custom_call_dir")) {
            val dir = obj.getString("custom_call_dir")
            setCustomCallDir(dir, if (dir.trim().removeSuffix("/") != getCustomCallDir()) "" else null)
        }
        if (obj.has("preferred_gemini_model")) setPreferredModelSync(obj.getString("preferred_gemini_model"))
        true
    }.getOrDefault(false)

    private fun storeKey(plaintext: String): Boolean = runCatching {
        val edit = prefs.edit().remove(KEY_LEGACY)
        if (plaintext.isBlank()) edit.remove(KEY_ENCRYPTED)
        else edit.putString(KEY_ENCRYPTED, encrypt(plaintext))
        edit.commit()
    }.getOrDefault(false)

    private fun secretKey(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Missing local encryption key" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(true))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + "." +
            Base64.encodeToString(cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(sealed: String): String {
        val parts = sealed.split('.', limit = 2)
        require(parts.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(false), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }
}
