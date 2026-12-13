package com.terkula.uaxctf.statistics.service

import com.terkula.uaxctf.statistics.response.ReplyQueueFlag
import com.terkula.uaxctf.statistics.response.ReplyQueueFlagCode
import com.terkula.uaxctf.statistics.response.ReplyQueueFlagKind
import com.terkula.uaxctf.statistics.response.ReplyQueueType
import com.terkula.uaxctf.training.model.RunnersTrainingRun
import com.terkula.uaxctf.training.model.TrainingRun
import com.terkula.uaxctf.training.repository.RunnersTrainingRunRepository
import com.terkula.uaxctf.training.repository.TrainingRunRepository
import com.terkula.uaxctf.training.response.TrainingRunPaceRange
import com.terkula.uaxctf.training.response.WorkoutPlanResponseV2
import com.terkula.uaxctf.training.service.TrainingBasePerformanceService
import com.terkula.uaxctf.training.service.WorkoutService
import com.terkula.uaxctf.util.getYearString
import org.springframework.stereotype.Service
import java.sql.Date
import java.time.LocalDate
import java.time.Month
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Defaults for every threshold below. Each can be overridden per team through
 * training_load_config (see db-migrations/add_reply_queue_flag_config.sql), so these only apply
 * when that row is missing.
 */
private object FlagDefaults {
    const val RUN_FAST_PCT = 5.0
    const val RUN_SLOW_PCT = 10.0
    const val WORKOUT_FAST_PCT = 3.0
    const val WORKOUT_SLOW_PCT = 4.0
    const val NAILED_PCT = 2.0
    const val NAILED_SPREAD_PCT = 2.0
    const val AHEAD_MAX_EFFORT = 8.0
    const val FITNESS_PCT = 3.0
    const val FITNESS_MIN_SAMPLES = 3.0
    const val FITNESS_LOOKBACK_DAYS = 28.0
    const val LONGEST_RUN_MIN_PRIOR = 10.0
    const val BRIGHT_SPOT_DAILY_CAP = 5.0
    // Shared with readiness so both features flag the same things.
    const val RECOVERY_CEILING = 5.0
    const val DEFAULT_CEILING = 7.0
    const val PAIN_YELLOW = 3.0
    const val PAIN_RED = 5.0
}

/**
 * A workout average this far from target almost always means the splits and the target are in
 * different units (one total time logged against a per-mile target, say), not a real result.
 */
private const val INCOMPARABLE_PCT = 25.0

/** Runs shorter than this give a pace too noisy to judge. */
private const val MIN_RUN_MILES = 1.0

/** GPS noise between two runs of "the same" distance, so a re-run of the long run isn't a new longest. */
private const val LONGEST_RUN_TOLERANCE_MILES = 0.1

data class FlagConfig(
    val runFastPct: Double,
    val runSlowPct: Double,
    val workoutFastPct: Double,
    val workoutSlowPct: Double,
    val nailedPct: Double,
    val nailedSpreadPct: Double,
    val aheadMaxEffort: Double,
    val fitnessPct: Double,
    val fitnessMinSamples: Int,
    val fitnessLookbackDays: Long,
    val longestRunMinPrior: Int,
    val brightSpotDailyCap: Int,
    val recoveryCeiling: Double,
    val defaultCeiling: Double,
    val painYellow: Double,
    val painRed: Double
)

/** What the flagger needs to know about one log. */
data class FlagInput(
    val entityUuid: String,
    val type: String,
    val runnerId: Int,
    val date: Date,
    val effortLevel: Double?,
    val painLevel: Double?,
    val painNotes: String?,
    val trainingRun: TrainingRun? = null,
    val runAvgPace: String? = null,
    val runDistance: Double? = null,
    val workoutUuid: String? = null
)

/**
 * Tags reply-queue logs with what makes them worth a look: ATTENTION flags (off pace, effort too
 * high for the day, pain) and BRIGHT_SPOT flags (a nailed workout, a fitness jump, a longest run).
 *
 * A pace flag means "outside the target range", never "the athlete did it wrong". Early in the
 * season it usually means the target itself is miscalibrated; the pace calibration tool is the
 * place to judge that, by looking for the same runner being off in the same direction repeatedly.
 */
