import express, { type Express } from "express";
import cors from "cors";
import pinoHttp from "pino-http";
import router from "./routes";
import { logger } from "./lib/logger";

const app: Express = express();

app.use(
  pinoHttp({
    logger,
    serializers: {
      req(req) {
        return {
          id: req.id,
          method: req.method,
          url: req.url?.split("?")[0],
        };
      },
      res(res) {
        return {
          statusCode: res.statusCode,
        };
      },
    },
  }),
);
// Keep CORS open for the native Android app, emulator, and local web clients.
// The API does not rely on credentialed browser cookies.
app.use(cors());

app.use(express.json({ limit: "20mb" }));
app.use(express.urlencoded({ extended: true, limit: "20mb" }));

app.use("/api", router);

app.use((err: unknown, _req: express.Request, res: express.Response, _next: express.NextFunction) => {
  const errorRecord =
    typeof err === "object" && err !== null
      ? (err as { status?: unknown; code?: unknown; name?: unknown })
      : undefined;
  const isMulterError = errorRecord?.name === "MulterError";
  const status =
    errorRecord?.code === "LIMIT_FILE_SIZE"
      ? 413
      : isMulterError
        ? 400
        : typeof errorRecord?.status === "number"
          ? errorRecord.status
          : 500;
  const message =
    status === 413
      ? "Request body is too large."
      : status === 400
        ? "The request could not be parsed."
        : "An unexpected server error occurred.";

  if (status >= 500) {
    const errorName = err instanceof Error ? err.name : "UnknownError";
    logger.error({ errorName }, "Unhandled request error");
  }

  res.status(status).json({ error: message });
});

export default app;
