type ClientWindow = {
  startedAt: number;
  sessions: number;
};

export type SessionLimitResult =
  | { allowed: true }
  | { allowed: false; retryAfterMs: number };

/**
 * Limits Gemini Live session starts per client in a fixed window. Expired
 * clients are removed on each check, and the map has a hard size ceiling so
 * arbitrary client identifiers cannot grow memory without bound.
 */
export class VoiceSessionLimiter {
  private readonly clients = new Map<string, ClientWindow>();

  constructor(
    private readonly maxSessions: number,
    private readonly windowMs: number,
    private readonly maxClients = 10_000,
  ) {
    if (!Number.isInteger(maxSessions) || maxSessions < 1) {
      throw new Error("maxSessions must be a positive integer.");
    }
    if (!Number.isFinite(windowMs) || windowMs <= 0) {
      throw new Error("windowMs must be positive.");
    }
    if (!Number.isInteger(maxClients) || maxClients < 1) {
      throw new Error("maxClients must be a positive integer.");
    }
  }

  consume(clientId: string, now = Date.now()): SessionLimitResult {
    this.cleanup(now);

    const existing = this.clients.get(clientId);
    if (existing && existing.sessions >= this.maxSessions) {
      return {
        allowed: false,
        retryAfterMs: Math.max(0, existing.startedAt + this.windowMs - now),
      };
    }

    if (existing) {
      existing.sessions += 1;
      return { allowed: true };
    }

    if (this.clients.size >= this.maxClients) {
      let earliestExpiration = Number.POSITIVE_INFINITY;
      for (const window of this.clients.values()) {
        earliestExpiration = Math.min(
          earliestExpiration,
          window.startedAt + this.windowMs,
        );
      }
      return {
        allowed: false,
        retryAfterMs: Math.max(0, earliestExpiration - now),
      };
    }
    this.clients.set(clientId, { startedAt: now, sessions: 1 });
    return { allowed: true };
  }

  /** Removes expired client windows and returns the number of removed entries. */
  cleanup(now = Date.now()): number {
    let removed = 0;
    for (const [clientId, window] of this.clients) {
      if (now >= window.startedAt + this.windowMs) {
        this.clients.delete(clientId);
        removed += 1;
      }
    }
    return removed;
  }
}
