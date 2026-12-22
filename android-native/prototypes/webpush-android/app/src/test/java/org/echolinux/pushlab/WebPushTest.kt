package org.echolinux.pushlab

import com.google.crypto.tink.apps.fixed_webpush.WebPushHybridDecrypt
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class WebPushTest {
    private val recipient = generateKey()
    private val signing = generateKey()
    private val auth = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private val endpoint = "https://fcm.googleapis.com/fcm/send/fixture:only"
    private val encodedAuth = Base64.getUrlEncoder().withoutPadding().encodeToString(auth)
    private val push = WebPush(endpoint, recipient.publicVapid(), encodedAuth)
    private val decrypt = WebPushHybridDecrypt.Builder()
        .withRecipientPrivateKey(recipient.private as ECPrivateKey)
        .withRecipientPublicKey(recipient.public as ECPublicKey)
        .withAuthSecret(auth).build()

    private fun generateKey() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    @Test fun signedTokenBoundToFcmAndExpiresInOneHour() {
        val authHeader = push.authorization(signing, 1700000000L)
        assertTrue(authHeader.startsWith("vapid t="))
        assertTrue(authHeader.endsWith(", k=${signing.publicVapid()}"))
        val jwt = authHeader.substringAfter("t=").substringBefore(",")
        val d = Base64.getUrlDecoder()
        val claims = String(d.decode(jwt.split('.')[1]))
        assertTrue(claims.contains(""""aud":"https://fcm.googleapis.com""""))
        assertTrue(claims.contains(""""exp":1700003600"""))
        val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
        verifier.initVerify(signing.public)
        verifier.update(jwt.substringBeforeLast('.').toByteArray())
        assertTrue(verifier.verify(d.decode(jwt.substringAfterLast('.'))))
    }

    @Test fun curlPreservesUtf8AndNeverInsertsPlaintextIntoShell() {
        val text = "Привет 👋\n'$(echo hello)' | cat"
        val command = push.command(signing, 1000L, text, false)
        assertFalse(command.contains("echo hello"))
        assertFalse(command.contains("Привет"))
        assertFalse(command.contains(encodedAuth))
        assertTrue(command.endsWith("'$endpoint'"))
        assertTrue(command.contains("Content-Encoding: aes128gcm"))
        assertTrue(command.contains("--data-binary @-"))
        val body = Base64.getDecoder().decode(command.substringAfter("printf '%s' '").substringBefore("'"))
        assertArrayEquals(text.toByteArray(), decrypt.decrypt(body, null))
        assertFalse(push.encrypt(text).contentEquals(body))
    }

    @Test fun limitMeasuredInBytes() {
        val text = "я".repeat(1996) + "a"
        val body = push.encrypt(text)
        assertEquals(4096, body.size)
        assertArrayEquals(text.toByteArray(), decrypt.decrypt(body, null))
        assertThrows(IllegalArgumentException::class.java) { push.encrypt(text + "b") }
        assertThrows(IllegalArgumentException::class.java) { push.encrypt("  ") }
    }

    @Test fun onlyExpectedFcmUrlsCanEnterShell() {
        for (bad in listOf("https://outside.example/test", "$endpoint' anything", "$endpoint\n", "$endpoint?z=1")) {
            assertThrows(IllegalArgumentException::class.java) {
                WebPush(bad, recipient.publicVapid(), encodedAuth)
            }
        }
    }
}
