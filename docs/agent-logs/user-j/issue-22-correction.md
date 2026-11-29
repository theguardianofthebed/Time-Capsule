# User J · Issue #22 correction

28 November 2026. This dated correction to the [ongoing log](agent-log.md) supersedes the initial Issue #22 entry where the two differ. User J confirmed ownership and accepted publication. Personal review and understanding have not been attested.

The preceding entry describes the first implementation. Its commit `bb6bb09` changed fragment progress display, lock wording, accessibility live regions, and detail clearing when the capsule ID changed. Recipient confirmation invalidation, independent list queries, publication journaling, and post-unlock asset handling already existed. The three original lock tests asserted calculations in the tests. The reported 406 passes belong to that earlier run.

The correction follows the actual screen and repository entry points. The [Issue #22 handoff](../../agent-tools/handoffs/issue-22-native-ui-recovery.md) records the tested revisions, regression results, remaining device checks, and User G’s pending review. Personal review, manual fixes, and understanding are for User J to record.

Published for independent review in [Draft PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51).

## 29 November 2026 · Ninth review

This correction supersedes the seventh- and eighth-review log claims that the Firebase adapter tests exercised the SDK branches. Inspection of `6eadc9e` and the independently rerun 463-test suite confirmed that those tests still accepted predetermined Firestore results or stopped at Auth input validation. The ambiguous unlock denial and successful retry were already covered.

In [Draft PR #51](https://github.com/theguardianofthebed/Time-Capsule/pull/51), the ninth revision removed the Firestore bypass and exercised SDK input, fragment transaction timing, logout cleanup and delivery, and location recovery through the production entry points. The [ninth-review handoff](../../agent-tools/handoffs/issue-22-native-ui-recovery.md#ninth-review--29-november-2026) identifies the tested implementation, temporary mutations, final results and outstanding human review.