@Service
class ReplyQueueFlagService(
    val configService: TrainingLoadConfigService,
    val trainingBasePerformanceService: TrainingBasePerformanceService,
    val workoutService: WorkoutService,
    val trainingRunRepository: TrainingRunRepository,
    val runnersTrainingRunRepository: RunnersTrainingRunRepository
) {

    fun loadConfig(team: String?) = FlagConfig(
        runFastPct = configService.get("reply_queue.run_fast_pct", team, FlagDefaults.RUN_FAST_PCT),
        runSlowPct = configService.get("reply_queue.run_slow_pct", team, FlagDefaults.RUN_SLOW_PCT),
        workoutFastPct = configService.get("reply_queue.workout_fast_pct", team, FlagDefaults.WORKOUT_FAST_PCT),
        workoutSlowPct = configService.get("reply_queue.workout_slow_pct", team, FlagDefaults.WORKOUT_SLOW_PCT),
        nailedPct = configService.get("reply_queue.workout_nailed_pct", team, FlagDefaults.NAILED_PCT),
        nailedSpreadPct = configService.get("reply_queue.workout_nailed_spread_pct", team, FlagDefaults.NAILED_SPREAD_PCT),
        aheadMaxEffort = configService.get("reply_queue.ahead_of_target_max_effort", team, FlagDefaults.AHEAD_MAX_EFFORT),
        fitnessPct = configService.get("reply_queue.fitness_signal_pct", team, FlagDefaults.FITNESS_PCT),
        fitnessMinSamples = configService.get("reply_queue.fitness_signal_min_samples", team, FlagDefaults.FITNESS_MIN_SAMPLES).toInt(),
        fitnessLookbackDays = configService.get("reply_queue.fitness_signal_lookback_days", team, FlagDefaults.FITNESS_LOOKBACK_DAYS).toLong(),
        longestRunMinPrior = configService.get("reply_queue.longest_run_min_prior_runs", team, FlagDefaults.LONGEST_RUN_MIN_PRIOR).toInt(),
        brightSpotDailyCap = configService.get("reply_queue.bright_spot_daily_cap", team, FlagDefaults.BRIGHT_SPOT_DAILY_CAP).toInt(),
        recoveryCeiling = configService.get("readiness.recovery_effort_ceiling", team, FlagDefaults.RECOVERY_CEILING),
        defaultCeiling = configService.get("readiness.default_effort_ceiling", team, FlagDefaults.DEFAULT_CEILING),
        painYellow = configService.get("readiness.pain_yellow_threshold", team, FlagDefaults.PAIN_YELLOW),
        painRed = configService.get("readiness.pain_red_threshold", team, FlagDefaults.PAIN_RED)
    )

    /** Flags keyed by entityUuid. Logs with nothing notable are absent from the map. */
    fun computeFlags(inputs: List<FlagInput>, season: String, cfg: FlagConfig): Map<String, List<ReplyQueueFlag>> {
        if (inputs.isEmpty()) return emptyMap()

        val flags = mutableMapOf<String, MutableList<ReplyQueueFlag>>()
        fun add(uuid: String, flag: ReplyQueueFlag) = flags.getOrPut(uuid) { mutableListOf() }.add(flag)

        inputs.forEach { input -> painFlag(input, cfg)?.let { add(input.entityUuid, it) } }

        val runInputs = inputs.filter { it.type == ReplyQueueType.TRAINING_RUN && it.trainingRun != null }
        if (runInputs.isNotEmpty()) {
            trainingRunFlags(runInputs, season, cfg).forEach { (uuid, list) -> list.forEach { add(uuid, it) } }
        }

        val workoutInputs = inputs.filter { it.type == ReplyQueueType.WORKOUT && it.workoutUuid != null }
        if (workoutInputs.isNotEmpty()) {
            workoutFlags(workoutInputs, cfg).forEach { (uuid, list) -> list.forEach { add(uuid, it) } }
        }

        return flags
    }

    // ---------------------------------------------------------------- pain

    private fun painFlag(input: FlagInput, cfg: FlagConfig): ReplyQueueFlag? {
        val level = input.painLevel
        val notes = input.painNotes.meaningfulOrNull()
        val levelText = level?.let { "Pain ${it.clean()}/10" }
        val detail = listOfNotNull(levelText, notes?.let { "\"$it\"" }).joinToString(": ")

        return when {
            level != null && level >= cfg.painRed ->
                ReplyQueueFlag(ReplyQueueFlagCode.INJURY, ReplyQueueFlagKind.ATTENTION, detail, level)
            (level != null && level > cfg.painYellow) || notes != null ->
                ReplyQueueFlag(ReplyQueueFlagCode.PAIN, ReplyQueueFlagKind.ATTENTION, detail, level)
            else -> null
        }
    }

    // ---------------------------------------------------------------- training runs

    private data class RangeKey(val label: String, val season: String, val year: String, val date: Date)

    /** A runner's earlier run, for the fitness and longest-run comparisons. */
    private data class PastRun(val date: LocalDate, val label: String?, val paceSeconds: Double?, val distance: Double, val effort: Double?)

    private fun trainingRunFlags(inputs: List<FlagInput>, season: String, cfg: FlagConfig): Map<String, List<ReplyQueueFlag>> {
        val result = mutableMapOf<String, MutableList<ReplyQueueFlag>>()
        val history = loadRunHistory(inputs, season, cfg)
        val rangeCache = mutableMapOf<RangeKey, Map<Int, TrainingRunPaceRange?>>()

        inputs.forEach { input ->
            val run = input.trainingRun!!
            val flags = mutableListOf<ReplyQueueFlag>()
            val label = run.effortLabel?.uppercase()
            val pace = input.runAvgPace.toSeconds()
            val distance = input.runDistance ?: 0.0

            // Effort vs the day's ceiling, the same rule readiness uses.
            val effort = input.effortLevel
            if (effort != null && label != null) {
                val ceiling = if (label == "RECOVERY") cfg.recoveryCeiling else cfg.defaultCeiling
                if (effort > ceiling) {
                    flags += ReplyQueueFlag(
                        ReplyQueueFlagCode.EFFORT_HIGH, ReplyQueueFlagKind.ATTENTION,
                        "Effort ${effort.clean()} on a $label day (ceiling ${ceiling.clean()})",
                        effort - ceiling
                    )
                }
            }

            // Pace vs the runner's assigned range, when the run uses training percentages.
            if (pace != null && distance >= MIN_RUN_MILES && run.useTrainingPercent == true && label != null) {
                val key = RangeKey(run.effortLabel!!, run.season, paceTableYear(run), run.date)
                val ranges = rangeCache.getOrPut(key) { loadRanges(key) }
                val range = ranges[input.runnerId]
                val fast = range?.fastEndPace.toSeconds()
                val slow = range?.slowEndPace.toSeconds()

                if (fast != null && slow != null) {
                    val rangeText = "${pace.toPace()}/mi vs range ${range!!.fastEndPace}–${range.slowEndPace}"
                    val fastPct = (fast - pace) / fast * 100
                    val slowPct = (pace - slow) / slow * 100
                    if (fastPct > cfg.runFastPct) {
                        flags += ReplyQueueFlag(
                            ReplyQueueFlagCode.PACE_FAST, ReplyQueueFlagKind.ATTENTION,
                            "$rangeText (${fastPct.pct()} faster than the fast end)", fastPct
                        )
                    } else if (slowPct > cfg.runSlowPct) {
                        flags += ReplyQueueFlag(
                            ReplyQueueFlagCode.PACE_SLOW, ReplyQueueFlagKind.ATTENTION,
                            "$rangeText (${slowPct.pct()} slower than the slow end)", slowPct
                        )
                    }
                }
            }

            val runnerHistory = history[input.runnerId].orEmpty()
            val runDate = run.date.toLocalDate()

            // Fitness: faster than their own recent runs of the same kind, at no more effort.
            // Skipped when the run already drew a warning, since "too fast on an easy day" and
            // "fitness jump" would be two readings of the same number.
            if (flags.isEmpty() && pace != null && label != null && distance >= MIN_RUN_MILES) {
                val prior = runnerHistory.filter {
                    it.label.equals(label, ignoreCase = true) && it.paceSeconds != null &&
                            it.date.isBefore(runDate) && !it.date.isBefore(runDate.minusDays(cfg.fitnessLookbackDays))
                }
                if (prior.size >= cfg.fitnessMinSamples) {
                    val priorPace = prior.mapNotNull { it.paceSeconds }.average()
                    val priorEffort = prior.mapNotNull { it.effort }.takeIf { it.isNotEmpty() }?.average()
                    val improvementPct = (priorPace - pace) / priorPace * 100
                    val effortOk = priorEffort == null || effort == null || effort <= priorEffort
                    if (improvementPct >= cfg.fitnessPct && effortOk) {
                        flags += ReplyQueueFlag(
                            ReplyQueueFlagCode.FITNESS_SIGNAL, ReplyQueueFlagKind.BRIGHT_SPOT,
                            "${pace.toPace()}/mi vs their recent $label average of ${priorPace.toPace()} " +
                                    "(${improvementPct.pct()} faster" +
                                    (if (priorEffort != null && effort != null) ", effort ${effort.clean()} vs ${priorEffort.clean()})" else ")"),
                            improvementPct
                        )
                    }
                }
            }

            // Longest run of the season so far.
            val earlier = runnerHistory.filter { it.date.isBefore(runDate) }
            if (earlier.size >= cfg.longestRunMinPrior) {
                val priorMax = earlier.maxOf { it.distance }
                if (distance > priorMax + LONGEST_RUN_TOLERANCE_MILES) {
                    flags += ReplyQueueFlag(
                        ReplyQueueFlagCode.LONGEST_RUN, ReplyQueueFlagKind.BRIGHT_SPOT,
                        "${distance.clean()} mi, longest of the season (previous ${priorMax.clean()} mi)",
                        distance - priorMax
                    )
                }
            }

            if (flags.isNotEmpty()) result.getOrPut(input.entityUuid) { mutableListOf() }.addAll(flags)
        }

        return result
    }

    /**
     * Which year's pace table a run reads from. Track seasons that start in November belong to
     * the next year. (TrainingRunsService.getRunnersPaceRangeForTrainingRun intends the same thing,
     * but its condition also moves December XC runs forward a year; XC rarely runs in December.)
     */
    private fun paceTableYear(run: TrainingRun): String {
        val year = run.date.getYearString()
        val month = run.date.toLocalDate().month
        return if (run.season == "track" && (month == Month.NOVEMBER || month == Month.DECEMBER)) {
            (year.toInt() + 1).toString()
        } else {
            year
        }
    }

    private fun loadRanges(key: RangeKey): Map<Int, TrainingRunPaceRange?> {
        return try {
            trainingBasePerformanceService
                .getAllRunnersBaseTrainingPaces(key.label, key.season, key.year, key.date)
                .associate { it.runner.id to it.trainingRunPaceRange }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * Every run each runner logged from the start of the season (or the fitness lookback, if that
     * reaches further back) through the newest log, read in two queries.
     */
    private fun loadRunHistory(inputs: List<FlagInput>, season: String, cfg: FlagConfig): Map<Int, List<PastRun>> {
        val dates = inputs.map { it.trainingRun!!.date.toLocalDate() }
        val newest = dates.max()
        val oldest = dates.min()
        val from = minOf(seasonStart(oldest, season), oldest.minusDays(cfg.fitnessLookbackDays))

        val runs = trainingRunRepository.findByDateBetweenAndSeason(Date.valueOf(from), Date.valueOf(newest), season)
        if (runs.isEmpty()) return emptyMap()
        val runsByUuid = runs.associateBy { it.uuid }

        return runs.map { it.uuid }
            .chunked(500)
            .flatMap { runnersTrainingRunRepository.findByTrainingRunUuidIn(it) }
            .mapNotNull { record: RunnersTrainingRun ->
                val run = runsByUuid[record.trainingRunUuid] ?: return@mapNotNull null
                record.runnerId to PastRun(
                    date = run.date.toLocalDate(),
                    label = run.effortLabel,
                    paceSeconds = if (record.distance >= MIN_RUN_MILES) record.avgPace.toSeconds() else null,
                    distance = record.distance,
                    effort = record.effortLevel
                )
            }
            .groupBy({ it.first }, { it.second })
    }

    /** XC training starts in summer; a track season starts in November of the year before. */
    private fun seasonStart(date: LocalDate, season: String): LocalDate {
        return if (season == "track") {
            val startYear = if (date.monthValue >= 11) date.year else date.year - 1
            LocalDate.of(startYear, 11, 1)
        } else {
            LocalDate.of(date.year, 5, 1)
        }
    }

    // ---------------------------------------------------------------- workouts

    /**
     * Uses the same per-runner plan the app shows (goal / SB / PR basis, heat adjustment,
     * assigned runners), so a flag always agrees with the target the athlete saw.
     *
     * Only components with a per-split target are compared (intervals and tempos). Progressions
     * carry several targets and time-based reps have no fixed distance, so neither is judged.
     */
    private fun workoutFlags(inputs: List<FlagInput>, cfg: FlagConfig): Map<String, List<ReplyQueueFlag>> {
        val result = mutableMapOf<String, MutableList<ReplyQueueFlag>>()
        val inputsByWorkout = inputs.groupBy { it.workoutUuid!! }
        val plans = loadPlansInParallel(inputsByWorkout.keys)

        inputsByWorkout.forEach { (workoutUuid, workoutInputs) ->
            val plan = plans[workoutUuid] ?: return@forEach
            val inputByRunner = workoutInputs.associateBy { it.runnerId }

            plan.componentsToRunnerWorkoutPlans.forEach { componentPlan ->
                val component = componentPlan.component
                val hasDuration = component.duration?.toSeconds()?.let { it > 0 } ?: false
                if (hasDuration) return@forEach

                componentPlan.runnerWorkoutPlans.forEach runnerLoop@{ runnerPlan ->
                    val input = inputByRunner[runnerPlan.runner.id] ?: return@runnerLoop
                    val element = runnerPlan.componentPlans.firstOrNull() ?: return@runnerLoop
                    val target = element.targetedPace.firstOrNull { it.type == "split" }?.pace.toSeconds() ?: return@runnerLoop
                    // On a hot day, judge "too slow" against the heat-adjusted target.
                    val slowTarget = element.heatAdjustedTargetedPace
                        ?.firstOrNull { it.type == "split" }?.pace.toSeconds() ?: target

                    val splits = element.splits?.splits.orEmpty()
                        .sortedBy { it.number }
                        .mapNotNull { it.time.toSeconds() }
                    if (splits.isEmpty()) return@runnerLoop

                    val avg = splits.average()
                    val fastPct = (target - avg) / target * 100
                    val slowPct = (avg - slowTarget) / slowTarget * 100
                    if (abs(fastPct) > INCOMPARABLE_PCT) return@runnerLoop

                    val spreadPct = if (splits.size >= 2) (splits.max() - splits.min()) / target * 100 else null
                    val evenOrNegative = if (splits.size >= 2) {
                        val half = splits.size / 2
                        splits.takeLast(half).average() <= splits.take(half).average() * 1.01
                    } else {
                        false
                    }

                    val what = "${component.description.ifBlank { component.type }}: avg ${avg.toPace()} vs target ${target.toPace()}"
                    val effort = input.effortLevel

                    val flag = when {
                        fastPct > cfg.workoutFastPct && effort != null && effort <= cfg.aheadMaxEffort && evenOrNegative ->
                            ReplyQueueFlag(
                                ReplyQueueFlagCode.AHEAD_OF_TARGET, ReplyQueueFlagKind.BRIGHT_SPOT,
                                "$what (${fastPct.pct()} fast at effort ${effort.clean()}, even splits; fitness may have outgrown the target)",
                                fastPct
                            )
                        fastPct > cfg.workoutFastPct ->
                            ReplyQueueFlag(
                                ReplyQueueFlagCode.PACE_FAST, ReplyQueueFlagKind.ATTENTION,
                                "$what (${fastPct.pct()} fast" + (effort?.let { ", effort ${it.clean()}" } ?: "") + ")",
                                fastPct
                            )
                        slowPct > cfg.workoutSlowPct ->
                            ReplyQueueFlag(
                                ReplyQueueFlagCode.PACE_SLOW, ReplyQueueFlagKind.ATTENTION,
                                "$what (${slowPct.pct()} slow" + (if (slowTarget != target) " vs heat-adjusted ${slowTarget.toPace()}" else "") + ")",
                                slowPct
                            )
                        abs(fastPct) <= cfg.nailedPct && spreadPct != null && spreadPct <= cfg.nailedSpreadPct ->
                            ReplyQueueFlag(
                                ReplyQueueFlagCode.WORKOUT_NAILED, ReplyQueueFlagKind.BRIGHT_SPOT,
                                "$what (within ${abs(fastPct).pct()}, reps within ${(splits.max() - splits.min()).toShortDuration()} of each other)",
                                cfg.nailedPct - abs(fastPct)
                            )
                        else -> null
                    }

                    if (flag != null) result.getOrPut(input.entityUuid) { mutableListOf() }.add(flag)
                }
            }
        }

        // A workout with several components can draw the same flag more than once: keep the strongest.
        return result.mapValues { (_, flags) ->
            flags.groupBy { it.code }.map { (_, same) -> same.maxBy { it.magnitude ?: 0.0 } }
        }
    }

    /**
     * Building one plan takes 1.5-3.5s (goal / SB lookups plus a splits query per runner), the
     * same cost the app pays to open a workout. Plans are independent and read-only, so a two-week
     * window's handful of workouts is built side by side instead of one after another. A plan that
     * fails is skipped rather than failing the whole queue.
     */
    private fun loadPlansInParallel(workoutUuids: Collection<String>): Map<String, WorkoutPlanResponseV2> {
        if (workoutUuids.isEmpty()) return emptyMap()
        val pool = Executors.newFixedThreadPool(minOf(workoutUuids.size, PLAN_THREADS))
        try {
            val futures = workoutUuids.associateWith { uuid ->
                pool.submit(Callable { workoutService.getWorkoutPlanV2(uuid) })
            }
            return futures.mapNotNull { (uuid, future) ->
                try {
                    uuid to future.get(PLAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    null
                }
            }.toMap()
        } finally {
            pool.shutdownNow()
        }
    }
}

private const val PLAN_THREADS = 4
private const val PLAN_TIMEOUT_SECONDS = 30L

// ---------------------------------------------------------------- formatting helpers

/** Parses m:ss or h:mm:ss. Null for blank, malformed or zero values. */
internal fun String?.toSeconds(): Double? {
    if (this.isNullOrBlank()) return null
    val parts = this.trim().split(":").map { it.toDoubleOrNull() ?: return null }
    val seconds = when (parts.size) {
        1 -> parts[0]
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> return null
    }
    return if (seconds > 0) seconds else null
}

private fun Double.toPace(): String {
    val total = Math.round(this).toInt()
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

/** One decimal under 10% ("2.4%"), whole numbers above ("14%"). */
private fun Double.pct(): String = if (abs(this) < 10) "%.1f%%".format(this) else "${Math.round(this)}%"

/** Seconds for small gaps ("3s", "0.8s"), m:ss beyond a minute. */
private fun Double.toShortDuration(): String = if (this < 60) "${this.clean()}s" else this.toPace()

private fun Double.clean(): String = if (this % 1.0 == 0.0) this.toInt().toString() else "%.1f".format(this)
