import assert from "node:assert/strict";
import { createServer } from "node:http";
import test from "node:test";
import {
  GoogleGenAI,
  type LiveServerMessage,
  type Session,
} from "@google/genai";
import { WebSocket } from "ws";
import {
  attachLiveVoice,
  handleClientMessage,
  forwardLiveMessage,
} from "../src/routes/voice-live";
import {
  buildVoiceSystemInstruction,
  voiceCharacters,
  type CharacterId,
} from "../src/lib/voice-characters";

type ConnectParameters = Parameters<GoogleGenAI["live"]["connect"]>[0];

class FakeSocket {
  readyState = WebSocket.OPEN;
  messages: Array<string | Buffer> = [];
  closeCalls: Array<{ code?: number; reason?: string }> = [];

  send(data: string | Buffer): void {
    this.messages.push(data);
  }

  close(code?: number, reason?: string): void {
    this.closeCalls.push({ code, reason });
    this.readyState = WebSocket.CLOSED;
  }

  jsonMessages(): Array<Record<string, unknown>> {
    return this.messages
      .filter((message): message is string => typeof message === "string")
      .map((message) => JSON.parse(message) as Record<string, unknown>);
  }
}

function makeSession() {
  return {
    closeCalls: 0,
    realtimeInputs: [] as unknown[],
    close() {
      this.closeCalls += 1;
    },
    sendRealtimeInput(input: unknown) {
      this.realtimeInputs.push(input);
    },
  };
}

function makeAI(options: { rejectPrimary?: boolean } = {}) {
  const voicesRequested: string[] = [];
  const session = makeSession();
  let connectCount = 0;
  const factory = () => ({
    live: {
      connect: async (parameters: ConnectParameters) => {
        const voiceName =
          parameters.config?.speechConfig?.voiceConfig?.prebuiltVoiceConfig
            ?.voiceName;
        assert.equal(typeof voiceName, "string");
        voicesRequested.push(voiceName);
        connectCount += 1;
        if (options.rejectPrimary && connectCount === 1) {
          throw new Error("Primary voice unavailable");
        }
        parameters.callbacks.onmessage({
          setupComplete: {},
        } as LiveServerMessage);
        return session as unknown as Session;
      },
    },
  });

  return {
    factory,
    voicesRequested,
    session,
  };
}

function newState() {
  return { receivedBytes: 0, started: false };
}

async function startSession(
  socket: FakeSocket,
  characterId: string,
  aiFactory: ReturnType<typeof makeAI>["factory"],
  clientId = `test-${characterId}`,
) {
  const state = newState();
  handleClientMessage(
    socket as unknown as WebSocket,
    Buffer.from(JSON.stringify({ type: "start", characterId })),
    false,
    state,
    clientId,
    aiFactory,
  );
  await new Promise<void>((resolve) => setTimeout(resolve, 0));
  return state;
}

test("Santa's voice instructions invite a Christmas wishlist and use parent-provided deeds", () => {
  const instruction = buildVoiceSystemInstruction(
    "santa",
    undefined,
    "shared their toys with a friend",
  );
  assert.match(instruction, /share what they hope for Christmas/i);
  assert.match(instruction, /listen closely to wishlist items/i);
  assert.match(
    instruction,
    /shared these positive deeds: shared their toys with a friend/i,
  );
  assert.match(instruction, /without inventing details or pressuring the child/i);
});

async function waitFor(predicate: () => boolean): Promise<void> {
  for (let attempt = 0; attempt < 50; attempt += 1) {
    if (predicate()) return;
    await new Promise<void>((resolve) => setTimeout(resolve, 0));
  }
  assert.fail("Timed out waiting for the voice session state to change.");
}

function receiveJson(socket: WebSocket): Promise<Record<string, unknown>> {
  return new Promise((resolve, reject) => {
    socket.once("message", (data, isBinary) => {
      if (isBinary) {
        reject(new Error("Expected a JSON voice message."));
        return;
      }
      try {
        resolve(JSON.parse(data.toString()) as Record<string, unknown>);
      } catch (error) {
        reject(error);
      }
    });
  });
}

