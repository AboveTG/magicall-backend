import app from "./app";
import { logger } from "./lib/logger";
import { createServer } from "node:http";
import { attachLiveVoice } from "./routes/voice-live";

const rawPort = process.env.PORT?.trim() || "3000";
const port = Number(rawPort);
const host = process.env.HOST?.trim() || "0.0.0.0";

if (!Number.isInteger(port) || port <= 0 || port > 65_535) {
  throw new Error(`Invalid PORT value: "${rawPort}"`);
}

const server = createServer(app);
attachLiveVoice(server);
server.listen(port, host, () => {
  logger.info({ host, port }, "Server listening");
});
