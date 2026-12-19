package app.phoneapps.sms.pc

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Криптография протокола phonepc1 (см. pc-bridge/PROTOCOL.md): ECDH P-256, HKDF-SHA256, AES-256-GCM.
 * Только стандартные javax.crypto/java.security — работает и на Android, и в обычных JVM-тестах.
 */
object PcCrypto {
    private val rnd = SecureRandom()
    private val b64e = Base64.getUrlEncoder().withoutPadding()
    private val b64d = Base64.getUrlDecoder()

    fun b64(b: ByteArray): String = b64e.encodeToString(b)
    fun unb64(s: String): ByteArray = b64d.decode(s.trimEnd('='))

    /** Параметры кривой P-256 берём у самой платформы (без ручных констант). */
    val params: ECParameterSpec by lazy { (newKeyPair().public as ECPublicKey).params }

    fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), rnd) }.generateKeyPair()

    /** Открытый ключ как несжатая точка: 04 || X(32) || Y(32). */
    fun encodePub(k: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(k.w.affineX) + fixed(k.w.affineY)

    fun decodePub(b: ByteArray): ECPublicKey {
        require(b.size == 65 && b[0] == 4.toByte()) { "bad point" }
        val p = ECPoint(BigInteger(1, b.copyOfRange(1, 33)), BigInteger(1, b.copyOfRange(33, 65)))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(p, params)) as ECPublicKey
    }

    fun privateFromScalar(s: ByteArray): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger(1, s), params))

    /** Z — координата X общей точки (32 байта). */
    fun ecdh(priv: PrivateKey, peer: ECPublicKey): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(priv); doPhase(peer, true); generateSecret()
    }.let { if (it.size == 32) it else fixed(BigInteger(1, it)) }

    private fun fixed(n: BigInteger): ByteArray {
        val raw = n.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
        return ByteArray(32 - raw.size) + raw
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: String, len: Int): ByteArray {
        val prk = hmac(salt, ikm)
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0); var i = 1
        while (out.size() < len) { t = hmac(prk, t + info.toByteArray() + byteArrayOf(i.toByte())); out.write(t); i++ }
        return out.toByteArray().copyOf(len)
    }

    /**
     * Заголовок X-Phonepc-Auth: «ts.b64url(HMAC-SHA256(hk, "METHOD|path|ts|длина тела"))», hk = HKDF(K, пустая соль, "phonepc1 header").
     * По нему сервер узнаёт телефон до чтения тела и только тогда принимает тело больше 8 КБ.
     */
    fun headerAuth(k: ByteArray, method: String, path: String, ts: Long, length: Int): String {
        val hk = hkdf(k, ByteArray(0), "phonepc1 header", 32)
        return "$ts." + b64(hmac(hk, "$method|$path|$ts|$length".toByteArray()))
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256")); doFinal(data) }

    /** Ключ и код сверки из общего секрета. salt = phonePub || serverPub. */
    fun derive(z: ByteArray, phonePub: ByteArray, serverPub: ByteArray): Pair<ByteArray, String> {
        val salt = phonePub + serverPub
        val k = hkdf(z, salt, "phonepc1 key", 32)
        val s = hkdf(z, salt, "phonepc1 sas", 4)
        val n = ((s[0].toLong() and 0xFF) shl 24) or ((s[1].toLong() and 0xFF) shl 16) or ((s[2].toLong() and 0xFF) shl 8) or (s[3].toLong() and 0xFF)
        return k to (n % 1_000_000).toString().padStart(6, '0')
    }

    fun sasPretty(sas: String) = sas.take(3) + " " + sas.drop(3)

    class Sealed(val n: String, val c: String)

    fun seal(k: ByteArray, aad: String, plain: ByteArray, nonce: ByteArray = ByteArray(12).also(rnd::nextBytes)): Sealed {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce)); updateAAD(aad.toByteArray())
        }.doFinal(plain)
        return Sealed(b64(nonce), b64(c))
    }

    private val WRAP_AAD = "phonepc1 local key".toByteArray()

    /**
     * Зашифровать ключ связи для хранения на телефоне: «b64url(iv).b64url(шифротекст||тег)», AES-GCM.
     * IV выбирает сам шифр: ключ из Android Keystore свой IV задать не даёт.
     */
    fun wrap(key: SecretKey, plain: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(WRAP_AAD) }
        val ct = c.doFinal(plain)
        return b64(c.iv) + "." + b64(ct)
    }

    /** Обратное к wrap; чужой ключ, повреждение или подмена — исключение. */
    fun unwrap(key: SecretKey, s: String): ByteArray {
        val parts = s.split('.')
        require(parts.size == 2) { "bad wrapped key" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, unb64(parts[0]))); updateAAD(WRAP_AAD)
        }.doFinal(unb64(parts[1]))
    }

    /** Расшифровать; неверный ключ, AAD или подмена — исключение. */
    fun open(k: ByteArray, aad: String, n: String, c: String): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, unb64(n))); updateAAD(aad.toByteArray())
        }.doFinal(unb64(c))
}