test("each character connects only with its configured primary voice or fallback", async () => {
  const previousApiKey = process.env.GEMINI_API_KEY;
  process.env.GEMINI_API_KEY = "voice-live-test-key";
  try {
    for (const characterId of Object.keys(voiceCharacters) as CharacterId[]) {
      const character = voiceCharacters[characterId];

      const primarySocket = new FakeSocket();
      const primaryAI = makeAI();
      await startSession(
        primarySocket,
        characterId,
        primaryAI.factory,
        `primary-${characterId}`,
      );
      assert.deepEqual(primaryAI.voicesRequested, [character.voiceName]);
      const primaryReady = primarySocket.jsonMessages()[0];
      assert.equal(typeof primaryReady?.sessionId, "string");
      assert.deepEqual(
        {
          ...primaryReady,
          sessionId: undefined,
        },
        {
          type: "ready",
          sessionId: undefined,
          characterId,
          voiceName: character.voiceName,
          voiceTone: character.voiceTone,
          fallbackUsed: false,
          formats: {
            inputAudioFormat: {
              encoding: "pcm_s16le",
              sampleRateHz: 16_000,
              channels: 1,
            },
            outputAudioFormat: {
              encoding: "pcm_s16le",
              sampleRateHz: 24_000,
              channels: 1,
            },
          },
          inputAudioFormat: {
            encoding: "pcm_s16le",
            sampleRateHz: 16_000,
            channels: 1,
          },
          outputAudioFormat: {
            encoding: "pcm_s16le",
            sampleRateHz: 24_000,
            channels: 1,
          },
        },
      );

      const fallbackSocket = new FakeSocket();
      const fallbackAI = makeAI({ rejectPrimary: true });
      await startSession(
        fallbackSocket,
        characterId,
        fallbackAI.factory,
        `fallback-${characterId}`,
      );
      assert.deepEqual(fallbackAI.voicesRequested, [
        character.voiceName,
        character.fallbackVoiceName,
      ]);
      const ready = fallbackSocket.jsonMessages()[0];
      assert.equal(ready?.voiceName, character.fallbackVoiceName);
      assert.equal(ready?.fallbackUsed, true);
      assert.deepEqual(ready?.formats, {
        inputAudioFormat: {
          encoding: "pcm_s16le",
          sampleRateHz: 16_000,
          channels: 1,
        },
        outputAudioFormat: {
          encoding: "pcm_s16le",
          sampleRateHz: 24_000,
          channels: 1,
        },
      });
      assert.deepEqual(ready?.inputAudioFormat, {
        encoding: "pcm_s16le",
        sampleRateHz: 16_000,
        channels: 1,
      });
      assert.deepEqual(ready?.outputAudioFormat, {
        encoding: "pcm_s16le",
        sampleRateHz: 24_000,
        channels: 1,
      });
    }
  } finally {
    if (previousApiKey === undefined) delete process.env.GEMINI_API_KEY;
    else process.env.GEMINI_API_KEY = previousApiKey;
  }
});

test("reports setup-time Gemini errors and closes late sessions", async (t) => {
  const previousApiKey = process.env.GEMINI_API_KEY;
  process.env.GEMINI_API_KEY = "voice-live-test-key";
  try {
    for (const failureType of ["error", "close"] as const) {
      await t.test(`Gemini ${failureType} before setup completes`, async () => {
        const socket = new FakeSocket();
        const callbacks: ConnectParameters["callbacks"][] = [];
        const resolveConnections: Array<(session: Session) => void> = [];
        const factory = () => ({
          live: {
            connect: (parameters: ConnectParameters) => {
              callbacks.push(parameters.callbacks);
              if (failureType === "error") {
                parameters.callbacks.onerror({ error: new Error("Startup failed.") });
              } else {
                parameters.callbacks.onclose();
              }
              return new Promise<Session>((resolve) => resolveConnections.push(resolve));
            },
          },
        });

        handleClientMessage(
          socket as unknown as WebSocket,
          Buffer.from(JSON.stringify({ type: "start", characterId: "santa" })),
          false,
          newState(),
          `startup-${failureType}-${Date.now()}`,
          factory,
        );
        await waitFor(() => socket.closeCalls.length > 0);

        assert.equal(callbacks.length, 2, "the configured fallback should also be tried");
        assert.deepEqual(socket.jsonMessages(), [
          {
            type: "error",
            error: "This character's configured voices are unavailable. No default voice was used.",
          },
        ]);
        assert.equal(socket.closeCalls[0]?.code, 1011);

        const lateSessions = [makeSession(), makeSession()];
        resolveConnections.forEach((resolve, index) => {
          resolve(lateSessions[index] as unknown as Session);
        });
        await new Promise<void>((resolve) => setTimeout(resolve, 0));
        assert.deepEqual(lateSessions.map((session) => session.closeCalls), [1, 1]);
      });
    }
  } finally {
    if (previousApiKey === undefined) delete process.env.GEMINI_API_KEY;
    else process.env.GEMINI_API_KEY = previousApiKey;
  }
});

