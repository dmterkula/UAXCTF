-- Tunable thresholds for reply-queue flags (GET xc/coach/reply-queue?includeFlags=true).
-- The code falls back to these same defaults when a row is missing, so this migration only makes
-- the values visible and editable: PUT /xc/training-load-config/{key}  { "value": <new_value> }
-- Effort ceilings and pain thresholds are shared with readiness (readiness.* keys), not repeated here.

USE uaxc;

INSERT IGNORE INTO training_load_config (config_key, team, value, description) VALUES
    ('reply_queue.run_fast_pct',                   NULL, 5.0,  'Training run flagged PACE_FAST when avg pace is more than this % faster than the fast end of the runner''s range'),
    ('reply_queue.run_slow_pct',                   NULL, 10.0, 'Training run flagged PACE_SLOW when avg pace is more than this % slower than the slow end of the runner''s range'),
    ('reply_queue.workout_fast_pct',               NULL, 3.0,  'Workout component flagged PACE_FAST (or AHEAD_OF_TARGET) when the avg rep is more than this % faster than target'),
    ('reply_queue.workout_slow_pct',               NULL, 4.0,  'Workout component flagged PACE_SLOW when the avg rep is more than this % slower than target (heat-adjusted target when available)'),
    ('reply_queue.workout_nailed_pct',             NULL, 2.0,  'WORKOUT_NAILED: avg rep within this % of target'),
    ('reply_queue.workout_nailed_spread_pct',      NULL, 2.0,  'WORKOUT_NAILED: fastest-to-slowest rep gap within this % of target'),
    ('reply_queue.ahead_of_target_max_effort',     NULL, 8.0,  'A fast workout counts as AHEAD_OF_TARGET (bright spot) rather than PACE_FAST only at or below this effort, with even or negative splits'),
    ('reply_queue.fitness_signal_pct',             NULL, 3.0,  'FITNESS_SIGNAL: run at least this % faster than the runner''s recent average for the same day type, at no more effort'),
    ('reply_queue.fitness_signal_min_samples',     NULL, 3.0,  'FITNESS_SIGNAL: minimum earlier runs of the same day type needed for a comparison'),
    ('reply_queue.fitness_signal_lookback_days',   NULL, 28.0, 'FITNESS_SIGNAL: how far back the recent average reaches'),
    ('reply_queue.longest_run_min_prior_runs',     NULL, 10.0, 'LONGEST_RUN: minimum earlier runs in the season before a longest run is called out'),
    ('reply_queue.bright_spot_daily_cap',          NULL, 5.0,  'Max bright-spot-only logs without an athlete note surfaced per day');
