import { GoogleGenAI, Modality, type LiveServerMessage, type Session } from "@google/genai";
import type { IncomingMessage, Server } from "node:http";
import { randomUUID } from "node:crypto";
import { WebSocket, WebSocketServer, type RawData } from "ws";
import { logger } from "../lib/logger";
import { VoiceSessionLimiter } from "../lib/voice-session-limiter";
import {
  buildVoiceSystemInstruction,
  isCharacterId,
  voiceCharacters,
  type CharacterId,
} from "../lib/voice-characters";

const LIVE_PATH = "/api/chat/voice/live";
const LIVE_MODEL = "gemini-2.0-flash-exp";
const INPUT_SAMPLE_RATE = 16_000;
const MAX_SESSION_MS = 5 * 60 * 1_000;
const MAX_INPUT_BYTES = 18 * 1024 * 1024;
const MAX_CONCURRENT_SESSIONS = 20;
const MAX_AUDIO_FRAME_BYTES = 32 * 1024;
const VOICE_SETUP_TIMEOUT_MS = 15_000;
// Five valid starts per client in a fixed ten-minute window.
const MAX_STARTS_PER_CLIENT = 5;
const CLIENT_START_WINDOW_MS = 10 * 60 * 1_000;
let activeSessions = 0;
const sessionLimiter = new VoiceSessionLimiter(
  MAX_STARTS_PER_CLIENT,
  CLIENT_START_WINDOW_MS,
);
type LiveAI = Pick<GoogleGenAI, "live">;
type LiveAIFactory = (apiKey: string) => LiveAI;
type VoiceClientState = {
  session?: Session;
  receivedBytes: number;
  started: boolean;
};

type StartMessage = {
  type: "start";
  characterId: string;
  childName?: string;
  childDeeds?: string;
};

function sendJson(socket: WebSocket, payload: Record<string, unknown>): void {
  if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(payload));
}

function shortText(value: unknown, maxLength: number): string | undefined {
  if (typeof value !== "string") return undefined;
  const normalized = value.trim();
  return normalized ? normalized.slice(0, maxLength) : undefined;
}

function closeWithError(socket: WebSocket, code: number, error: string): void {
  sendJson(socket, { type: "error", error });
  socket.close(code, error.slice(0, 120));
}

export function forwardLiveMessage(
  socket: WebSocket,
  characterId: CharacterId,
  message: LiveServerMessage,
): void {
  const content = message.serverContent;
  if (!content) return;
  if (content.generationComplete || content.turnComplete) {
    logger.info(
      {
        characterId,
        generationComplete: content.generationComplete === true,
        turnComplete: content.turnComplete === true,
        waitingForInput: content.waitingForInput === true,
        interactionStatus: content.interactionStatus ?? null,
      },
      "Gemini Live turn finished generating",
    );
  }

  if (content.inputTranscription?.text) {
    sendJson(socket, {
      type: "transcript",
      role: "child",
      text: content.inputTranscription.text,
      finished: content.inputTranscription.finished ?? false,
    });
  }
  if (content.outputTranscription?.text) {
    sendJson(socket, {
      type: "transcript",
      role: characterId,
      characterName: voiceCharacters[characterId].name,
      text: content.outputTranscription.text,
      finished: content.outputTranscription.finished ?? false,
    });
  }
  if (content.interrupted) sendJson(socket, { type: "interrupted" });

  for (const part of content.modelTurn?.parts ?? []) {
    const audioData = part.inlineData?.data;
    if (!audioData || socket.readyState !== WebSocket.OPEN) continue;
    const audioBytes = Buffer.from(audioData, "base64");
    if (audioBytes.byteLength) socket.send(audioBytes, { binary: true });
  }

  if (content.turnComplete) sendJson(socket, { type: "turn_complete" });
}