test("times out both configured voices and closes late sessions", async (t) => {
  const previousApiKey = process.env.GEMINI_API_KEY;
  process.env.GEMINI_API_KEY = "voice-live-test-key";
  t.mock.timers.enable({ apis: ["setTimeout"] });

  try {
    const socket = new FakeSocket();
    const voicesRequested: string[] = [];
    const resolveConnections: Array<(session: Session) => void> = [];
    const factory = () => ({
      live: {
        connect: (parameters: ConnectParameters) => {
          const voiceName =
            parameters.config?.speechConfig?.voiceConfig?.prebuiltVoiceConfig
              ?.voiceName;
          assert.equal(typeof voiceName, "string");
          voicesRequested.push(voiceName);
          return new Promise<Session>((resolve) => resolveConnections.push(resolve));
        },
      },
    });

    handleClientMessage(
      socket as unknown as WebSocket,
      Buffer.from(JSON.stringify({ type: "start", characterId: "santa" })),
      false,
      newState(),
      `setup-timeout-${Date.now()}`,
      factory,
    );

    assert.deepEqual(voicesRequested, [voiceCharacters.santa.voiceName]);
    t.mock.timers.tick(15_000);
    for (let index = 0; index < 10; index += 1) await Promise.resolve();

    assert.deepEqual(voicesRequested, [
      voiceCharacters.santa.voiceName,
      voiceCharacters.santa.fallbackVoiceName,
    ]);
    t.mock.timers.tick(15_000);
    for (let index = 0; index < 10; index += 1) await Promise.resolve();

    assert.deepEqual(socket.jsonMessages(), [
      {
        type: "error",
        error: "This character's configured voices are unavailable. No default voice was used.",
      },
    ]);
    assert.equal(socket.closeCalls[0]?.code, 1011);
    assert.equal(resolveConnections.length, 2);

    const lateSessions = [makeSession(), makeSession()];
    resolveConnections.forEach((resolve, index) => {
      resolve(lateSessions[index] as unknown as Session);
    });
    for (let index = 0; index < 10; index += 1) await Promise.resolve();

    assert.deepEqual(lateSessions.map((session) => session.closeCalls), [1, 1]);
  } finally {
    if (previousApiKey === undefined) delete process.env.GEMINI_API_KEY;
    else process.env.GEMINI_API_KEY = previousApiKey;
  }
});

test("reports and cleans up established Gemini sessions on error or closure", async (t) => {
  const previousApiKey = process.env.GEMINI_API_KEY;
  process.env.GEMINI_API_KEY = "voice-live-test-key";
  let clientNumber = 0;

  try {
    for (const failureType of ["error", "close"] as const) {
      await t.test(`Gemini ${failureType} after setup completes`, async () => {
        const session = makeSession();
        let callbacks: ConnectParameters["callbacks"] | undefined;
        const factory = () => ({
          live: {
            connect: async (parameters: ConnectParameters) => {
              callbacks = parameters.callbacks;
              parameters.callbacks.onmessage({ setupComplete: {} } as LiveServerMessage);
              return session as unknown as Session;
            },
          },
        });
        const server = createServer();
        attachLiveVoice(server, factory);
        await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));

        const address = server.address();
        assert.ok(address && typeof address !== "string");
        const client = new WebSocket(`ws://127.0.0.1:${address.port}/api/chat/voice/live`, {
          headers: { "x-forwarded-for": `198.51.100.${++clientNumber}` },
        });

        try {
          await new Promise<void>((resolve, reject) => {
            client.once("open", resolve);
            client.once("error", reject);
          });
          const readyMessage = receiveJson(client);
          client.send(JSON.stringify({ type: "start", characterId: "santa" }));
          assert.equal((await readyMessage).type, "ready");
          assert.ok(callbacks);

          const disconnectMessage = receiveJson(client);
          const closed = new Promise<number>((resolve) => {
            client.once("close", (code) => resolve(code));
          });
          if (failureType === "error") {
            callbacks.onerror({ error: new Error("Gemini connection dropped.") });
          } else {
            callbacks.onclose();
          }
          const message = await disconnectMessage;
          const closeCode = await closed;

          if (failureType === "error") {
            assert.deepEqual(message, {
              type: "error",
              error: "The character voice connection ended unexpectedly.",
            });
            assert.equal(closeCode, 1011);
          } else {
            assert.deepEqual(message, { type: "live_session_closed" });
            assert.equal(closeCode, 1011);
          }
          await waitFor(() => session.closeCalls === 1);
          assert.equal(session.closeCalls, 1);
        } finally {
          if (client.readyState === WebSocket.OPEN) client.close();
          await new Promise<void>((resolve, reject) => {
            server.close((error) => error ? reject(error) : resolve());
          });
        }
      });
    }
  } finally {
    if (previousApiKey === undefined) delete process.env.GEMINI_API_KEY;
    else process.env.GEMINI_API_KEY = previousApiKey;
  }
});

