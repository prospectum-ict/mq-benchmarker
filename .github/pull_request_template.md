## Summary

<!-- Briefly describe WHAT changed and WHY. -->

## Related Issue or Discussion

<!-- Link the issue or discussion (e.g., Closes #12 or Discussion #5). -->

## Verification & Hardening Checklist

- [ ] `./mvnw clean verify` passes locally on **Java 25**.
- [ ] Unit and/or integration tests were added or updated for the changed behavior.
- [ ] **Hot-path discipline:** No unnecessary allocations, regex evaluation, or lock contention introduced inside producer/consumer measurement loops.
- [ ] **Zero-trust & container invariants:** Compatible with non-root execution (`65532:65532`), `--read-only` root filesystem, and `--cap-drop=ALL`; no credentials or secrets exposed in logs, errors, or exports.
- [ ] **Dependency hygiene:** No new third-party runtime dependencies added without prior discussion.
