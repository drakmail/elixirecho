package org.echolinux.pushlab

import com.google.crypto.tink.apps.fixed_webpush.WebPushHybridEncrypt
import com.google.crypto.tink.subtle.EllipticCurves
import java.security.KeyPair
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.util.Base64

internal fun KeyPair.publicVapid(): String {
    val point = (public as ECPublicKey).w
    return EllipticCurves.pointEncode(
        EllipticCurves.CurveType.NIST_P256,
        EllipticCurves.PointFormatType.UNCOMPRESSED,
        point
    ).url64()
}

private fun ByteArray.url64() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
private fun ByteArray.base64() = Base64.getEncoder().encodeToString(this)

internal class WebPush(val endpoint: String, p256dh: String, auth: String) {
    private val recipient = Base64.getUrlDecoder().decode(p256dh)
    private val secret = Base64.getUrlDecoder().decode(auth)

    init {
        // Only these values from the subscription are interpolated into shell commands.
        require(Regex("https://fcm[.]googleapis[.]com/(fcm/send|wp)/[A-Za-z0-9._:=-]+").matches(endpoint))
        require(recipient.size == 65 && recipient[0] == 4.toByte() && secret.size == 16)
    }

    fun authorization(signingKey: KeyPair, nowSeconds: Long): String {
        val header = """{"typ":"JWT","alg":"ES256"}""".toByteArray().url64()
        val claims = """{"aud":"https://fcm.googleapis.com","exp":${nowSeconds + 3600},"sub":"mailto:push-lab@example.com"}"""
        val data = "$header.${claims.toByteArray().url64()}"
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(signingKey.private)
            update(data.toByteArray())
            EllipticCurves.ecdsaDer2Ieee(sign(), 64).url64()
        }
        return "vapid t=$data.$signature, k=${signingKey.publicVapid()}"
    }

    fun encrypt(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(text.isNotBlank() && bytes.size <= 3993)
        return WebPushHybridEncrypt.Builder()
            .withRecipientPublicKey(recipient)
            .withAuthSecret(secret)
            .withRecordSize(4096)
            .withPaddingSize(0)
            .build().encrypt(bytes, null)
    }

    fun command(signingKey: KeyPair, nowSeconds: Long, text: String, editable: Boolean): String {
        val token = authorization(signingKey, nowSeconds)
        val curl = "curl -q -sS --max-time 30 --fail-with-body -w '\\nHTTP %{http_code}\\n' " +
            "-H 'Authorization: $token' -H 'TTL: 120' -H 'Urgency: high' " +
            "-H 'Content-Encoding: aes128gcm' -H 'Content-Type: application/octet-stream' " +
            "--data-binary @- '$endpoint'"

        // In the default command the shell only sees ciphertext, even for adversarial input.
        if (!editable) return "printf '%s' '${encrypt(text).base64()}' | base64 -d | $curl"

        // The shell function needs no server, file or long-lived signing key on the PC.
        // Pass user text via stdin. If encryption fails, never send an empty POST.
        return """
            echo_push() {
              local body
              body=$(printf '%s' "$1" | uv run --no-project --with http-ece==1.2.1 python -c '
            import base64, http_ece, sys
            from cryptography.hazmat.primitives.asymmetric import ec
            data = sys.stdin.buffer.read()
            if not data.strip() or len(data) > 3993:
                sys.exit("Use 1-3993 UTF-8 bytes")
            key = ec.generate_private_key(ec.SECP256R1())
            body = http_ece.encrypt(data, private_key=key, dh=base64.b64decode("${recipient.base64()}"), auth_secret=base64.b64decode("${secret.base64()}"))
            print(base64.b64encode(body).decode())
            ') || return 1
              printf '%s' "${'$'}body" | base64 -d | $curl
            }
            echo_push "${'$'}{1:-Привет с компьютера}"
        """.trimIndent()
    }
}
