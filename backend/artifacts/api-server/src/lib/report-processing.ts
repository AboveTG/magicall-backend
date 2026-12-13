import { and, asc, count, eq, inArray, lt, sql } from "drizzle-orm";
import { db, processedCheckoutSessions } from "@workspace/db";

const PROCESSING_LEASE_MS = 15 * 60 * 1000;

export type ReportSessionClaim =
  | { state: "claimed" }
  | { state: "processing" }
  | { state: "completed"; dispatchId: string };

export type ReportProcessingStatus =
  | "not_started"
  | "processing"
  | "sending"
  | "retryable"
  | "failed"
  | "completed";

export type ReportHealthOverview = {
  counts: {
    retryable: number;
    processing: number;
    sending: number;
  };
  oldestAgeSeconds: {
    retryable: number | null;
    processing: number | null;
    sending: number | null;
  };
  sessions: Array<{
    checkoutSessionId: string;
    status: "retryable" | "processing" | "sending";
    ageSeconds: number;
  }>;
  totalCount: number;
  truncated: boolean;
};

const MONITORED_REPORT_STATUSES = ["retryable", "processing", "sending"] as const;

export async function getReportHealthOverview(
  limit = 100,
  now = new Date(),
): Promise<ReportHealthOverview> {
  const oldestTimestamp = sql<Date | null>`min(coalesce(
    ${processedCheckoutSessions.processingStartedAt},
    ${processedCheckoutSessions.createdAt}
  ))`;
  const ageTimestamp = sql<Date>`coalesce(
    ${processedCheckoutSessions.processingStartedAt},
    ${processedCheckoutSessions.createdAt}
  )`;

  const [aggregates, rows] = await Promise.all([
    db
      .select({
        status: processedCheckoutSessions.status,
        count: count(),
        oldestAt: oldestTimestamp,
      })
      .from(processedCheckoutSessions)
      .where(inArray(processedCheckoutSessions.status, [...MONITORED_REPORT_STATUSES]))
      .groupBy(processedCheckoutSessions.status),
    db
      .select({
        checkoutSessionId: processedCheckoutSessions.checkoutSessionId,
        status: processedCheckoutSessions.status,
        createdAt: processedCheckoutSessions.createdAt,
        processingStartedAt: processedCheckoutSessions.processingStartedAt,
      })
      .from(processedCheckoutSessions)
      .where(inArray(processedCheckoutSessions.status, [...MONITORED_REPORT_STATUSES]))
      .orderBy(asc(ageTimestamp))
      .limit(limit),
  ]);

  const countsByStatus: ReportHealthOverview["counts"] = {
    retryable: 0,
    processing: 0,
    sending: 0,
  };
  const oldestAgeByStatus: ReportHealthOverview["oldestAgeSeconds"] = {
    retryable: null,
    processing: null,
    sending: null,
  };

  for (const aggregate of aggregates) {
    if (!MONITORED_REPORT_STATUSES.includes(aggregate.status as (typeof MONITORED_REPORT_STATUSES)[number])) {
      continue;
    }
    const status = aggregate.status as (typeof MONITORED_REPORT_STATUSES)[number];
    countsByStatus[status] = aggregate.count;
    oldestAgeByStatus[status] =
      aggregate.oldestAt === null
        ? null
        : Math.max(0, Math.floor((now.getTime() - aggregate.oldestAt.getTime()) / 1_000));
  }

  const sessions = rows.map((row) => {
    const status = row.status as (typeof MONITORED_REPORT_STATUSES)[number];
    const ageBase = row.processingStartedAt ?? row.createdAt;
    return {
      checkoutSessionId: row.checkoutSessionId,
      status,
      ageSeconds: Math.max(0, Math.floor((now.getTime() - ageBase.getTime()) / 1_000)),
    };
  });
  const totalCount = Object.values(countsByStatus).reduce((sum, value) => sum + value, 0);

  return {
    counts: countsByStatus,
    oldestAgeSeconds: oldestAgeByStatus,
    sessions,
    totalCount,
    truncated: totalCount > sessions.length,
  };
}

