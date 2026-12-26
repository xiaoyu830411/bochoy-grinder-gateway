# Project Rules

## Test-Driven Development

All production code and behavior changes must follow strict test-driven development and the Red-Green-Refactor cycle:

1. **Red first**: Before writing or changing production code, write an automated test that specifies the required behavior. Run it and confirm that it fails for the expected reason. Do not write the implementation before observing this failure.
2. **Green minimally**: Write only the minimum production code needed to make the failing test pass. Run the relevant tests and confirm that they pass.
3. **Refactor safely**: Improve the design only after Green, without changing behavior, and rerun the tests to confirm that they remain green.

This applies to new features, bug fixes, and changes to existing behavior. A test that passes before the corresponding production-code change does not satisfy the Red requirement; strengthen or replace it so that it actually distinguishes the new behavior.

## Self-contained and Self-explanatory Planning and Documentation

Every plan, proposal, and document must be understandable and usable without access to the originating conversation or verbal clarification:

1. **Informationally self-contained**: Include the necessary context, goals and non-goals, constraints, decisions and their rationale, dependencies, assumptions, implementation or execution steps, verification criteria, risks, and unresolved questions when relevant. References may provide supporting detail, but cannot replace the information needed to understand the document.
2. **Self-explanatory expression**: Define project-specific terms and acronyms, identify actors and artifacts explicitly, avoid ambiguous references and unexplained shorthand, and make relationships, ordering, inputs, outputs, and expected outcomes clear. Use concrete examples or scenarios when they remove ambiguity.

A reader unfamiliar with the discussion must be able to understand what is proposed, why it was chosen, and how to execute or evaluate it from the document alone.
