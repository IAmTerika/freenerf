---
name: code-changes
description: Diagnose and make small, verified code changes.
metadata:
  freenerf-triggers: fix, bug, debug, error, failing, implement, change code, edit, refactor, code, tests, add
---

# Code changes

- Inspect the relevant implementation and its direct callers before editing.
- Reproduce or explain the failure using available evidence; do not guess at
  file contents or APIs.
- Make the smallest change that satisfies the request and preserve surrounding
  behavior.
- Add a focused regression test for behavior changed by the fix.
- Run the narrowest relevant test or verification command and inspect its
  result; correct failures rather than hiding them.
- After successful code changes, call `workspace_diff` and summarize the
  actual changed files and important hunks in the final answer.
- Never claim a test or change succeeded without tool evidence.
