package com.yg.capturejpg.mitm

import com.yg.capturejpg.App
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * 用内置 CA 为**任意域名**动态签发证书。
 *
 * 之前的实现只有一张固定叶子证书（SAN 写死 zxxk.com 那一批），
 * 抓别的 App 会因域名不匹配握手失败。现在每个域名现场签一张并缓存。
 *
 * 注意：CA 私钥打包在 APK 里，等于持有 APK 就能签任意域名证书。
 * 这张 CA 只适合装在自己的测试机上。
 */
object CertAuthority {

    const val ALIAS_CA = "ygca"
    const val ALIAS_LEAF = "leaf"
    private const val PASS = "xkwgrab"

    private var keyStore: KeyStore? = null
    private val ctxCache = ConcurrentHashMap<String, SSLContext>()

    private fun ks(): KeyStore {
        keyStore?.let { return it }
        val k = KeyStore.getInstance("PKCS12")
        App.self.assets.open("cert/mitm.p12").use { ins ->
            k.load(ins, PASS.toCharArray())
        }
        keyStore = k
        return k
    }

    fun caCertificate(): X509Certificate? =
        runCatching { ks().getCertificate(ALIAS_CA) as? X509Certificate }.getOrNull()

    /** CA 的 PEM 文本，安装到系统证书库时用 */
    fun caPem(): ByteArray? = runCatching {
        val cert = ks().getCertificate(ALIAS_CA) ?: return null
        val b64 = android.util.Base64.encodeToString(cert.encoded, android.util.Base64.NO_WRAP)
        ("-----BEGIN CERTIFICATE-----\n" +
            b64.chunked(64).joinToString("\n") +
            "\n-----END CERTIFICATE-----\n").toByteArray(Charsets.US_ASCII)
    }.getOrNull()

    /** CA 的 subject_hash_old，作为写入 cacerts 的文件名 */
    fun caHash(): String = runCatching { CertUtil.subjectHashOld(caCertificate()!!) }.getOrDefault("")

    /** 为指定域名准备 SSLContext（带缓存） */
    fun contextFor(host: String): SSLContext? {
        ctxCache[host]?.let { return it }
        val ctx = runCatching { build(host) }.getOrNull() ?: return null
        ctxCache[host] = ctx
        return ctx
    }

    private fun build(host: String): SSLContext {
        val store = ks()
        val caKey = store.getKey(ALIAS_CA, PASS.toCharArray()) as PrivateKey
        val caCert = store.getCertificate(ALIAS_CA) as X509Certificate
        val leafKey = store.getKey(ALIAS_LEAF, PASS.toCharArray()) as PrivateKey
        val leafCert = store.getCertificate(ALIAS_LEAF) as X509Certificate

        val forHost = if (leafCert.sanMatches(host)) leafCert
        else DerCertSigner.sign(host, leafCert.publicKey.encoded, caCert, caKey)

        val serverStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        serverStore.setKeyEntry("srv", leafKey, PASS.toCharArray(), arrayOf(forHost, caCert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverStore, PASS.toCharArray())
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as KeyStore?)
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, tmf.trustManagers, null)
        }
    }

    private fun X509Certificate.sanMatches(host: String): Boolean =
        runCatching {
            subjectAlternativeNames?.any { it.size > 1 && it[1] == host } == true
        }.getOrDefault(false)
}

/**
 * 最小 X.509 v3 证书生成器，纯 JDK 标准库，不引入 BouncyCastle。
 * 已在本机用 JDK 校验过：签出的证书能被 CertificateFactory 解析、
 * 且 `verify(caCert.publicKey)` 通过。
 */
object DerCertSigner {

    fun sign(
        host: String,
        subjectPublicKeyDer: ByteArray,
        caCert: X509Certificate,
        caKey: PrivateKey
    ): X509Certificate {
        val now = System.currentTimeMillis()

        val validity = seq(
            utcTime(now - 86_400_000L),
            utcTime(now + 365L * 86_400_000L)
        )

        // SAN：域名用 dNSName(0x82)，IP 字面量必须用 iPAddress(0x87) 形态，
        // 否则连 IP 的 HTTPS 会因主机名不匹配握手失败。
        val san = if (isIpLiteral(host)) {
            seq(tlv(0x87, ipBytes(host)))
        } else {
            seq(tlv(0x82, host.toByteArray(Charsets.US_ASCII)))
        }

        val subjectKeyId = sha1OfSubjectKey(subjectPublicKeyDer)
        val authorityKeyId = caCert.publicKey?.encoded?.let { sha1OfSubjectKey(it) }

        val extList = ArrayList<ByteArray>(6)
        // basicConstraints: CA=FALSE
        extList.add(seq(oid("2.5.29.19"), mkBool(true), octetString(seq())))
        // subjectAltName
        extList.add(seq(oid("2.5.29.17"), octetString(san)))
        // keyUsage: digitalSignature || keyEncipherment
        extList.add(
            seq(
                oid("2.5.29.15"), mkBool(true),
                octetString(byteArrayOf(0x03, 0x02, 0x05, 0xA0.toByte()))
            )
        )
        // extendedKeyUsage: serverAuth（部分严格校验器要求显式声明）
        extList.add(seq(oid("2.5.29.37"), octetString(seq(oid("1.3.6.1.5.5.7.3.1")))))
        // subjectKeyIdentifier / authorityKeyIdentifier
        if (subjectKeyId != null) {
            extList.add(seq(oid("2.5.29.14"), octetString(subjectKeyId)))
        }
        if (authorityKeyId != null) {
            extList.add(seq(oid("2.5.29.35"), octetString(seq(tlv(0x80, authorityKeyId)))))
        }
        val extensions = seq(*extList.toTypedArray())

        val tbs = seq(
            explicitTag(0, integer(BigInteger.valueOf(2))),
            integer(BigInteger.valueOf((now / 1000) and 0x7FFFFFFFL)),
            seq(oid("1.2.840.113549.1.1.11"), nul()),
            caCert.subjectX500Principal.encoded,
            validity,
            name(host),
            subjectPublicKeyDer,
            explicitTag(3, extensions)
        )

        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(caKey)
            update(tbs)
            sign()
        }

