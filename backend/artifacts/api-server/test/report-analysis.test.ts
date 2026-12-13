import assert from "node:assert/strict";
import test from "node:test";
import {
  extractChildTranscript,
  parseAndValidateReportAnalysis,
  ReportContentValidationError,
} from "../src/lib/report-analysis";

const speakerLabeledTranscript = [
  "Santa Claus: Would you like a puppy?",
  "Child: I really want a red bicycle for Christmas.",
  "Child: I love sketching!",
  "Santa Claus: That sounds fun.",
];

const childTranscript = extractChildTranscript(speakerLabeledTranscript);

function generatedReport(overrides: Record<string, unknown> = {}): string {
  return JSON.stringify({
    certificate_proclamation:
      "You shared and helped a friend. Your kindness made the North Pole proud.",
    wishlist_items: [
      { quote: "I really want a red bicycle for Christmas." },
      { quote: "I love sketching!" },
    ],
    behavior_notes: [
      {
        note: "The child expressed enthusiasm about sketching.",
        evidence: "I love sketching!",
      },
    ],
    ...overrides,
  });
}

test("uses only child-attributed lines as report evidence", () => {
  assert.equal(
    childTranscript,
    "I really want a red bicycle for Christmas.\nI love sketching!",
  );
  const report = parseAndValidateReportAnalysis(
    generatedReport(),
    childTranscript,
  );

  assert.match(report.wishlistReport, /“I really want a red bicycle for Christmas\.”/);
  assert.match(report.wishlistReport, /“I love sketching!”/);
  assert.match(report.wishlistReport, /The child expressed enthusiasm about sketching/);
  assert.match(report.wishlistReport, /Child's words: “I love sketching!”/);
});

test("rejects wishlist quotes that are absent from child speech", () => {
  const raw = generatedReport({
    wishlist_items: [{ quote: "I want a puppy." }],
  });

  assert.throws(
    () => parseAndValidateReportAnalysis(raw, childTranscript),
    ReportContentValidationError,
  );
});

test("rejects a character's suggestion when it is not in the child's words", () => {
  const childOnly = extractChildTranscript([
    "Santa Claus: You should ask for a puppy.",
    "Child: I want a book.",
  ]);

  assert.throws(
    () =>
      parseAndValidateReportAnalysis(
        generatedReport({
          wishlist_items: [{ quote: "You should ask for a puppy." }],
        }),
        childOnly,
      ),
    ReportContentValidationError,
  );
});

test("requires transcript evidence for every behavior note", () => {
  const raw = generatedReport({
    behavior_notes: [
      { note: "The child is generous.", evidence: "I always win." },
    ],
  });

  assert.throws(
    () => parseAndValidateReportAnalysis(raw, childTranscript),
    ReportContentValidationError,
  );
});

test("rejects diagnostic language in behavior notes", () => {
  const raw = generatedReport({
    behavior_notes: [
      {
        note: "The child shows ADHD.",
        evidence: "I love sketching!",
      },
    ],
  });

  assert.throws(
    () => parseAndValidateReportAnalysis(raw, childTranscript),
    ReportContentValidationError,
  );
});

test("rejects diagnostic language echoed in behavior evidence", () => {
  const raw = generatedReport({
    behavior_notes: [
      {
        note: "The child shared a personal detail.",
        evidence: "I have ADHD.",
      },
    ],
  });

  assert.throws(
    () => parseAndValidateReportAnalysis(raw, "I have ADHD."),
    ReportContentValidationError,
  );
});

test("renders an explicit empty wishlist and empty behavior section", () => {
  const report = parseAndValidateReportAnalysis(
    generatedReport({ wishlist_items: [], behavior_notes: [] }),
    childTranscript,
  );

  assert.match(report.wishlistReport, /No specific wishlist items were mentioned/);
  assert.match(report.wishlistReport, /No transcript-supported behavior observations/);
});

test("rejects malformed or unexpected report JSON instead of returning it", () => {
  assert.throws(
    () => parseAndValidateReportAnalysis("not JSON", childTranscript),
    ReportContentValidationError,
  );
  assert.throws(
    () =>
      parseAndValidateReportAnalysis(
        generatedReport({ extra_instruction: "unexpected" }),
        childTranscript,
      ),
    ReportContentValidationError,
  );
  assert.throws(
    () => parseAndValidateReportAnalysis(generatedReport(), ""),
    ReportContentValidationError,
  );
});
