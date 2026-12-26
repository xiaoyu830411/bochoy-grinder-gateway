package com.yanglinkui.bochoy.grinder.core.gateway

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

interface GatewayCredentials {
    fun currentToken(): String
    fun rotate(): String

    fun matches(presented: String): Boolean = MessageDigest.isEqual(
        currentToken().toByteArray(Charsets.UTF_8), presented.toByteArray(Charsets.UTF_8),
    )
}

fun generateGatewayToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** Volatile test/local implementation. Android production supplies a Keystore-backed implementation. */
class InMemoryGatewayCredentials(initialToken: String = generateGatewayToken()) : GatewayCredentials {
    private var token = initialToken
    @Synchronized override fun currentToken(): String = token
    @Synchronized override fun rotate(): String = generateGatewayToken().also { token = it }
}
