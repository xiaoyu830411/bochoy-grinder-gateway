/*
 * Copyright (c) 2026 Bochoy Grinder
 * SPDX-License-Identifier: MIT
 * Derived from bochoy-grinder-android; see the repository LICENSE for the full MIT notice.
 */
package com.yanglinkui.bochoy.grinder.core.ble

/** Strict unsigned 16-bit, two-byte big-endian CRYSTAL protocol values. */
object CrystalCodec {
    fun encode(value: Int): ByteArray {
        require(value in 0..0xFFFF) { "UInt16 value out of range: $value" }
        return byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
    }

    fun decode(data: ByteArray): Int? {
        if (data.size != 2) return null
        return ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
    }

    fun decodeOrThrow(data: ByteArray): Int =
        decode(data) ?: throw IllegalArgumentException("Expected 2-byte UInt16, got ${data.size} bytes")
}
