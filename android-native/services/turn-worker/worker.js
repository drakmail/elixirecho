// Cloudflare Worker that mints short-lived Cloudflare Realtime TURN credentials
// without exposing TURN_KEY_API_TOKEN inside the mobile app.
export default {
  async fetch(request, env) {
    if (request.method !== "POST") {
      return new Response("Method Not Allowed", {
        status: 405,
        headers: { Allow: "POST" },
      });
    }

    const url = new URL(request.url);
    if (url.pathname !== "/" && url.pathname !== "/v1/turn") {
      return new Response("Not Found", { status: 404 });
    }

    if (!env.TURN_KEY_ID || !env.TURN_KEY_API_TOKEN) {
      return new Response("TURN credentials not configured", { status: 503 });
    }

    let ttl = 3600;
    try {
      const body = await request.json();
      if (typeof body?.ttl === "number" && Number.isFinite(body.ttl)) {
        ttl = Math.min(86400, Math.max(300, Math.floor(body.ttl)));
      }
    } catch {
      // Empty or non-JSON body falls back to default TTL.
    }

    const upstream = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(env.TURN_KEY_ID)}/credentials/generate-ice-servers`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${env.TURN_KEY_API_TOKEN}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ ttl }),
      },
    );

    if (!upstream.ok) {
      return new Response("Upstream TURN error", { status: 502 });
    }

    const data = await upstream.json();
    const iceServers = Array.isArray(data?.iceServers)
      ? data.iceServers
      : data?.iceServers
        ? [data.iceServers]
        : [];

    return Response.json(
      { iceServers, ttl },
      {
        headers: {
          "Cache-Control": "no-store",
        },
      },
    );
  },
};
