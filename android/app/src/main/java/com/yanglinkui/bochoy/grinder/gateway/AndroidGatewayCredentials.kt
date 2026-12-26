package com.yanglinkui.bochoy.grinder.gateway

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayCredentials
import com.yanglinkui.bochoy.grinder.core.gateway.generateGatewayToken
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Persistent gateway credential. Only AES/GCM ciphertext is stored in app-private preferences. */
class AndroidGatewayCredentials(
    context: Context,
    private val namespace: String = "bochoy-gateway-credential",
) : GatewayCredentials {
    private val preferences = context.applicationContext.getSharedPreferences(namespace, Context.MODE_PRIVATE)
    private val keyAlias = "com.yanglinkui.bochoy.grinder.gateway.$namespace"
    private val lock = Any()
    private val redactionTokens = mutableSetOf<String>()

    override fun currentToken(): String = synchronized(lock) {
        val token = preferences.getString(PREF_ENCRYPTED_TOKEN, null)?.let { decrypt(it) } ?: rotateLocked()
        redactionTokens += token
        token
    }

    override fun rotate(): String = synchronized(lock) {
        preferences.getString(PREF_ENCRYPTED_TOKEN, null)?.let { redactionTokens += decrypt(it) }
        rotateLocked().also { redactionTokens += it }
    }

    /** Process-local current and rotated values supplied only to the recursive export sanitizer. */
    fun redactionValues(): Set<String> = synchronized(lock) {
        currentToken()
        redactionTokens.toSet()
    }

    private fun rotateLocked(): String {
        val token = generateGatewayToken()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val serialized = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + "." +
            Base64.encodeToString(encrypted, Base64.NO_WRAP)
        check(preferences.edit().putString(PREF_ENCRYPTED_TOKEN, serialized).commit()) {
            "Encrypted credential could not be persisted"
        }
        return token
    }

    private fun decrypt(serialized: String): String {
        val parts = serialized.split('.')
        check(parts.size == 2) { "Encrypted credential is malformed" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)),
        )
        return String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREF_ENCRYPTED_TOKEN = "encrypted-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
