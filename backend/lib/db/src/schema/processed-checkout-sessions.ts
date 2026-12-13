import { pgTable, text, timestamp, varchar } from "drizzle-orm/pg-core";

export const processedCheckoutSessions = pgTable(
  "processed_checkout_sessions",
  {
    checkoutSessionId: text("checkout_session_id").primaryKey(),
    status: varchar("status", { length: 20 }).notNull(),
    dispatchId: text("dispatch_id"),
    processingStartedAt: timestamp("processing_started_at", {
      withTimezone: true,
    }),
    createdAt: timestamp("created_at", { withTimezone: true })
      .defaultNow()
      .notNull(),
    completedAt: timestamp("completed_at", { withTimezone: true }),
  },
);

export type ProcessedCheckoutSession =
  typeof processedCheckoutSessions.$inferSelect;