export async function claimReportSession(
  checkoutSessionId: string,
): Promise<ReportSessionClaim> {
  const now = new Date();
  const [inserted] = await db
    .insert(processedCheckoutSessions)
    .values({
      checkoutSessionId,
      status: "processing",
      processingStartedAt: now,
    })
    .onConflictDoNothing({
      target: processedCheckoutSessions.checkoutSessionId,
    })
    .returning({
      checkoutSessionId: processedCheckoutSessions.checkoutSessionId,
    });

  if (inserted) return { state: "claimed" };

  const [retryClaim] = await db
    .update(processedCheckoutSessions)
    .set({
      status: "processing",
      processingStartedAt: now,
      completedAt: null,
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        inArray(processedCheckoutSessions.status, ["failed", "retryable"]),
      ),
    )
    .returning({
      checkoutSessionId: processedCheckoutSessions.checkoutSessionId,
    });

  if (retryClaim) return { state: "claimed" };

  const staleBefore = new Date(now.getTime() - PROCESSING_LEASE_MS);
  const [recoveredClaim] = await db
    .update(processedCheckoutSessions)
    .set({ processingStartedAt: now })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "processing"),
        lt(processedCheckoutSessions.processingStartedAt, staleBefore),
      ),
    )
    .returning({
      checkoutSessionId: processedCheckoutSessions.checkoutSessionId,
    });

  if (recoveredClaim) return { state: "claimed" };

  const [existing] = await db
    .select({
      status: processedCheckoutSessions.status,
      dispatchId: processedCheckoutSessions.dispatchId,
    })
    .from(processedCheckoutSessions)
    .where(eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId));

  if (existing?.status === "completed" && existing.dispatchId) {
    return {
      state: "completed",
      dispatchId: existing.dispatchId,
    };
  }
  if (existing?.status === "processing") return { state: "processing" };

  throw new Error("Could not claim the paid report session.");
}

export async function markReportSessionRetryable(
  checkoutSessionId: string,
): Promise<void> {
  await db
    .update(processedCheckoutSessions)
    .set({
      status: "retryable",
      dispatchId: null,
      processingStartedAt: null,
      completedAt: null,
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "processing"),
      ),
    );
}

export async function getReportSessionStatus(checkoutSessionId: string): Promise<{
  status: ReportProcessingStatus;
  dispatchId: string | null;
}> {
  const [session] = await db
    .select({
      status: processedCheckoutSessions.status,
      dispatchId: processedCheckoutSessions.dispatchId,
    })
    .from(processedCheckoutSessions)
    .where(eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId));

  if (!session) return { status: "not_started", dispatchId: null };

  const allowedStatuses: ReportProcessingStatus[] = [
    "processing",
    "sending",
    "retryable",
    "failed",
    "completed",
  ];
  return {
    status: allowedStatuses.includes(session.status as ReportProcessingStatus)
      ? (session.status as ReportProcessingStatus)
      : "failed",
    dispatchId: session.dispatchId,
  };
}

export async function beginReportEmailDispatch(
  checkoutSessionId: string,
  proposedDispatchId: string,
): Promise<string | null> {
  const [sending] = await db
    .update(processedCheckoutSessions)
    .set({
      status: "sending",
      dispatchId: sql`coalesce(${processedCheckoutSessions.dispatchId}, ${proposedDispatchId})`,
      processingStartedAt: new Date(),
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "processing"),
      ),
    )
    .returning({
      dispatchId: processedCheckoutSessions.dispatchId,
    });

  return sending?.dispatchId ?? null;
}

export async function markReportSessionDeliveryRetryable(
  checkoutSessionId: string,
): Promise<boolean> {
  const [retryable] = await db
    .update(processedCheckoutSessions)
    .set({
      status: "retryable",
      processingStartedAt: null,
      completedAt: null,
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "sending"),
      ),
    )
    .returning({ checkoutSessionId: processedCheckoutSessions.checkoutSessionId });

  return Boolean(retryable);
}

export async function markReportSessionFailed(
  checkoutSessionId: string,
): Promise<void> {
  await db
    .update(processedCheckoutSessions)
    .set({
      status: "failed",
      dispatchId: null,
      processingStartedAt: null,
      completedAt: null,
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "processing"),
      ),
    );
}

export async function markReportSessionCompleted(
  checkoutSessionId: string,
  dispatchId: string,
): Promise<void> {
  const [completed] = await db
    .update(processedCheckoutSessions)
    .set({
      status: "completed",
      dispatchId,
      processingStartedAt: null,
      completedAt: new Date(),
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "sending"),
      ),
    )
    .returning({
      checkoutSessionId: processedCheckoutSessions.checkoutSessionId,
    });

  if (!completed) {
    throw new Error("The paid report session could not be marked complete.");
  }
}

export async function reconcileReportSession(
  checkoutSessionId: string,
  outcome: "delivered" | "not_delivered",
): Promise<{ status: "completed" | "retryable"; dispatchId: string } | null> {
  const staleBefore = new Date(Date.now() - PROCESSING_LEASE_MS);
  const [updated] = await db
    .update(processedCheckoutSessions)
    .set({
      status: outcome === "delivered" ? "completed" : "retryable",
      processingStartedAt: null,
      completedAt: outcome === "delivered" ? new Date() : null,
    })
    .where(
      and(
        eq(processedCheckoutSessions.checkoutSessionId, checkoutSessionId),
        eq(processedCheckoutSessions.status, "sending"),
        lt(processedCheckoutSessions.processingStartedAt, staleBefore),
        sql`${processedCheckoutSessions.dispatchId} is not null`,
      ),
    )
    .returning({
      status: processedCheckoutSessions.status,
      dispatchId: processedCheckoutSessions.dispatchId,
    });

  if (!updated?.dispatchId) return null;
  return {
    status: updated.status as "completed" | "retryable",
    dispatchId: updated.dispatchId,
  };
}