async function connectWithExplicitVoice(
  socket: WebSocket,
  message: StartMessage,
  characterId: CharacterId,
  voiceName: string,
  ai: LiveAI,
): Promise<Session> {
  let rejectStartup!: (error: Error) => void;
  let setupComplete = false;
  const startupError = new Promise<never>((_resolve, reject) => {
    rejectStartup = reject;
  });
  const connection = ai.live.connect({
    model: LIVE_MODEL,
    config: {
      // Always select a named voice. Never connect with Gemini's default voice.
      responseModalities: [Modality.AUDIO],
      temperature: voiceCharacters[characterId].temperature,
      speechConfig: {
        voiceConfig: {
          prebuiltVoiceConfig: { voiceName },
        },
      },
      inputAudioTranscription: {},
      outputAudioTranscription: {},
      systemInstruction: buildVoiceSystemInstruction(
        characterId,
        shortText(message.childName, 80),
        shortText(message.childDeeds, 1_000),
      ),
    },
    callbacks: {
      onmessage: (liveMessage) => {
        if (liveMessage.setupComplete) setupComplete = true;
        forwardLiveMessage(socket, characterId, liveMessage);
      },
      onerror: (event) => {
        const error = event.error instanceof Error
          ? event.error
          : new Error("Gemini Live reported a connection error.");
        if (!setupComplete) {
          rejectStartup(error);
          return;
        }
        logger.error(
          {
            characterId: message.characterId,
            voiceName,
            errorName: error.name,
          },
          "Gemini Live character voice failed",
        );
        closeWithError(socket, 1011, "The character voice connection ended unexpectedly.");
      },
      onclose: () => {
        if (!setupComplete) {
          rejectStartup(new Error("Gemini Live closed before confirming the configured voice."));
          return;
        }
        if (socket.readyState === WebSocket.OPEN) {
          sendJson(socket, { type: "live_session_closed" });
          socket.close(1011, "Gemini Live session ended.");
        }
      },
    },
  });

  let timeout: ReturnType<typeof setTimeout> | undefined;
  const setupTimeout = new Promise<never>((_resolve, reject) => {
    timeout = setTimeout(
      () => reject(new Error("Gemini Live did not confirm the configured voice in time.")),
      VOICE_SETUP_TIMEOUT_MS,
    );
  });

  try {
    return await Promise.race([connection, startupError, setupTimeout]);
  } catch (error) {
    // connect() can resolve after a startup callback or timeout already won the race.
    // Close that late session instead of leaving an orphaned Gemini connection.
    void connection.then((session) => session.close()).catch(() => {});
    throw error;
  } finally {
    if (timeout) clearTimeout(timeout);
  }
}

async function startLiveSession(
  socket: WebSocket,
  message: StartMessage,
  characterId: keyof typeof voiceCharacters,
  createAI: LiveAIFactory = (apiKey) => new GoogleGenAI({ apiKey }),
): Promise<{ session: Session; voiceName: string; fallbackUsed: boolean }> {
  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey) throw new Error("Voice service is not configured yet.");

  const character = voiceCharacters[characterId];
  const ai = createAI(apiKey);
  const voiceCandidates = [
    { voiceName: character.voiceName, fallbackUsed: false },
    { voiceName: character.fallbackVoiceName, fallbackUsed: true },
  ];
  let lastError: unknown;

  for (const candidate of voiceCandidates) {
    try {
      const session = await connectWithExplicitVoice(
        socket,
        message,
        characterId,
        candidate.voiceName,
        ai,
      );
      return { session, ...candidate };
    } catch (err) {
      lastError = err;
      logger.warn(
        {
          characterId,
          voiceName: candidate.voiceName,
          errorName: err instanceof Error ? err.name : "UnknownError",
        },
        candidate.fallbackUsed
          ? "Configured primary and similar fallback voice were unavailable"
          : "Primary character voice unavailable; trying its configured similar voice",
      );
    }
  }

  throw new Error(
    `Neither configured voice is available for ${character.name}; default voice is disabled. ${lastError instanceof Error ? lastError.name : ""}`,
  );
}

