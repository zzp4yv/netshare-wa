package com.netsharewa.network.proxy

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Certificado autoassinado gerado em runtime para terminar o TLS da porta
 * de chat do WhatsApp (443), igual ao proxy oficial (HAProxy com cert
 * proprio para proxy.whatsapp.net). O cliente do WhatsApp aceita o cert
 * autoassinado nesse fluxo; o conteudo continua cifrado ponta a ponta
 * com os servidores do WhatsApp depois do encaminhamento.
 *
 * Codificacao DER minima feita a mao para nao depender de BouncyCastle.
 */
object SelfSignedCert {

    fun sslContext(hostIp: String): SSLContext {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val certDer = buildCertificate(keyPair, hostIp)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        val password = "netsharewa".toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("wa", keyPair.private, password, arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, SecureRandom()) }
    }

    private fun buildCertificate(keyPair: java.security.KeyPair, hostIp: String): ByteArray {
        val algId = seq(oid(1, 2, 840, 113549, 1, 1, 11) + nul()) // sha256WithRSAEncryption
        val name = seq(setOf(seq(oid(2, 5, 4, 3) + utf8("proxy.whatsapp.net"))))
        val now = System.currentTimeMillis()
        val validity = seq(utcTime(Date(now - 86_400_000)) + utcTime(Date(now + 10L * 365 * 86_400_000)))
        val serial = integer(BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE))
        // SAN: DNS proxy.whatsapp.net, whatsapp.net e o IP do host
        val sanEntries = generalNameDns("proxy.whatsapp.net") + generalNameDns("whatsapp.net") +
            generalNameIp(hostIp) + generalNameIp("192.168.49.1")
        val extensions = explicit(3, seq(
            seq(oid(2, 5, 29, 17) + octetString(seq(sanEntries))) +
            seq(oid(2, 5, 29, 19) + booleanTrue() + octetString(seq(byteArrayOf())))
        ))
        val tbs = seq(
            explicit(0, integer(BigInteger.valueOf(2))) + // v3
            serial + algId + name + validity + name +
            keyPair.public.encoded + // SubjectPublicKeyInfo ja em DER
            extensions
        )
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keyPair.private); update(tbs)
        }.sign()
        return seq(tbs + algId + bitString(signature))
    }

    // ---- DER helpers ----
    private fun length(n: Int): ByteArray =
        if (n < 128) byteArrayOf(n.toByte())
        else {
            var tmp = n; val bytes = mutableListOf<Byte>()
            while (tmp > 0) { bytes.add(0, (tmp and 0xFF).toByte()); tmp = tmp shr 8 }
            byteArrayOf((0x80 or bytes.size).toByte()) + bytes.toByteArray()
        }

    private fun tlv(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + length(content.size) + content

    private fun seq(content: ByteArray) = tlv(0x30, content)
    private fun setOf(content: ByteArray) = tlv(0x31, content)
    private fun explicit(n: Int, content: ByteArray) = tlv(0xA0 + n, content)
    private fun nul() = byteArrayOf(0x05, 0x00)
    private fun booleanTrue() = byteArrayOf(0x01, 0x01, 0xFF.toByte())
    private fun octetString(content: ByteArray) = tlv(0x04, content)
    private fun bitString(content: ByteArray) = tlv(0x03, byteArrayOf(0) + content)
    private fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))

    private fun integer(v: BigInteger): ByteArray {
        var bytes = v.toByteArray()
        if (bytes.isEmpty()) bytes = byteArrayOf(0)
        return tlv(0x02, bytes)
    }

    private fun oid(vararg parts: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(40 * parts[0] + parts[1])
        for (i in 2 until parts.size) {
            var v = parts[i]
            val stack = mutableListOf<Int>()
            stack.add(v and 0x7F); v = v shr 7
            while (v > 0) { stack.add(0x80 or (v and 0x7F)); v = v shr 7 }
            stack.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun utcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun generalNameDns(name: String): ByteArray =
        tlv(0x82, name.toByteArray(Charsets.US_ASCII))

    private fun generalNameIp(ip: String): ByteArray {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return byteArrayOf()
        return tlv(0x87, parts.map { it.toByte() }.toByteArray())
    }

    @Suppress("unused")
    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
}
