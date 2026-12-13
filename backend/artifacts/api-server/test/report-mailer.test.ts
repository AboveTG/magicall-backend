import assert from "node:assert/strict";
import test from "node:test";
import {
  buildParentReportEmailMessage,
  hasExactlyTwoSentences,
} from "../src/lib/report-mailer";

test("accepts only a two-sentence certificate proclamation", () => {
  assert.equal(
    hasExactlyTwoSentences("Mira shared her toys with a friend. She helped tidy up."),
    true,
  );
  assert.equal(hasExactlyTwoSentences("Mira shared her toys."), false);
  assert.equal(
    hasExactlyTwoSentences("Mira shared her toys. She helped tidy up. She was kind."),
    false,
  );
  assert.equal(hasExactlyTwoSentences("  "), false);
});

test("builds the parent email with escaped certificate content and the exact text attachment", () => {
  const proclamation =
    'Mira <script>alert("nice")</script> & friends shared. She said "thank you" & helped.';
  const wishlistReport =
    "WISHLIST\n- A red bicycle\n- A book about space\n\nBEHAVIOR BREAKDOWN\nMira described helping a friend and sharing toys.";
  const dispatchId = "NP-AB12CD34EF56AB78-2026";

  assert.equal(hasExactlyTwoSentences(proclamation), true);

  const message = buildParentReportEmailMessage(
    {
      parentEmail: "parent@example.com",
      childName: "Mira <North & Pole>\n",
      childAge: 8,
      proclamation,
      wishlistReport,
    },
    dispatchId,
    "reports@example.com",
  );

  assert.equal(message.to, "parent@example.com");
  assert.equal(message.subject, "Mira <North & Pole>'s Official North Pole Certificate");
  assert.equal(message.from, '"North Pole Dispatch" <reports@example.com>');
  assert.match(message.text, /Dispatch ID: NP-AB12CD34EF56AB78-2026/);
  assert.match(message.html, /Dispatch ID: NP-AB12CD34EF56AB78-2026/);
  assert.match(message.html, /Mira &lt;North &amp; Pole&gt;/);
  assert.doesNotMatch(message.html, /<North & Pole>/);
  assert.match(
    message.html,
    /Mira &lt;script&gt;alert\(&quot;nice&quot;\)&lt;\/script&gt; &amp; friends shared\. She said &quot;thank you&quot; &amp; helped\./,
  );
  assert.doesNotMatch(message.html, /<script>/);

  assert.deepEqual(message.attachments, [
    {
      filename: "SECRET_NORTH_POLE_WISHLIST.txt",
      content: wishlistReport,
      contentType: "text/plain; charset=utf-8",
    },
  ]);
});
