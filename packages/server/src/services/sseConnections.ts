import type { FastifyInstance } from "fastify";
import type { ServerResponse } from "node:http";

// Hijacked SSE responses never become idle. End them before HTTP server.close()
// waits for active requests, rather than from the later onClose store cleanup.
export function trackSseConnections(app: FastifyInstance): (response: ServerResponse, cleanup: () => void) => void {
  const connections = new Set<() => void>();
  app.addHook("preClose", async () => {
    for (const close of connections) close();
  });

  return (response, cleanup) => {
    const forget = () => {
      connections.delete(close);
      response.off("close", forget);
      cleanup();
    };
    const close = () => {
      forget();
      response.end();
    };
    connections.add(close);
    response.once("close", forget);
  };
}