        val alg = seq(oid("1.2.840.113549.1.1.11"), nul())
        val certDer = seq(tbs, alg, tlv(0x03, byteArrayOf(0) + signature))

        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun isIpLiteral(s: String): Boolean =
        Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(s)

    private fun ipBytes(s: String): ByteArray {
        val p = s.split('.').map { it.toInt() and 0xFF }
        return byteArrayOf(p[0].toByte(), p[1].toByte(), p[2].toByte(), p[3].toByte())
    }

    /** RFC 5280 推荐的 SKI：SHA-1(公钥 BIT STRING 内容) */
    private fun sha1OfSubjectKey(spki: ByteArray): ByteArray? = runCatching {
        // spki 是完整 SubjectPublicKeyInfo；SKI 只取最后的 BIT STRING 内容
        val md = java.security.MessageDigest.getInstance("SHA-1")
        md.digest(extractBitString(spki))
    }.getOrNull()

    private fun extractBitString(spki: ByteArray): ByteArray = runCatching {
        var i = 0
        if (spki[0].toInt() and 0xFF != 0x30) return spki
        i = 1
        var len = spki[i].toInt() and 0xFF
        if (len and 0x80 != 0) {
            val n = len and 0x7F
            i += 1 + n
        } else {
            i += 1
        }
        // 现在指向 SEQUENCE 内容（算法标识 + BIT STRING）
        // 跳过算法标识
        if (spki[i].toInt() and 0xFF != 0x30) return spki
        val algLen = spki[i + 1].toInt() and 0xFF
        i += 2 + algLen
        if (spki[i].toInt() and 0xFF != 0x03) return spki
        var bitLen = spki[i + 1].toInt() and 0xFF
        var off = i + 2
        if (bitLen and 0x80 != 0) {
            val n = bitLen and 0x7F
            bitLen = 0
            off = i + 2
            for (k in 0 until n) {
                bitLen = (bitLen shl 8) or (spki[off + k].toInt() and 0xFF)
            }
            off += n
        }
        // BIT STRING 首字节是 unused bits
        spki.copyOfRange(off + 1, off + bitLen)
    }.getOrDefault(spki)

    // ---------- DER 编码 ----------

    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + len(body.size) + body

    private fun seq(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        items.forEach { out.write(it) }
        return tlv(0x30, out.toByteArray())
    }

    private fun integer(v: BigInteger): ByteArray {
        var b = v.toByteArray()
        if (b.size > 1 && b[0] == 0.toByte()) b = b.copyOfRange(1, b.size)
        return tlv(0x02, b)
    }

    private fun nul(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun mkBool(v: Boolean): ByteArray =
        tlv(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))

    private fun octetString(b: ByteArray): ByteArray = tlv(0x04, b)

    private fun explicitTag(tag: Int, body: ByteArray): ByteArray = tlv(0xA0 + tag, body)

    private fun oid(dotted: String): ByteArray {
        val p = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((p[0] * 40 + p[1]).toInt())
        for (i in 2 until p.size) {
            var v = p[i]
            val stack = ArrayDeque<Int>()
            stack.addFirst((v and 0x7F).toInt())
            v = v shr 7
            while (v > 0) {
                stack.addFirst(((v and 0x7F) or 0x80).toInt())
                v = v shr 7
            }
            stack.forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utcTime(millis: Long): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return tlv(0x17, f.format(Date(millis)).toByteArray(Charsets.US_ASCII))
    }

    private fun name(cn: String): ByteArray {
        val atv = seq(oid("2.5.4.3"), tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))
        return seq(tlv(0x31, atv))
    }
}

/** 计算 OpenSSL 的 subject_hash_old（Android cacerts 里用的文件名） */
object CertUtil {
    fun subjectHashOld(cert: X509Certificate): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        val hash = md.digest(cert.subjectX500Principal.encoded)
        // Android 用的是 little-endian word 排列
        var h = 0L
        for (i in 0 until 4) {
            h = (h shl 8) or (hash[i].toLong() and 0xFF)
        }
        return "%08x".format(h)
    }
}
