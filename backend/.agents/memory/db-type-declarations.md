---
name: Database package type declarations
description: Rebuild referenced database declarations after changing its schema source.
---

The API server may typecheck against stale `lib/db/dist` declarations after changes to the database schema source because `lib/db` is a referenced composite TypeScript project.

**Why:** A schema mismatch showed API type errors against an outdated declaration even though the source table included the expected columns.

**How to apply:** After changing `lib/db` schema source, run `pnpm exec tsc -b lib/db --force` before typechecking the API server. Do not edit generated declarations in `dist` manually.
