# Repository Agent Instructions

The canonical engineering rules are in `CLAUDE.md`; read and follow that file before changing code. `CONTEXT.md` defines the project domain language, and `README.md` plus `README.zh-CN.md` describe build, test, release, and verification entry points.

Reusable task prompts are in:

- `docs/AI_DEVELOPMENT_PROMPT.md`
- `docs/AI_DEVELOPMENT_PROMPT.zh-CN.md`

Do not replace the canonical rules with a summary. Every production-code or behavior change requires strict Red-Green-Refactor, relevant automated verification, truthful reporting of failures and skipped checks, and synchronized English/Chinese documentation. Contract and device-safety changes require review of the authoritative files under `contract/` and both gateway implementations where applicable.

Never commit, push, tag, publish, sign, install to physical hardware, or contact a real grinder without separate explicit authorization.
