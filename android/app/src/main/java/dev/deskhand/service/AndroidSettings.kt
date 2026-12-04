package dev.deskhand.service

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.deskhand.core.Ids
import dev.deskhand.core.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM with a non-exportable Android Keystore key. Used for the Claude API key and ntfy token. */
object KeystoreCipher {
    private const val ALIAS = "deskhand.secrets"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(c.iv) + ":" + Base64.getEncoder().encodeToString(ct)
    }

    fun decrypt(blob: String): String? = try {
        val (iv, ct) = blob.split(':', limit = 2)
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.getDecoder().decode(iv)))
        String(c.doFinal(Base64.getDecoder().decode(ct)), Charsets.UTF_8)
    } catch (e: Exception) {
        Log.w("could not decrypt a stored secret (re-enter it in Settings)", e)
        null
    }
}

/** Settings in SharedPreferences; secrets encrypted with [KeystoreCipher]. Tokens and topics are generated on first run. */
class AndroidSettings(context: Context) : Settings {
    private val p: SharedPreferences = context.getSharedPreferences("deskhand", Context.MODE_PRIVATE)

    init {
        val e = p.edit()
        if (!p.contains(K_SERVER_TOKEN)) e.putString(K_SERVER_TOKEN, Ids.token())
        if (!p.contains(K_LAPTOP_TOKEN)) e.putString(K_LAPTOP_TOKEN, Ids.token())
        if (!p.contains(K_NTFY_REQ)) e.putString(K_NTFY_REQ, Settings.newTopic("req"))
        if (!p.contains(K_NTFY_RESP)) e.putString(K_NTFY_RESP, Settings.newTopic("resp"))
        e.apply()
    }

    @Volatile private var cachedApiKey: String? = null
    @Volatile private var cachedApiKeyBlob: String? = null

    private fun str(k: String, d: String) = p.getString(k, d) ?: d
    private fun put(k: String, v: String?) = p.edit().apply { if (v == null) remove(k) else putString(k, v) }.apply()
    private fun dbl(k: String, d: Double) = p.getString(k, null)?.toDoubleOrNull() ?: d
    private fun putDbl(k: String, v: Double?) = put(k, v?.toString())

    private fun secret(k: String): String? {
        val blob = p.getString(k, null) ?: return null
        if (k == K_API_KEY && blob == cachedApiKeyBlob) return cachedApiKey
        val plain = KeystoreCipher.decrypt(blob)
        if (k == K_API_KEY) { cachedApiKeyBlob = blob; cachedApiKey = plain }
        return plain
    }

    private fun putSecret(k: String, v: String?) {
        if (v.isNullOrBlank()) put(k, null) else put(k, KeystoreCipher.encrypt(v.trim()))
    }

    override var serverToken: String
        get() = str(K_SERVER_TOKEN, "")
        set(v) = put(K_SERVER_TOKEN, v)
    override var laptopToken: String
        get() = str(K_LAPTOP_TOKEN, "")
        set(v) = put(K_LAPTOP_TOKEN, v)
    override var claudeApiKey: String?
        get() = secret(K_API_KEY)
        set(v) = putSecret(K_API_KEY, v)
    override var model: String
        get() = str("model", Settings.DEFAULT_MODEL)
        set(v) = put("model", v.trim().ifEmpty { Settings.DEFAULT_MODEL })
    override var priceInputPerM: Double?
        get() = p.getString("priceIn", null)?.toDoubleOrNull()
        set(v) = putDbl("priceIn", v)
    override var priceOutputPerM: Double?
        get() = p.getString("priceOut", null)?.toDoubleOrNull()
        set(v) = putDbl("priceOut", v)
    override var teachCostCapUsd: Double
        get() = dbl("teachCap", 0.50)
        set(v) = putDbl("teachCap", v)
    override var repairCostCapUsd: Double
        get() = dbl("repairCap", 0.30)
        set(v) = putDbl("repairCap", v)
    override var nightlyBudgetUsd: Double
        get() = dbl("nightlyBudget", 1.00)
        set(v) = putDbl("nightlyBudget", v)
    override var ntfyServer: String
        get() = str("ntfyServer", Settings.DEFAULT_NTFY)
        set(v) = put("ntfyServer", v.trim())
    override var ntfyRequestTopic: String
        get() = str(K_NTFY_REQ, "")
        set(v) = put(K_NTFY_REQ, v.trim())
    override var ntfyResponseTopic: String
        get() = str(K_NTFY_RESP, "")
        set(v) = put(K_NTFY_RESP, v.trim())
    override var ntfyToken: String?
        get() = secret("ntfyToken")
        set(v) = putSecret("ntfyToken", v)
    override var nightlyHour: Int
        get() = p.getInt("nightlyHour", 3)
        set(v) = p.edit().putInt("nightlyHour", v.coerceIn(0, 23)).apply()
    override var nightlyMinute: Int
        get() = p.getInt("nightlyMinute", 0)
        set(v) = p.edit().putInt("nightlyMinute", v.coerceIn(0, 59)).apply()
    override var summaryHour: Int
        get() = p.getInt("summaryHour", 8)
        set(v) = p.edit().putInt("summaryHour", v.coerceIn(0, 23)).apply()
    override var refreshOnlyWhenDockVisible: Boolean
        get() = p.getBoolean("refreshOnlyDock", true)
        set(v) = p.edit().putBoolean("refreshOnlyDock", v).apply()
    override var returnToDock: Boolean
        get() = p.getBoolean("returnToDock", true)
        set(v) = p.edit().putBoolean("returnToDock", v).apply()
    override var keepAwakeWhileCharging: Boolean
        get() = p.getBoolean("keepAwake", true)
        set(v) = p.edit().putBoolean("keepAwake", v).apply()
    override var hidLastDevice: String?
        get() = p.getString("hidLastDevice", null)
        set(v) = put("hidLastDevice", v)

    companion object {
        private const val K_SERVER_TOKEN = "serverToken"
        private const val K_LAPTOP_TOKEN = "laptopToken"
        private const val K_API_KEY = "claudeApiKey"
        private const val K_NTFY_REQ = "ntfyRequestTopic"
        private const val K_NTFY_RESP = "ntfyResponseTopic"
    }
}
