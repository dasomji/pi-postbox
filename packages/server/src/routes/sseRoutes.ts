import type { FastifyInstance } from "fastify";
import type { StateBroadcaster } from "../services/broadcaster.js";
import { POSTBOX_PROTOCOL_VERSION_HEADER, PROTOCOL_VERSION, withProtocolVersion } from "../protocol.js";
import { trackSseConnections } from "../services/sseConnections.js";

export async function registerSseRoutes(app: FastifyInstance, broadcaster: StateBroadcaster): Promise<void> {
  const trackConnection = trackSseConnections(app);
  app.get("/api/state/events", async (request, reply) => {
    reply.hijack();
    reply.raw.writeHead(200, {
      "Content-Type": "text/event-stream; charset=utf-8",
      "Cache-Control": "no-cache, no-store, must-revalidate",
      [POSTBOX_PROTOCOL_VERSION_HEADER]: PROTOCOL_VERSION,
      Connection: "keep-alive"
    });

    const sendState = (snapshot: unknown) => {
      if (reply.raw.destroyed || reply.raw.writableEnded) return;
      reply.raw.write(`event: state\ndata: ${JSON.stringify(withProtocolVersion(snapshot as Record<string, unknown>))}\n\n`);
    };

    const unsubscribe = broadcaster.subscribe(sendState);
    const keepAlive = setInterval(() => {
      if (!reply.raw.destroyed && !reply.raw.writableEnded) reply.raw.write(`event: heartbeat\ndata: ${JSON.stringify(withProtocolVersion({}))}\n\n`);
    }, 15_000);
    keepAlive.unref?.();

    const cleanup = () => {
      clearInterval(keepAlive);
      unsubscribe();
    };

    trackConnection(reply.raw, cleanup);
  });
}
