import type { FastifyInstance } from "fastify";
import type { ServerResponse } from "node:http";

// Hijacked SSE responses never become idle. End them before HTTP server.close()
// waits for active requests, rather than from the later onClose store cleanup.
export function trackSseConnections(app: FastifyInstance): (response: ServerResponse, cleanup: () => void) => void {
  const connections = new Set<() => void>();
  let closing = false;
  app.addHook("preClose", async () => {
    closing = true;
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
    if (closing) {
      close();
      return;
    }
    connections.add(close);
    response.once("close", forget);
  };
}
