package org.echolinux.android

import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/** Bot credential parsing and operator directory verification (linux-native/src/domain/bot.cpp). */
internal object Bot {
    const val DIRECTORY_LIMIT = 100_000
    private val domainPattern =
        Regex("^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")
    private val commandPattern = Regex("^[a-z0-9_]{1,24}$")
    private val reservedSuffixes = listOf(".onion", ".local", ".localhost", ".internal", ".home.arpa")

    fun domain(operatorName: String): String {
        if (operatorName.length > 253 || operatorName.any { it.code >= 128 }) return ""
        val name = operatorName.lowercase(Locale.ROOT)
        if (
            name.length < 4 ||
                !domainPattern.matches(name) ||
                reservedSuffixes.any { name.endsWith(it) }
        )
            return ""
        return name
    }

    fun info(credential: Obj?, fingerprint: ByteArray): Obj? {
        if (credential == null || fingerprint.size != 16) return null
        val op = credential.s("op")
        val commands = arr()
        val input = credential.optJSONArray("cmds")
        if (input != null) {
            for (i in 0 until minOf(input.length(), 20)) {
                val cmd = input.optJSONObject(i) ?: continue
                val name = cmd.s("c")
                if (commandPattern.matches(name)) {
                    commands.put(
                        obj("command" to name, "description" to cmd.s("d").clean(80))
                    )
                }
            }
        }
        return obj(
            "description" to credential.s("d").clean(200),
            "commands" to commands,
            "operator" to op.clean(60),
            "domain" to if (op.length <= 60) domain(op) else "",
            "fingerprint" to fingerprint.url64(),
        )
    }

    fun checkDirectory(document: ByteArray, fingerprint: String): String {
        if (document.isEmpty() || document.size > DIRECTORY_LIMIT || fingerprint.length != 22)
            return "unavailable"
        val bots =
            runCatching { parseObj(document.decodeToString(throwOnInvalidSequence = true), DIRECTORY_LIMIT) }
                .getOrNull()
                ?.optJSONArray("bots") ?: return "unavailable"
        for (i in 0 until bots.length()) {
            if (bots.optJSONObject(i)?.s("fingerprint") == fingerprint) return "listed"
        }
        return "missing"
    }

    fun fetchDirectory(client: OkHttpClient, host: String, fingerprint: String): String {
        val validHost = domain(host)
        if (validHost.isEmpty() || fingerprint.length != 22) return "unavailable"
        val scoped =
            client
                .newBuilder()
                .callTimeout(12, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val req =
            Request.Builder()
                .url("https://$validHost/.well-known/echo-bots.json")
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .build()
        return runCatching {
                scoped.newCall(req).execute().use { resp ->
                    if (resp.code != 200) return@use "unavailable"
                    val bytes = resp.body.byteStream().boundedBytes(DIRECTORY_LIMIT)
                    checkDirectory(bytes, fingerprint)
                }
            }
            .getOrDefault("unavailable")
    }
}
