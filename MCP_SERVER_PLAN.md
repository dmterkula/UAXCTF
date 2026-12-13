# UAXC MCP Server Plan

Goal: connect UAXC data to Claude on the phone through a remote MCP connector, so the coach can ask for
insights on athletes. Priority: logs the coach hasn't replied to, especially ones that are out of line
(too fast, too slow, pain or injury) **and** ones worth celebrating.

## Decisions (2026-12-12)

- **Separate service, not inside the Spring backend.** TypeScript MCP server, running as a second
  container on the same EC2 instance. It calls the backend over localhost. Not coupled to the Boot 3 upgrade.
- **Hosting:** Caddy on port 443 (Let's Encrypt) in front of the MCP server, on a dedicated domain
  (Let's Encrypt won't issue for `*.amazonaws.com`). The iOS app's port 80 path is unchanged.
- **Read-only in v1.** Replying from the phone comes in v2, after reading works well.
- **No journals.** They're excluded from every tool.
- **Identity is pinned.** The MCP server always acts as coach username `David`; tools don't accept a coach parameter.
- **Pace flags use % margins**, configurable through `TrainingLoadConfigService`.

## Phase 0: backend reply-queue flags

Extend `CoachReplyQueueItem` with `flags: List<String>` and `flagDetail` (e.g. "+7% faster than range").
Add an opt-in query param `includeFlagged=true` that also brings in logs with no athlete note when they
carry a flag. Default off, so the iOS app is unchanged.

### Attention flags
| Flag | Rule (default, configurable) |
|---|---|
| `PACE_FAST` (training run) | avg pace > 5% faster than `fastEndPace` |
| `PACE_SLOW` (training run) | avg pace > 10% slower than `slowEndPace` |
| `PACE_FAST` (workout) | avg rep diff / target rep time > 3% fast |
| `PACE_SLOW` (workout) | avg rep diff / target rep time > 4% slow |
| `EFFORT_HIGH` | same day-type ceilings as Readiness (RECOVERY > 5, others > 7) |
| `PAIN` / `INJURY` | same thresholds as Readiness (yellow > 3, red >= 5 or injury in painNotes) |

### Bright-spot flags
| Flag | Rule |
|---|---|
| `WORKOUT_NAILED` | avg within ±2% of target and spread <= 2% of target |
| `AHEAD_OF_TARGET` | workout > 3% fast, effort <= 8, even or negative splits (fitness outgrew target) |
| `FITNESS_SIGNAL` | easy run faster than runner's trailing 4-week avg for that day type at same or lower effort |
| `LONGEST_RUN` | season-long run |
| `PR` / `SB` / `GOAL_MET` | **moved to Phase 1:** `get_meet_logs` merges these from the existing PR/SB/goal endpoints rather than the queue computing them |

Bright spots are capped (top N per day) so they don't flood the list.

**Status (2026-12-12): built on branch `replyQueueFlags`, tested locally.** Sept 14–27 XC window:
43 → 60 items (17 silent logs surfaced), 10 attention / 9 bright spots. Response without
`includeFlags` is unchanged (iOS safe). With flags it takes ~7s vs ~1.4s, almost all of it
building workout plans (1.5–3.5s each, now in parallel). Fine for the MCP; don't turn it on in the
iOS app without caching plans. Workout flags only cover components with a per-split target
(intervals, tempos); progressions and time-based reps are skipped. Short reps (200s) trip
AHEAD_OF_TARGET easily; tune `workout_fast_pct` if that's noisy.

Interpretation rule (pace-calibration principle): a pace flag means "outside the target range," not
"the athlete was wrong." A runner who is repeatedly flagged in the same direction points to a
miscalibrated target, so cross-reference `xc/pace-calibration`.

Batch every lookup (`findBy...In`). Never build on `TrainingDashboardService` (see the 189-second lesson).

## Phase 1: MCP server tools (read-only)

| Tool | Backend |
|---|---|
| `get_logs_needing_reply` | `xc/coach/reply-queue?includeFlagged=true`; output split into "needs attention" and "worth celebrating" |
| `get_team_readiness` | `xc/readiness` (includes missing logs this week) |
| `get_coach_insights` | `xc/coach-insights` |
| `get_athlete_snapshot` | `training-dashboard/individual`, goals, PRs/SBs, coaching group |
| `get_pace_calibration` | `xc/pace-calibration` |
| `get_meet_logs` | `xc/meet/logsAtMeet`, `xc/goals/newlyMetAtMeet`, `xc/meetSummary` |
| `get_workout_results` | `/workouts/results` |
| `find_runner` / `list_roster` | `xc/runners`, `/api/v1/coaching-groups` |

Rules: return compact summaries, not raw entities. Tool descriptions carry the interpretation
guidance. Test locally from Claude Code against a local backend before deploying.

## Phase 2: deploy
Domain, Caddy, connector auth (OAuth), then add the custom connector in Claude settings.
Every server command needs explicit approval.

## Phase 3 (v2): write tools and morning brief
- `reply_to_log`: `/training-comment/create` with `referenceUuid = entityUuid` and `madeBy = "David"`.
  This must match the coach username exactly, or answered logs reappear in the queue.
  Track post-meet logs have no comment thread (`canReplyInline = false`): write `coach_notes`, or say "open in app."
- `dismiss_log`: `xc/coach/reply-queue/dismiss`.
- Weekday scheduled morning brief built on the same tools.

## Known risk, outside this plan
The backend has no authentication: endpoints trust a `coachUsername` param over plain HTTP. Add a token
check, probably together with the Spring Boot 3 upgrade.