test("rejects invalid character IDs before contacting Gemini", () => {
  const socket = new FakeSocket();
  let factoryCalls = 0;
  const factory = () => {
    factoryCalls += 1;
    return {
      live: { connect: async () => makeSession() as unknown as Session },
    };
  };

  handleClientMessage(
    socket as unknown as WebSocket,
    Buffer.from(JSON.stringify({ type: "start", characterId: "wizard" })),
    false,
    newState(),
    "invalid-character-test",
    factory,
  );

  assert.equal(factoryCalls, 0);
  assert.equal(socket.jsonMessages()[0]?.type, "error");
  assert.match(String(socket.jsonMessages()[0]?.error), /characterId must be/);
  assert.equal(socket.closeCalls[0]?.code, 1008);
});

test("audio, audio_end, and end controls are forwarded or closed gracefully", async () => {
  const previousApiKey = process.env.GEMINI_API_KEY;
  process.env.GEMINI_API_KEY = "voice-live-test-key";
  try {
    const socket = new FakeSocket();
    const ai = makeAI();
    const state = await startSession(socket, "santa", ai.factory);

    handleClientMessage(
      socket as unknown as WebSocket,
      Buffer.from([1, 2, 3, 4]),
      true,
      state,
      "audio-controls-test",
      ai.factory,
    );
    assert.deepEqual(ai.session.realtimeInputs[0], {
      audio: {
        data: Buffer.from([1, 2, 3, 4]).toString("base64"),
        mimeType: "audio/pcm;rate=16000",
      },
    });

    handleClientMessage(
      socket as unknown as WebSocket,
      Buffer.from(JSON.stringify({ type: "audio_end" })),
      false,
      state,
      "audio-controls-test",
      ai.factory,
    );
    assert.deepEqual(ai.session.realtimeInputs[1], { audioStreamEnd: true });

    handleClientMessage(
      socket as unknown as WebSocket,
      Buffer.from(JSON.stringify({ type: "end" })),
      false,
      state,
      "audio-controls-test",
      ai.factory,
    );
    assert.equal(ai.session.closeCalls, 1);
    assert.equal(socket.closeCalls[0]?.code, 1000);
  } finally {
    if (previousApiKey === undefined) delete process.env.GEMINI_API_KEY;
    else process.env.GEMINI_API_KEY = previousApiKey;
  }
});

test("output transcripts identify the selected character and input transcripts remain child-role", () => {
  for (const characterId of Object.keys(voiceCharacters) as CharacterId[]) {
    const socket = new FakeSocket();
    forwardLiveMessage(socket as unknown as WebSocket, characterId, {
      serverContent: {
        inputTranscription: { text: "Hello", finished: true },
        outputTranscription: { text: "Welcome!", finished: true },
      },
    } as LiveServerMessage);

    assert.deepEqual(socket.jsonMessages(), [
      {
        type: "transcript",
        role: "child",
        text: "Hello",
        finished: true,
      },
      {
        type: "transcript",
        role: characterId,
        characterName: voiceCharacters[characterId].name,
        text: "Welcome!",
        finished: true,
      },
    ]);
  }
});

test("generationComplete does not end the turn and audio is forwarded through turnComplete", () => {
  const socket = new FakeSocket();
  const characterId = "santa";
  const audioChunks = [
    Buffer.from([1, 2]),
    Buffer.from([3, 4]),
    Buffer.from([5, 6]),
  ];

  forwardLiveMessage(socket as unknown as WebSocket, characterId, {
    serverContent: {
      generationComplete: true,
      modelTurn: {
        parts: [{ inlineData: { data: audioChunks[0]!.toString("base64") } }],
      },
    },
  } as LiveServerMessage);

  assert.deepEqual(socket.messages, [audioChunks[0]]);
  assert.deepEqual(socket.jsonMessages(), []);

  forwardLiveMessage(socket as unknown as WebSocket, characterId, {
    serverContent: {
      modelTurn: {
        parts: [{ inlineData: { data: audioChunks[1]!.toString("base64") } }],
      },
    },
  } as LiveServerMessage);

  assert.deepEqual(socket.messages, [audioChunks[0], audioChunks[1]]);
  assert.deepEqual(socket.jsonMessages(), []);

  forwardLiveMessage(socket as unknown as WebSocket, characterId, {
    serverContent: {
      turnComplete: true,
      modelTurn: {
        parts: [{ inlineData: { data: audioChunks[2]!.toString("base64") } }],
      },
    },
  } as LiveServerMessage);

  assert.deepEqual(socket.messages, [
    audioChunks[0],
    audioChunks[1],
    audioChunks[2],
    JSON.stringify({ type: "turn_complete" }),
  ]);
  assert.deepEqual(socket.jsonMessages(), [{ type: "turn_complete" }]);
});
