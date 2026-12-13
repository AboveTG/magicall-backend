export type ValidatedReportAnalysis = {
  certificateProclamation: string;
  wishlistReport: string;
};

type BehaviorNote = {
  note: string;
  evidence: string;
};

const MAX_WISHLIST_ITEMS = 50;
const MAX_BEHAVIOR_NOTES = 20;
const MAX_QUOTE_LENGTH = 1_000;
const MAX_NOTE_LENGTH = 500;
const DIAGNOSTIC_LANGUAGE =
  /\b(?:diagnos\w*|adhd|add|autis\w*|asd|ocd|ptsd|bipolar|schizophren\w*|neurodiverg\w*|depress\w*|anxiety|anxious|panic attack|eating disorder|personality disorder|special needs|disorder|syndrome|psychosis|psychotic|clinical)\b/i;
const CONTROL_CHARACTERS = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/;

export class ReportContentValidationError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "ReportContentValidationError";
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function normalizeForEvidenceMatch(value: string): string {
  return (
    value
      .normalize("NFKC")
      .toLocaleLowerCase()
      .match(/[\p{L}\p{N}]+/gu)
      ?.join(" ") ?? ""
  );
}

function isSupportedQuote(source: string, quote: string): boolean {
  const normalizedQuote = normalizeForEvidenceMatch(quote);
  return normalizedQuote.length > 0 &&
    normalizeForEvidenceMatch(source).includes(normalizedQuote);
}

/**
 * Extract only lines explicitly attributed to the child/user. This keeps the
 * model from citing a character's suggestion as if the child had asked for it.
 */
export function extractChildTranscript(transcripts: readonly string[]): string {
  const childLines: string[] = [];
  let currentSpeakerIsChild = false;

  for (const entry of transcripts) {
    for (const line of entry.split(/\r?\n/)) {
      const speakerMatch = line.match(
        /^\s*([A-Za-z][A-Za-z0-9 _-]{0,30})\s*:\s*(.*)$/,
      );
      if (speakerMatch) {
        currentSpeakerIsChild = /^(?:child|kid|user)$/i.test(
          speakerMatch[1].trim(),
        );
        if (currentSpeakerIsChild && speakerMatch[2].trim()) {
          childLines.push(speakerMatch[2].trim());
        }
      } else if (currentSpeakerIsChild && line.trim()) {
        childLines.push(line.trim());
      }
    }
  }

  return childLines.join("\n").trim();
}

function parseJsonObject(raw: string): Record<string, unknown> {
  const start = raw.indexOf("{");
  const end = raw.lastIndexOf("}");
  if (start < 0 || end < start) {
    throw new ReportContentValidationError(
      "The generated report did not contain a JSON object.",
    );
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(raw.slice(start, end + 1));
  } catch {
    throw new ReportContentValidationError(
      "The generated report JSON was malformed.",
    );
  }

  if (!isRecord(parsed)) {
    throw new ReportContentValidationError(
      "The generated report JSON was not an object.",
    );
  }

  const expectedKeys = [
    "behavior_notes",
    "certificate_proclamation",
    "wishlist_items",
  ].sort();
  const actualKeys = Object.keys(parsed).sort();
  if (
    actualKeys.length !== expectedKeys.length ||
    actualKeys.some((key, index) => key !== expectedKeys[index])
  ) {
    throw new ReportContentValidationError(
      "The generated report did not match the required content schema.",
    );
  }

  return parsed;
}

function readExactQuote(
  value: unknown,
  childTranscript: string,
  field: string,
): string {
  if (typeof value !== "string") {
    throw new ReportContentValidationError(`${field} must be text.`);
  }

  const quote = value.trim();
  if (
    !quote ||
    quote.length > MAX_QUOTE_LENGTH ||
    CONTROL_CHARACTERS.test(quote) ||
    !isSupportedQuote(childTranscript, quote)
  ) {
    throw new ReportContentValidationError(
      `${field} must quote text from the child's transcript.`,
    );
  }

  return quote;
}