export function handleClientMessage(
  socket: WebSocket,
  data: RawData,
  isBinary: boolean,
  state: VoiceClientState,
  clientId: string,
  createAI?: LiveAIFactory,
): void {
  if (isBinary) {
    if (!state.session || !state.started) {
      closeWithError(socket, 1008, "Start the voice session before sending audio.");
      return;
    }

    const chunk = Buffer.isBuffer(data) ? data : Buffer.from(data as ArrayBuffer);
    state.receivedBytes += chunk.byteLength;
    if (state.receivedBytes > MAX_INPUT_BYTES) {
      closeWithError(socket, 1009, "This voice session reached its audio size limit.");
      return;
    }

    state.session.sendRealtimeInput({
      audio: {
        data: chunk.toString("base64"),
        mimeType: `audio/pcm;rate=${INPUT_SAMPLE_RATE}`,
      },
    });
    return;
  }

  let message: unknown;
  try {
    message = JSON.parse(data.toString());
  } catch {
    closeWithError(socket, 1007, "Control messages must be valid JSON.");
    return;
  }
  if (!message || typeof message !== "object") {
    closeWithError(socket, 1007, "A valid control message is required.");
    return;
  }
  const control = message as Record<string, unknown>;

  if (control.type === "start") {
    if (state.started) {
      closeWithError(socket, 1008, "A voice session has already been started.");
      return;
    }
    if (!isCharacterId(control.characterId)) {
      closeWithError(
        socket,
        1008,
        'characterId must be "santa", "tooth_fairy", "easter_bunny", or "police_officer".',
      );
      return;
    }
    const limit = sessionLimiter.consume(clientId);
    if (!limit.allowed) {
      const retryMinutes = Math.max(1, Math.ceil(limit.retryAfterMs / 60_000));
      closeWithError(
        socket,
        1008,
        `Too many voice sessions. Try again in about ${retryMinutes} minute${retryMinutes === 1 ? "" : "s"}.`,
      );
      return;
    }
    state.started = true;
    void startLiveSession(
      socket,
      control as StartMessage,
      control.characterId,
      createAI,
    )
      .then(({ session, voiceName, fallbackUsed }) => {
        if (socket.readyState !== WebSocket.OPEN) {
          session.close();
          return;
        }
        state.session = session;
        const character = voiceCharacters[control.characterId as keyof typeof voiceCharacters];
        const inputAudioFormat = {
          encoding: "pcm_s16le",
          sampleRateHz: INPUT_SAMPLE_RATE,
          channels: 1,
        };
        const outputAudioFormat = {
          encoding: "pcm_s16le",
          sampleRateHz: 24_000,
          channels: 1,
        };
        sendJson(socket, {
          type: "ready",
          sessionId: randomUUID(),
          characterId: control.characterId,
          voiceName,
          voiceTone: character.voiceTone,
          fallbackUsed,
          formats: {
            inputAudioFormat,
            outputAudioFormat,
          },
          inputAudioFormat,
          outputAudioFormat,
        });
      })
      .catch((err: unknown) => {
        logger.error(
          {
            characterId: control.characterId,
            errorName: err instanceof Error ? err.name : "UnknownError",
          },
          "Could not open Gemini Live session",
        );
        closeWithError(
          socket,
          1011,
          "This character's configured voices are unavailable. No default voice was used.",
        );
      });
    return;
  }

  if (control.type === "audio_end") {
    if (!state.session) {
      closeWithError(socket, 1008, "The voice session is not ready.");
      return;
    }
    state.session.sendRealtimeInput({ audioStreamEnd: true });
    return;
  }

  if (control.type === "end") {
    state.session?.close();
    socket.close(1000, "Voice session ended.");
    return;
  }

  closeWithError(socket, 1007, "Unsupported voice control message.");
}

function isVoicePath(request: IncomingMessage): boolean {
  try {
    return new URL(request.url ?? "/", "http://localhost").pathname === LIVE_PATH;
  } catch {
    return false;
  }
}

function getClientId(request: IncomingMessage): string {
  // The hosting proxy provides the original client address in X-Forwarded-For.
  // Never log this identifier; it is used only for in-memory throttling.
  const forwardedFor = request.headers["x-forwarded-for"];
  const forwardedAddress = (Array.isArray(forwardedFor) ? forwardedFor[0] : forwardedFor)
    ?.split(",")[0]
    ?.trim();
  const address = forwardedAddress || request.socket.remoteAddress || "unknown";
  return address.slice(0, 64).toLowerCase();
}

export function attachLiveVoice(server: Server, createAI?: LiveAIFactory): void {
  const websocketServer = new WebSocketServer({
    noServer: true,
    maxPayload: MAX_AUDIO_FRAME_BYTES,
    perMessageDeflate: false,
  });

  server.on("upgrade", (request, socket, head) => {
    if (!isVoicePath(request)) {
      socket.destroy();
      return;
    }

    if (activeSessions >= MAX_CONCURRENT_SESSIONS) {
      socket.write("HTTP/1.1 503 Service Unavailable\r\n\r\n");
      socket.destroy();
      return;
    }

    websocketServer.handleUpgrade(request, socket, head, (client) => {
      websocketServer.emit("connection", client, request);
    });
  });

  websocketServer.on("connection", (socket, request) => {
    activeSessions += 1;
    // Preserve the same client key captured during the upgrade request.
    const clientId = getClientId(request);
    const state: { session?: Session; receivedBytes: number; started: boolean } = {
      receivedBytes: 0,
      started: false,
    };
    const sessionTimer = setTimeout(() => {
      closeWithError(socket, 1008, "The voice session reached its time limit.");
    }, MAX_SESSION_MS);
    const startTimer = setTimeout(() => {
      if (!state.started) {
        closeWithError(socket, 1008, "Start the voice session within 15 seconds.");
      }
    }, 15_000);

    socket.on("message", (data, isBinary) =>
      {
        if (!isBinary) {
          try {
            const message = JSON.parse(data.toString()) as { type?: unknown };
            if (message.type === "start") clearTimeout(startTimer);
          } catch {
            // The message handler reports invalid JSON to the client.
          }
        }
        handleClientMessage(socket, data, isBinary, state, clientId, createAI);
      },
    );
    socket.on("close", () => {
      clearTimeout(sessionTimer);
      clearTimeout(startTimer);
      activeSessions = Math.max(0, activeSessions - 1);
      state.session?.close();
    });
    socket.on("error", (err) => {
      logger.warn(
        { errorName: err instanceof Error ? err.name : "UnknownError" },
        "Client voice WebSocket closed with an error",
      );
      state.session?.close();
    });
  });
}
