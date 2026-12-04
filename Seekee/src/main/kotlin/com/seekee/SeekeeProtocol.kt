package com.seekee

import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.RSAPublicKeySpec
import okio.ByteString.Companion.toByteString
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

// Public Seekee client protocol, ported from nathanael540/brunosoares9 src/seekee/api.js (GPL-3.0).
internal object SeekeeProtocol {
    private val random = SecureRandom()
    private const val modulus = "9357f7accb8f828305dad172835fe87efaf9658b693eba029367109bfc29bfa4c8548ffad30d962f3166924772a3a22d51fc4e6e404781b2538537246e49de185dab87653ed9f40b9a2d6f167784ce732fef329a912fdd6ab1d0ec35b948ccadd1d5eab0be6f3e6fb1bf9a3118cf03c5a5c37003d64b552df7f955f612f70fe3"
    fun randomHex(length: Int): String = buildString { repeat(length) { append("0123456789abcdef"[random.nextInt(16)]) } }
    fun sign(params: Map<String, String>, currentTime: String, key: String): String {
        val values = params.entries.map { "${it.key}=${it.value}" }.sortedDescending().joinToString("") { it.substringAfter('=') }
        val payload = (currentTime + values.toByteArray(Charsets.UTF_8).toByteString().base64()).replace('+', '-').replace('/', '_')
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"))
        val encrypted = cipher.doFinal(payload.toByteArray(Charsets.UTF_8)).toByteString().base64()
        return MessageDigest.getInstance("MD5").digest(encrypted.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun encryptedKey(key: String): String {
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(BigInteger(modulus, 16), BigInteger.valueOf(65537)))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey, random)
        return cipher.doFinal(key.toByteArray(Charsets.UTF_8)).toByteString().base64()
    }
    fun headers(params: Map<String, String>): Map<String, String> {
        val time = System.currentTimeMillis().toString()
        val key = randomHex(16)
        return mapOf("lang" to "pt", "versionCode" to "182", "clientType" to "android_buscari", "deviceId" to randomHex(32), "currentTime" to time, "aeskey" to encryptedKey(key), "sign" to sign(params, time, key))
    }
}
