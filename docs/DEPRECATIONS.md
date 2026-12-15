# BetterReplay Deprecations

This document tracks features, formats, and compatibility behaviors that are planned for deprecation or removal.

The goal is to give server operators, developers, and maintainers one place to check what is being phased out, why, and what the replacement path is.

## How to Read This Document

Each entry should answer:

- what is being deprecated
- why it is being deprecated
- what replaces it
- when removal is expected
- whether migration is automatic, manual, or intentionally unsupported

## Active Deprecations

### Legacy JSON Replay Storage

BetterReplay 1.x continues to read legacy `.json` and `.json.gz` replay files and JSON replay payloads stored in MySQL. New recordings use binary `.br` archives. The last stable release to save replays as JSON was `1.4.0`; the last published alpha to do so was `1.4.0-alpha.25`.

BetterReplay **2.0** will remove legacy JSON replay decoding from both storage backends. Existing JSON recordings will no longer play in 2.0. The upgrade will leave existing recordings intact. This deprecation applies to legacy replay storage; `.br` archives will still use `manifest.json`.

No conversion tool is planned. If you still need to review a legacy JSON recording, use a compatible BetterReplay 1.x build.

Until 2.0, file storage continues to prefer the `.br` archive when both formats exist under the same replay name.

Removal checklist for the [2.0 version bump](REPOSITORY_WORKFLOW.md#4-open-a-pr-to-set-the-next-version-on-dev):

- Remove the legacy JSON replay reader and backend fallback paths.
- Verify that legacy JSON recordings are rejected with a clear compatibility error and that existing Zstd `.br` archives still load on both backends.
- Document the compatibility break in the 2.0 changelog and operator documentation.

### Legacy LZ4 Replay Decoding

BetterReplay 1.x continues to read LZ4-compressed timelines and chunks in `.br` archives stored on disk or in MySQL. New archives already use Zstd.

BetterReplay **2.0** will remove LZ4 decoding, including the frame-magic fallback for older timelines without compression metadata. Archives containing LZ4 payloads will no longer play in 2.0. The upgrade will leave existing recordings intact.

No conversion tool is planned. Most recordings are used for short-lived moderation review. If you still need to review an LZ4 recording, use a compatible BetterReplay 1.x build.

Removal checklist: [issue #99](https://github.com/JustinDevB/BetterReplay/issues/99). The [repository workflow](REPOSITORY_WORKFLOW.md#4-open-a-pr-to-set-the-next-version-on-dev) makes this part of the 2.0 version bump.

## Planned Future Entries

This file should also be used for future deprecations such as:

- legacy config keys
- deprecated commands or permissions
- deprecated API methods or events
- compatibility shims retained for old replay formats or internal data structures

## Notes on Benchmark Data

Benchmark notes do not need to exist up front.

They should only be added when there is real prototype or production-like measurement data worth preserving. Until then, benchmark work should be treated as optional supporting evidence rather than required documentation.
