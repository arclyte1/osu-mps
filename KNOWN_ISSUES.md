# Known Issues

## Replays may become available after lazer scores are parsed

The API may initially return `false` for `has_replay` and `replay` and later change both fields to `true`. If the parser has already finished processing the room, the database will retain the earlier values.

This was observed for two scores by user `38263297` in room `5225640`:

- `8020563527`: both fields were `false` 4 minutes and 53 seconds after the play.
- `8020604009`: both fields were `false` 2 minutes and 38 seconds after the play.

When fetched again approximately 5 hours later, both fields were `true` for both scores. The exact time the replays became available and the reason for the delay are unknown. There is currently no separate recheck for these fields; they will be updated if the score is fetched again during normal parser operation.
