package com.zentacode.sonialink

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption between S.O.N.I.A's VM and this phone.
 *
 * Pairing: ECDH (P-256) key agreement authenticated by the 6-digit code
 * (only its SHA-256 hash ever leaves the phone). The shared secret goes
 * through HKDF-SHA256 (salt = device id, info = "sonialink-e2e-v1") to an
 * AES-256-GCM key. Every command and response after pairing is ciphertext;
 * the relay (and any network observer) sees only hashes and ciphertext.
 *
 * The phone's EC private key is wrapped with an AndroidKeyStore AES key
 * (API 30 has no PURPOSE_AGREE_KEY, so the EC keypair is software-generated
 * and stored wrapped, never in plaintext).
 */
object E2eCrypto {

    private const val PREFS = "sonialink"
    private const val MASTER_ALIAS = "sonialink_master"
    private const val INFO = "sonialink-e2e-v1"

    // ---------- identity ----------

    fun deviceId(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = prefs.getString("device_id", null)
        if (id.isNullOrEmpty()) {
            id = java.util.UUID.randomUUID().toString()
            prefs.edit().putString("device_id", id).apply()
        }
        return id
    }

    fun codeHash(code: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(code.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------- EC keypair (wrapped storage) ----------

    private fun masterKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(MASTER_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = javax.crypto.KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                MASTER_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun wrap(data: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        val ct = cipher.doFinal(data)
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    private fun unwrap(stored: String): ByteArray {
        val (ivB64, ctB64) = stored.split(":")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, masterKey(),
            GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
        )
        return cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP))
    }

    /** Ensures the EC keypair exists (private wrapped, public point stored). */
    private fun ensureKeyPair(ctx: Context): PrivateKey {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val kf = KeyFactory.getInstance("EC")
        val storedPriv = prefs.getString("e2e_priv_enc", null)
        val storedPub = prefs.getString("e2e_pub", null)
        if (storedPriv != null && storedPub != null) {
            return kf.generatePrivate(PKCS8EncodedKeySpec(unwrap(storedPriv)))
        }
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val pair = gen.generateKeyPair()
        val pubB64 = Base64.encodeToString(
            encodePoint((pair.public as ECPublicKey).w), Base64.NO_WRAP
        )
        prefs.edit()
            .putString("e2e_priv_enc", wrap(pair.private.encoded))
            .putString("e2e_pub", pubB64)
            .apply()
        return pair.private
    }

    private fun ecPrivateKey(ctx: Context): PrivateKey = ensureKeyPair(ctx)

    /** Uncompressed X9.62 point (65 bytes), base64 — same encoding Node uses. */
    fun phonePublicKeyB64(ctx: Context): String {
        ensureKeyPair(ctx)
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("e2e_pub", "")!!
    }

    private fun encodePoint(w: ECPoint): ByteArray {
        fun fixed(bi: BigInteger): ByteArray {
            val raw = bi.toByteArray()
            val out = ByteArray(32)
            val src = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
            System.arraycopy(src, 0, out, 32 - src.size, src.size)
            return out
        }
        return byteArrayOf(0x04) + fixed(w.affineX) + fixed(w.affineY)
    }

    private fun decodePoint(point: ByteArray): ECPoint {
        require(point.size == 65 && point[0] == 0x04.toByte()) { "bad EC point" }
        val x = BigInteger(1, point.copyOfRange(1, 33))
        val y = BigInteger(1, point.copyOfRange(33, 65))
        return ECPoint(x, y)
    }

    // ---------- session key ----------

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(len)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < len) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t); mac.update(info); mac.update(counter.toByte())
            t = mac.doFinal()
            val take = minOf(t.size, len - pos)
            System.arraycopy(t, 0, out, pos, take)
            pos += take; counter++
        }
        return out
    }

    /**
     * Complete pairing with the VM's public key. Stores the VM public key and
     * returns the AES key. The caller must already have validated the code hash.
     */
    fun completePairing(ctx: Context, vmPubB64: String): SecretKey {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("e2e_vm_pub", vmPubB64).apply()
        return sessionKey(ctx)!!
    }

    fun sessionKey(ctx: Context): SecretKey? {
        val vmPubB64 = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("e2e_vm_pub", null) ?: return null
        val point = decodePoint(Base64.decode(vmPubB64, Base64.NO_WRAP))
        val kf = KeyFactory.getInstance("EC")
        val params: ECParameterSpec = run {
            val gen = KeyPairGenerator.getInstance("EC")
            gen.initialize(ECGenParameterSpec("secp256r1"))
            (gen.generateKeyPair().public as ECPublicKey).params
        }
        val vmPub = kf.generatePublic(ECPublicKeySpec(point, params))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(ecPrivateKey(ctx))
        agreement.doPhase(vmPub, true)
        val secret = agreement.generateSecret()
        val keyBytes = hkdf(
            secret,
            deviceId(ctx).toByteArray(Charsets.UTF_8),
            INFO.toByteArray(Charsets.UTF_8),
            32
        )
        return SecretKeySpec(keyBytes, "AES")
    }

    // ---------- AES-GCM envelope ----------

    fun encrypt(ctx: Context, key: SecretKey, plaintext: String): JSONObject {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(deviceId(ctx).toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
    }

    fun decrypt(ctx: Context, key: SecretKey, envelope: JSONObject): String {
        val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
        val ct = Base64.decode(envelope.getString("ct"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(deviceId(ctx).toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}
