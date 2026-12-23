package org.echolinux.android

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class TurnClientTest {
    @Test
    fun parsesCloudflareIceServersArrayAndCachesUntilExpiry() {
        MockWebServer().use { server ->
            server.start()
            val payload =
                """
                {
                  "ttl": 600,
                  "iceServers": [
                    {
                      "urls": [
                        "stun:stun.cloudflare.com:3478",
                        "turn:turn.cloudflare.com:3478?transport=udp",
                        "turns:turn.cloudflare.com:443?transport=tcp"
                      ],
                      "username": "cf-user",
                      "credential": "cf-secret"
                    }
                  ]
                }
                """
                    .trimIndent()
            server.enqueue(MockResponse(body = payload))
            server.enqueue(MockResponse(body = payload.replace("cf-user", "cf-user-2")))

            var current = 1_000_000L
            val client =
                TurnClient(
                    endpoint = server.url("/v1/turn").toString(),
                    allowLocalHttp = true,
                    clock = { current },
                )

            val first = client.fetch()
            assertEquals(1, first.size)
            assertEquals(3, first[0].urls.size)
            assertEquals("cf-user", first[0].username)
            assertEquals("cf-secret", first[0].credential)
            assertEquals(1, server.requestCount)

            // Cached before expiry (600s - 60s margin = 540s).
            current += 300_000L
            assertEquals(first, client.fetch())
            assertEquals(1, server.requestCount)

            // Refreshes after cache window expires.
            current += 300_000L
            val refreshed = client.fetch()
            assertEquals("cf-user-2", refreshed.single().username)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun rejectsDisallowedSchemesAndNonHttpsEndpoint() {
        val insecure = TurnClient("http://example.org/v1/turn")
        assertTrue(insecure.fetch().isEmpty())

        val (parsed, _) =
            TurnClient.parseIceServers(
                """
                {
                  "iceServers": {
                    "urls": [
                      "http://evil.example/turn",
                      "turns:turn.cloudflare.com:443?transport=tcp"
                    ],
                    "username": "u",
                    "credential": "p"
                  }
                }
                """
                    .trimIndent()
            )
        assertEquals(1, parsed.size)
        assertEquals(listOf("turns:turn.cloudflare.com:443?transport=tcp"), parsed.single().urls)
    }

    @Test
    fun keepsStunWithoutCredentialsNextToTurn() {
        val (servers, ttl) =
            TurnClient.parseIceServers(
                """
                {
                  "ttl": 600,
                  "iceServers": [
                    {"urls": ["stun:turn.example:3478"]},
                    {
                      "urls": [
                        "turn:turn.example:3478?transport=udp",
                        "turn:turn.example:3478?transport=tcp"
                      ],
                      "username": "1798005270:d25bd74e948ec653",
                      "credential": "secret"
                    }
                  ]
                }
                """
                    .trimIndent()
            )
        assertEquals(600L, ttl)
        assertEquals(IceServerSpec("stun:turn.example:3478"), servers[0])
        assertEquals(2, servers[1].urls.size)
        assertEquals("secret", servers[1].credential)
    }

    @Test
    fun fallsBackToEmptyListOnServerError() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse(code = 502, body = "Upstream TURN error"))
            val client = TurnClient(server.url("/v1/turn").toString(), allowLocalHttp = true)
            assertTrue(client.fetch().isEmpty())
        }
    }
}