function readWishlistItems(
  value: unknown,
  childTranscript: string,
): string[] {
  if (!Array.isArray(value) || value.length > MAX_WISHLIST_ITEMS) {
    throw new ReportContentValidationError(
      "wishlist_items must be an array within the allowed limit.",
    );
  }

  const uniqueQuotes = new Map<string, string>();
  for (const item of value) {
    if (!isRecord(item) || Object.keys(item).length !== 1 || !("quote" in item)) {
      throw new ReportContentValidationError(
        "Each wishlist item must contain one exact quote.",
      );
    }
    const quote = readExactQuote(item.quote, childTranscript, "Wishlist quote");
    uniqueQuotes.set(normalizeForEvidenceMatch(quote), quote);
  }

  return [...uniqueQuotes.values()];
}

function readBehaviorNotes(
  value: unknown,
  childTranscript: string,
): BehaviorNote[] {
  if (!Array.isArray(value) || value.length > MAX_BEHAVIOR_NOTES) {
    throw new ReportContentValidationError(
      "behavior_notes must be an array within the allowed limit.",
    );
  }

  return value.map((entry) => {
    if (
      !isRecord(entry) ||
      Object.keys(entry).length !== 2 ||
      !("note" in entry) ||
      !("evidence" in entry)
    ) {
      throw new ReportContentValidationError(
        "Each behavior note must include a note and transcript evidence.",
      );
    }

    if (typeof entry.note !== "string") {
      throw new ReportContentValidationError(
        "Behavior notes must be text.",
      );
    }
    const note = entry.note.trim();
    if (
      note.length < 2 ||
      note.length > MAX_NOTE_LENGTH ||
      CONTROL_CHARACTERS.test(note) ||
      DIAGNOSTIC_LANGUAGE.test(note)
    ) {
      throw new ReportContentValidationError(
        "Behavior notes must be concise, non-diagnostic observations.",
      );
    }

    const evidence = readExactQuote(
      entry.evidence,
      childTranscript,
      "Behavior evidence",
    );
    if (DIAGNOSTIC_LANGUAGE.test(evidence)) {
      throw new ReportContentValidationError(
        "Behavior evidence must not introduce diagnostic labels.",
      );
    }
    return { note, evidence };
  });
}

export function parseAndValidateReportAnalysis(
  raw: string,
  childTranscript: string,
): ValidatedReportAnalysis {
  if (!childTranscript.trim()) {
    throw new ReportContentValidationError(
      "A child-attributed transcript is required to validate the report.",
    );
  }

  const parsed = parseJsonObject(raw);
  const proclamation =
    typeof parsed.certificate_proclamation === "string"
      ? parsed.certificate_proclamation.trim()
      : "";
  if (!proclamation || proclamation.length > 2_000) {
    throw new ReportContentValidationError(
      "The generated certificate proclamation was empty or too long.",
    );
  }

  const wishlistItems = readWishlistItems(
    parsed.wishlist_items,
    childTranscript,
  );
  const behaviorNotes = readBehaviorNotes(
    parsed.behavior_notes,
    childTranscript,
  );

  const wishlistLines = wishlistItems.length
    ? wishlistItems.map((quote) => `- “${quote}”`)
    : ["- No specific wishlist items were mentioned in the child's words."];
  const behaviorLines = behaviorNotes.length
    ? behaviorNotes.flatMap(({ note, evidence }) => [
        `- ${note}`,
        `  Child's words: “${evidence}”`,
      ])
    : ["- No transcript-supported behavior observations were identified."];

  return {
    certificateProclamation: proclamation,
    wishlistReport: [
      "WISHLIST ITEMS",
      ...wishlistLines,
      "",
      "BEHAVIOR NOTES",
      ...behaviorLines,
    ].join("\n"),
  };
}
