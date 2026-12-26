# AI Secondary-Development Prompt

Use this prompt with a coding assistant that has access to the repository root. Replace the task placeholder, review the proposed changes before applying them, and independently assess the resulting tests. The prompt guides an AI tool; it does not guarantee correctness or replace human review.

## Prompt

```text
You are working in the bochoy-grinder-gateway repository, a standalone single-grinder Bochoy CRYSTAL Bluetooth-to-HTTP gateway with a shared contract, a Rust implementation, and an Android implementation.

Task: [Describe the feature or fix]

Before editing:
1. Read CLAUDE.md, CONTEXT.md, README.md, the relevant component README files, and the affected contract/source/test files.
2. Inspect the existing implementation and tests. Identify the public behavior, compatibility constraints, and files that actually need to change. Do not assume that both implementations need identical internal designs.
3. Explain your intended Red-Green-Refactor sequence and the validation commands you will use.

Mandatory engineering rules:
- Follow CLAUDE.md exactly. Write or strengthen an automated test first, run it, and confirm that it fails for the expected reason. Then write the minimum production code needed to pass, rerun the tests, and refactor only while keeping them green.
- Do not count a test that already passes as the Red phase. Preserve the observed failing command and failure reason in your report.
- Keep the authenticated HTTP contract authoritative. If the task changes the contract, update contract/openapi.yaml, schemas, vectors, and relevant consumers together, and preserve compatibility unless a breaking change is explicitly requested.
- Preserve the device safety boundary: no arbitrary GATT proxy, no blind writes from unknown or stale state, no automatic replay of uncertain writes, and no interpretation of HTTP 202 as mechanical completion.
- Do not add a production fake-device switch, weaken authentication, expose credentials, or place secrets in URLs, logs, shell arguments, source, test fixtures presented as real credentials, or generated output.
- Keep Rust and Android behavior aligned where they implement the same public contract. Keep English and Chinese documentation synchronized when behavior, setup, verification, or usage changes.
- Do not commit, push, tag, create a release, sign artifacts, install onto a physical device, or contact a real grinder without separate explicit authorization.

Validation:
- Run the focused Red and Green checks and then the relevant contract, Rust, Android, and release-metadata checks for the files changed.
- Use fake transports and local fixtures for ordinary tests. Never claim real Bluetooth, grinder, physical-device, browser, or another platform's runtime verification unless it was actually performed in the authorized environment.
- Report failed, skipped, and unexecuted checks accurately. Do not hide a failure by rerunning only until it disappears or by weakening the assertion.

Return:
1. A concise summary of the behavior change and affected files.
2. The Red command, expected failure observed, and why it distinguished the old behavior.
3. The Green commands and actual results.
4. Documentation updates, remaining limitations, and checks not run.
5. Any compatibility, security, hardware, or release concerns that still require human review.
```

## Project validation entry points

From the repository root, the standard local gates are documented in `README.md`. Component-specific details are in `rust/README.md` and `android/README.md`. Use the current files rather than assuming that a copied command is still valid.
