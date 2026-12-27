package dev.stefan.heckler.engine

import kotlin.math.abs
import kotlin.random.Random

enum class StepKind { BASELINE, SCREEN, STAIR, SOAK, RECOVERY, SHAM, COMBO, RAMP_DOWN }

data class AutoStep(
    val kind: StepKind,
    val stressor: String? = null,
    val levelIdx: Int = -1,
    val level: Float = 0f,
    val targets: Map<String, Float> = emptyMap(),
    val rampSec: Float = 4f,
    val holdSec: Float = 15f,
    val trialNo: Int = 1,
    val title: String = "",
    val combo: List<String> = emptyList(),
    val comboLevels: List<Float> = emptyList(),
    val comboLabel: String = "",
    val isSham: Boolean = false,
    val comboIndex: Int = 0,
    val comboMaxFallback: Boolean = false
)

class StairState(
    val id: String,
    val n: Int
) {
    var idx: Int = 0
    val trials = IntArray(n)
    val hits = IntArray(n)
    var confirmedIdx: Int? = null
    var borderlineIdx: Int? = null
    var reversals: Int = 0
    var lastDir: Int = 0 // +1 = last movement was a step up, -1 = down/recovery after a cutout
    var done: Boolean = false
    var screenDone: Boolean = false
    var trialCounter: Int = 0
    var shamAt: Int = -1
    var shamDone: Boolean = false
    var shamTaps: Int = 0
    var screenTaps: Int = 0
    var maxTested: Float? = null
    var needsSoak: Boolean = false
    var soakDone: Boolean = false
    val log = ArrayList<TrialLog>()
}

class ComboPlan(
    val stressors: List<String>,
    val levels: List<Float>,
    val index: Int,
    val maxFallback: Boolean = false
) {
    val isTriple: Boolean get() = stressors.size >= 3
    val label: String get() = (if (isTriple) "triple: " else "combo: ") + stressors.joinToString(" + ")
    val title: String
        get() = (if (isTriple) "triple " else "combo ") +
            stressors.indices.joinToString(" + ") { "${Stressors.display(stressors[it])} ${cleanNumber(levels[it])}%" }
}

sealed class TickResult {
    object None : TickResult()
    data class NewStep(val step: AutoStep) : TickResult()
    object Done : TickResult()
}

data class StepInfo(
    val kind: StepKind,
    val title: String,
    val stepElapsedSec: Float,
    val stepTotalSec: Float,
    val progress: Float,
    val rampSec: Float,
    val holdSec: Float,
    val dwellElapsedSec: Float
)

/**
 * Deterministic adaptive auto protocol controller.
 *
 *   baseline -> screening (one stressor at a time) -> staircase per stressor (up/down with
 *   recovery holds, repeats until 2..3 trials decide, sham/control steps, seeded order) ->
 *   combinations (adjacent pairs near thresholds, triples for pairs that produced a cutout) ->
 *   ramp-down -> done.
 *
 * A cutout is only ever attributed through phase isolation + the active stressor/level at event
 * time + repetition. Sham taps are false positives and never attributed.
 */
class AutoController(val cfg: AutoConfig) {
    val levels: List<Float> = cfg.stairLevels.filter { it > 0f && it <= 100f }.sorted().ifEmpty { listOf(30f, 50f, 70f, 85f, 100f) }
    private val startIdxBase: Int = levels.indexOfFirst { it > cfg.screeningLevel }.let { if (it < 0) levels.lastIndex else it }.coerceAtLeast(1).coerceAtMost(levels.lastIndex)
    private val rng = Random(cfg.seed)
    private val budgetMs: Long = cfg.budgetMin * 60_000L + 500L

    val stressorIds: List<String> = cfg.enabledStressors.filter { Stressors.isValid(it) }.distinct()
    private val screenOrder: List<String> = stressorIds.shuffled(rng)
    private val stairOrder: List<String> = stressorIds.shuffled(rng)
    val states: LinkedHashMap<String, StairState> = LinkedHashMap()

    private enum class Stage { NOT_STARTED, BASELINE, SCREENING, STAIRCASE, COMBOS, RAMP_DOWN, DONE }

    private var stage = Stage.NOT_STARTED
    private var screenIdx = 0
    private var stairPos = -1
    private var activeStair: String? = null
    private val queue = ArrayDeque<AutoStep>()
    private val comboQueue = ArrayDeque<ComboPlan>()
    private var comboEligible: List<String> = emptyList()
    private var comboCounter = 0
    private val triplesAdded = HashSet<String>()

    private var startMs = 0L
    private var started = false
    private var current: AutoStep? = null
    private var currentStart = 0L
    private var currentEnd = 0L
    private var currentTapped = false

    var finished: Boolean = false
        private set
    var baselineTaps: Int = 0
        private set
    var lastAttribution: String = ""
    val combos = ArrayList<ComboResult>()
    var combosSkippedReason: String = ""
        private set

    init {
        for (id in stressorIds) {
            val st = StairState(id, levels.size)
            st.idx = startIdxBase
            if (cfg.shamEnabled) st.shamAt = 1 + rng.nextInt(2) // after the 1st or 2nd staircase trial
            states[id] = st
        }
    }

    fun currentStep(): AutoStep? = current

    fun start(now: Long) {
        if (!started) {
            started = true
            startMs = now
        }
    }

    // ---------------------------------------------------------------------------------------
    // Step construction
    // ---------------------------------------------------------------------------------------

    private fun baselineStep(): AutoStep = AutoStep(
        kind = StepKind.BASELINE,
        rampSec = 0f,
        holdSec = cfg.baselineSec.toFloat(),
        title = "baseline — listening without stress"
    )

    private fun screenStep(id: String): AutoStep = AutoStep(
        kind = StepKind.SCREEN,
        stressor = id,
        level = cfg.screeningLevel,
        targets = mapOf(id to cfg.screeningLevel),
        rampSec = cfg.rampSec,
        holdSec = cfg.dwellSec.toFloat(),
        title = "${Stressors.display(id)} screening at ${cleanNumber(cfg.screeningLevel)}%"
    )

    private fun stairStep(st: StairState, idx: Int = st.idx, trialNo: Int = st.trials[st.idx] + 1): AutoStep {
        val lvl = levels[idx]
        return AutoStep(
            kind = StepKind.STAIR,
            stressor = st.id,
            levelIdx = idx,
            level = lvl,
            targets = mapOf(st.id to lvl),
            rampSec = 4f,
            holdSec = cfg.stairHoldSec.toFloat().coerceAtLeast(5f),
            trialNo = trialNo,
            title = "${Stressors.display(st.id)} staircase at ${cleanNumber(lvl)}% — trial $trialNo of 3"
        )
    }

    /** Sustained hold at the top level after a clean pass there, so heat and load can really build up. */
    private fun soakStep(st: StairState): AutoStep {
        val lvl = levels.last()
        st.maxTested = maxOf(st.maxTested ?: 0f, lvl)
        return AutoStep(
            kind = StepKind.SOAK,
            stressor = st.id,
            levelIdx = levels.lastIndex,
            level = lvl,
            targets = mapOf(st.id to lvl),
            rampSec = 2f,
            holdSec = cfg.soakSec.toFloat().coerceAtLeast(5f),
            trialNo = st.trials[levels.lastIndex] + 1,
            title = "${Stressors.display(st.id)} soak at ${cleanNumber(lvl)}% — sustained max load for ${cfg.soakSec} s"
        )
    }

    private fun shamStep(st: StairState): AutoStep = AutoStep(
        kind = StepKind.SHAM,
        stressor = st.id,
        isSham = true,
        targets = emptyMap(),
        rampSec = 2f,
        holdSec = 12f,
        title = "control check — no stress applied"
    )

    private fun recoveryStep(st: StairState, idx: Int, title: String, holdSec: Float): AutoStep {
        val lvl = if (idx >= 0) levels[idx.coerceIn(0, levels.lastIndex)] else 0f
        return AutoStep(
            kind = StepKind.RECOVERY,
            stressor = st.id,
            levelIdx = idx,
            level = lvl,
            targets = if (lvl > 0f) mapOf(st.id to lvl) else emptyMap(),
            rampSec = 2f,
            holdSec = holdSec,
            title = if (lvl > 0f) "${Stressors.display(st.id)} $title at ${cleanNumber(lvl)}%" else "recovery hold at 0%"
        )
    }

    private fun recoveryZeroStep(title: String, holdSec: Float): AutoStep = AutoStep(
        kind = StepKind.RECOVERY,
        targets = emptyMap(),
        rampSec = 2f,
        holdSec = holdSec,
        title = title
    )

    private fun comboStep(plan: ComboPlan): AutoStep {
        comboCounter++
        val hold = if (plan.maxFallback && cfg.soakSec > 0) cfg.soakSec.toFloat().coerceAtLeast(10f) else 20f
        val prefix = if (plan.isTriple) "triple " else "combo "
        val lv = plan.stressors.indices.joinToString(" + ") { "${Stressors.display(plan.stressors[it])} ${cleanNumber(plan.levels[it])}%" }
        val title = prefix + lv + if (plan.maxFallback) " — sustained" else ""
        return AutoStep(
            kind = StepKind.COMBO,
            targets = plan.stressors.indices.associate { plan.stressors[it] to plan.levels[it] },
            rampSec = 5f,
            holdSec = hold,
            trialNo = comboCounter,
            title = title,
            combo = plan.stressors,
            comboLevels = plan.levels,
            comboLabel = plan.label,
            comboIndex = plan.index,
            comboMaxFallback = plan.maxFallback
        )
    }

    // ---------------------------------------------------------------------------------------
    // Main loop entry points
    // ---------------------------------------------------------------------------------------

    fun tick(now: Long): TickResult {
        if (!started) start(now)
        if (finished) return TickResult.None
        if (current == null) {
            savedSnap = null
            return afterFinish(now)
        }
        if (now >= currentEnd) {
            savedSnap = null
            finishCurrent(now, tapped = false)
            return afterFinish(now)
        }
        return TickResult.None
    }

    /** A cutout tap at monotonic time [now]. Returns a new step if the controller moves on. */
    fun onTap(now: Long): TickResult {
        if (!started || finished) return TickResult.None
        val cur = current ?: return TickResult.None
        // snapshot before EVERY tap (baseline/control/recovery/ramp-down taps too) so undo can
        // roll back the log entries, counters and any queued steps of the last reported cutout
        savedSnap = snapshot(now)
        when (cur.kind) {
            StepKind.BASELINE -> {
                baselineTaps++
                lastAttribution = "baseline (no stress active) — logged, not attributed"
                return TickResult.None
            }
            StepKind.SHAM -> {
                val st = cur.stressor?.let { states[it] }
                if (st != null) st.shamTaps++
                // the single log entry is written when the control step ends (hit = tapped)
                currentTapped = true
                lastAttribution = "control check (no stress applied) — false-positive tap, not attributed"
                return TickResult.None
            }
            StepKind.RECOVERY -> {
                currentTapped = true
                lastAttribution = if (cur.stressor != null && cur.level > 0f)
                    "${Stressors.display(cur.stressor)} recovery hold at ${cleanNumber(cur.level)}% — cutout during recovery, logged and not counted as a trial"
                else "recovery at 0% — tap logged"
                return TickResult.None
            }
            StepKind.RAMP_DOWN -> {
                lastAttribution = "ramp-down — tap logged, session is ending"
                return TickResult.None
            }
            else -> {
                finishCurrent(now, tapped = true)
                return afterFinish(now)
            }
        }
    }

    // --- undo ---------------------------------------------------------------------------

    private data class StateSnap(
        val idx: Int,
        val trials: IntArray,
        val hits: IntArray,
        val confirmedIdx: Int?,
        val borderlineIdx: Int?,
        val reversals: Int,
        val lastDir: Int,
        val done: Boolean,
        val screenDone: Boolean,
        val trialCounter: Int,
        val shamDone: Boolean,
        val shamTaps: Int,
        val screenTaps: Int,
        val maxTested: Float?,
        val needsSoak: Boolean,
        val soakDone: Boolean,
        val logSize: Int
    )

    private data class TapSnapshot(
        val savedAt: Long,
        val stage: Stage,
        val screenIdx: Int,
        val stairPos: Int,
        val activeStair: String?,
        val queue: List<AutoStep>,
        val comboQueue: List<ComboPlan>,
        val comboEligible: List<String>,
        val comboCounter: Int,
        val triples: Set<String>,
        val baselineTaps: Int,
        val lastAttribution: String,
        val combosSize: Int,
        val combosSkippedReason: String,
        val current: AutoStep?,
        val currentStart: Long,
        val currentEnd: Long,
        val currentTapped: Boolean,
        val finished: Boolean,
        val states: Map<String, StateSnap>
    )

    private var savedSnap: TapSnapshot? = null

    fun canUndo(): Boolean = savedSnap != null

    fun invalidateUndo() {
        savedSnap = null
    }

    private fun snapshot(now: Long): TapSnapshot = TapSnapshot(
        savedAt = now,
        stage = stage,
        screenIdx = screenIdx,
        stairPos = stairPos,
        activeStair = activeStair,
        queue = queue.toList(),
        comboQueue = comboQueue.toList(),
        comboEligible = comboEligible.toList(),
        comboCounter = comboCounter,
        triples = triplesAdded.toSet(),
        baselineTaps = baselineTaps,
        lastAttribution = lastAttribution,
        combosSize = combos.size,
        combosSkippedReason = combosSkippedReason,
        current = current,
        currentStart = currentStart,
        currentEnd = currentEnd,
        currentTapped = currentTapped,
        finished = finished,
        states = states.mapValues { (_, s) ->
            StateSnap(
                idx = s.idx, trials = s.trials.copyOf(), hits = s.hits.copyOf(), confirmedIdx = s.confirmedIdx,
                borderlineIdx = s.borderlineIdx, reversals = s.reversals, lastDir = s.lastDir, done = s.done,
                screenDone = s.screenDone, trialCounter = s.trialCounter, shamDone = s.shamDone, shamTaps = s.shamTaps,
                screenTaps = s.screenTaps, maxTested = s.maxTested, needsSoak = s.needsSoak, soakDone = s.soakDone, logSize = s.log.size
            )
        }
    )

    /** Reverts the controller to the state right before the last accepted cutout tap. */
    fun undoLastTap(now: Long): TickResult {
        val snap = savedSnap ?: return TickResult.None
        savedSnap = null
        stage = snap.stage
        screenIdx = snap.screenIdx
        stairPos = snap.stairPos
        activeStair = snap.activeStair
        queue.clear(); queue.addAll(snap.queue)
        comboQueue.clear(); comboQueue.addAll(snap.comboQueue)
        comboEligible = snap.comboEligible
        comboCounter = snap.comboCounter
        triplesAdded.clear(); triplesAdded.addAll(snap.triples)
        baselineTaps = snap.baselineTaps
        lastAttribution = snap.lastAttribution
        while (combos.size > snap.combosSize) combos.removeAt(combos.size - 1)
        combosSkippedReason = snap.combosSkippedReason
        snap.states.forEach { (id, ss) ->
            val s = states[id] ?: return@forEach
            s.idx = ss.idx
            ss.trials.copyInto(s.trials)
            ss.hits.copyInto(s.hits)
            s.confirmedIdx = ss.confirmedIdx
            s.borderlineIdx = ss.borderlineIdx
            s.reversals = ss.reversals
            s.lastDir = ss.lastDir
            s.done = ss.done
            s.screenDone = ss.screenDone
            s.trialCounter = ss.trialCounter
            s.shamDone = ss.shamDone
            s.shamTaps = ss.shamTaps
            s.screenTaps = ss.screenTaps
            s.maxTested = ss.maxTested
            s.needsSoak = ss.needsSoak
            s.soakDone = ss.soakDone
            while (s.log.size > ss.logSize) s.log.removeAt(s.log.size - 1)
        }
        finished = snap.finished
        current = snap.current
        currentTapped = snap.currentTapped
        // shift the restored step window by the time that has passed since the tap was
        // reported, so the step keeps the remaining hold it had instead of expiring early
        // (or immediately) and being counted as a short clean trial
        val shift = (now - snap.savedAt).coerceAtLeast(0L)
        currentStart = snap.currentStart + shift
        currentEnd = snap.currentEnd + shift
        lastAttribution = ""
        return if (snap.current != null && !finished) TickResult.NewStep(snap.current) else TickResult.None
    }

    /** STOP / safety limit: abort current step and queue, start ramp-down immediately. */
    fun abortToRampDown(now: Long, rampSec: Float = 1.5f): TickResult {
        if (!started) start(now)
        if (finished) return TickResult.Done
        if (stage == Stage.RAMP_DOWN && current != null) {
            // already ramping down; keep it but make sure it ends promptly
            return TickResult.NewStep(current!!)
        }
        val cur = current
        if (cur != null && (cur.kind == StepKind.SHAM || cur.kind == StepKind.RECOVERY)) {
            // close a pending control/recovery step exactly once before aborting it (D6)
            if (cur.kind == StepKind.SHAM) {
                states[cur.stressor]?.log?.add(TrialLog(0f, 0, "sham", currentTapped, sham = true))
            } else {
                cur.stressor?.let { id -> states[id]?.log?.add(TrialLog(cur.level, 0, "recovery", currentTapped)) }
            }
        }
        queue.clear()
        comboQueue.clear()
        savedSnap = null
        val s = beginRampDown(now, rampSec)
        return TickResult.NewStep(s)
    }

    // ---------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------

    private fun beginRampDown(now: Long, rampSec: Float): AutoStep {
        stage = Stage.RAMP_DOWN
        queue.clear()
        comboQueue.clear()
        val s = AutoStep(
            kind = StepKind.RAMP_DOWN,
            targets = emptyMap(),
            rampSec = rampSec,
            holdSec = 0.6f,
            title = "ramp-down — stopping stress"
        )
        current = s
        currentTapped = false
        currentStart = now
        currentEnd = now + ((s.rampSec + s.holdSec) * 1000f).toLong()
        return s
    }

    private fun beginStep(step: AutoStep, now: Long): AutoStep {
        val remainingMs = budgetMs - (now - startMs)
        if (step.kind != StepKind.RAMP_DOWN) {
            val neededMs = ((step.rampSec + 2f) * 1000f).toLong()
            if (remainingMs < neededMs) {
                return beginRampDown(now, 2f)
            }
            val maxHold = remainingMs / 1000f - step.rampSec - 0.4f
            val clamped = if (step.holdSec > maxHold) step.copy(holdSec = maxHold.coerceAtLeast(1f)) else step
            current = clamped
            currentTapped = false
            currentStart = now
            currentEnd = now + ((clamped.rampSec + clamped.holdSec) * 1000f).toLong()
            return clamped
        }
        current = step
        currentTapped = false
        currentStart = now
        currentEnd = now + ((step.rampSec + step.holdSec) * 1000f).toLong()
        return step
    }

    private fun afterFinish(now: Long): TickResult {
        val s = refill(now)
        if (s != null) return TickResult.NewStep(s)
        finished = true
        stage = Stage.DONE
        current = null
        return TickResult.Done
    }

    private fun refill(now: Long): AutoStep? {
        if (finished) return null
        while (true) {
            if (queue.isNotEmpty()) {
                return beginStep(queue.removeFirst(), now)
            }
            when (stage) {
                Stage.NOT_STARTED -> {
                    stage = Stage.BASELINE
                    return beginStep(baselineStep(), now)
                }
                Stage.BASELINE -> {
                    stage = Stage.SCREENING
                }
                Stage.SCREENING -> {
                    if (screenIdx < screenOrder.size) {
                        val id = screenOrder[screenIdx]
                        screenIdx++
                        return beginStep(screenStep(id), now)
                    }
                    stage = Stage.STAIRCASE
                }
                Stage.STAIRCASE -> {
                    val s = nextStairStep()
                    if (s != null) return beginStep(s, now)
                    stage = Stage.COMBOS
                    prepareCombos()
                }
                Stage.COMBOS -> {
                    if (comboQueue.isNotEmpty()) {
                        return beginStep(comboStep(comboQueue.removeFirst()), now)
                    }
                    return beginRampDown(now, 2f)
                }
                Stage.RAMP_DOWN, Stage.DONE -> {
                    return null
                }
            }
        }
    }

    private fun nextStairStep(): AutoStep? {
        while (true) {
            var id = activeStair
            if (id == null) {
                var found: String? = null
                while (stairPos + 1 < stairOrder.size) {
                    stairPos++
                    val cand = stairOrder[stairPos]
                    if (states[cand]?.done == false) {
                        found = cand
                        break
                    }
                }
                id = found
                activeStair = id
                if (id == null) return null
                // A cutout during screening must be retested at (not above) the screening level so
                // it cannot be dropped from the staircase outcome.
                val started = states[id]
                if (started != null && started.screenTaps > 0) {
                    val screenIdx = levels.indexOfLast { it <= cfg.screeningLevel }.coerceAtLeast(0)
                    if (started.idx > screenIdx) started.idx = screenIdx
                }
            }
            val st = states[id] ?: return null
            if (!st.done) {
                if (cfg.shamEnabled && !st.shamDone && st.trialCounter >= st.shamAt) {
                    st.shamDone = true
                    return shamStep(st)
                }
                if (st.needsSoak && !st.soakDone) return soakStep(st)
                return stairStep(st)
            }
            if (cfg.shamEnabled && !st.shamDone) {
                st.shamDone = true
                return shamStep(st)
            }
            activeStair = null
        }
    }

    private fun finishCurrent(now: Long, tapped: Boolean) {
        val cur = current ?: return
        when (cur.kind) {
            StepKind.BASELINE -> {
                // nothing to do on timeout
            }
            StepKind.SCREEN -> {
                val st = states[cur.stressor] ?: return
                st.screenDone = true
                st.screenTaps += if (tapped) 1 else 0
                st.log.add(TrialLog(cur.level, 1, "screen", tapped))
                st.maxTested = maxOf(st.maxTested ?: 0f, cur.level)
                if (tapped) {
                    lastAttribution = "${Stressors.display(st.id)} screening at ${cleanNumber(cur.level)}% — cutout logged; staircase will test this stressor"
                    queue.addLast(recoveryZeroStep("recovery hold at 0% after cutout", 6f))
                }
            }
            StepKind.STAIR -> {
                val st = states[cur.stressor] ?: return
                val i = cur.levelIdx.coerceIn(0, levels.lastIndex)
                val lvl = levels[i]
                st.trials[i]++
                if (tapped) st.hits[i]++
                st.trialCounter++
                st.maxTested = maxOf(st.maxTested ?: 0f, lvl)
                st.log.add(TrialLog(lvl, st.trials[i], "stair", tapped))
                val hits = st.hits[i]
                val trials = st.trials[i]
                if (tapped) {
                    if (st.lastDir == 1) st.reversals++
                    st.lastDir = -1
                }
                if (hits >= cfg.confirmHits) {
                    if (st.confirmedIdx == null || i < st.confirmedIdx!!) st.confirmedIdx = i
                    st.done = true
                    if (tapped) {
                        lastAttribution = "${Stressors.display(st.id)} ${cleanNumber(lvl)}% — cutout $hits/$trials, reproducible → threshold candidate"
                    }
                    queue.addLast(recoveryStep(st, i - 1, "recovery hold after confirmation", 8f))
                } else if (tapped) {
                    if (trials < 3) {
                        lastAttribution = "${Stressors.display(st.id)} ${cleanNumber(lvl)}% — cutout $hits/$trials, repeating level to check reproducibility"
                        queue.addLast(recoveryStep(st, i - 1, "recovery hold after cutout", 7f))
                        queue.addLast(stairStep(st, i, trials + 1))
                    } else {
                        if (st.borderlineIdx == null) st.borderlineIdx = i
                        st.done = true
                        lastAttribution = "${Stressors.display(st.id)} ${cleanNumber(lvl)}% — cutout $hits/$trials, borderline (not reproducible)"
                        queue.addLast(recoveryStep(st, i - 1, "recovery hold after cutout", 7f))
                    }
                } else {
                    if (hits == 0) {
                        if (i >= levels.lastIndex) {
                            if (cfg.soakSec > 0 && !st.soakDone) {
                                // clean pass at the top level: follow up with a sustained soak at max
                                st.needsSoak = true
                            } else {
                                st.done = true
                            }
                        } else {
                            if (st.lastDir == -1) st.reversals++
                            st.lastDir = 1
                            st.idx = i + 1
                        }
                    } else {
                        // passed a repeat after earlier cutout(s)
                        if (trials >= 3) {
                            if (st.borderlineIdx == null) st.borderlineIdx = i
                            st.done = true
                        }
                        // else: stay at this level for the third trial
                    }
                }
            }
            StepKind.SOAK -> {
                val st = states[cur.stressor] ?: return
                val i = levels.lastIndex
                val lvl = levels[i]
                st.trials[i]++
                if (tapped) st.hits[i]++
                st.trialCounter++
                st.soakDone = true
                st.needsSoak = false
                st.maxTested = maxOf(st.maxTested ?: 0f, lvl)
                st.log.add(TrialLog(lvl, st.trials[i], "soak", tapped))
                val hits = st.hits[i]
                val trials = st.trials[i]
                if (tapped) {
                    if (st.lastDir == 1) st.reversals++
                    st.lastDir = -1
                }
                if (hits >= cfg.confirmHits) {
                    if (st.confirmedIdx == null || i < st.confirmedIdx!!) st.confirmedIdx = i
                    st.done = true
                    if (tapped) {
                        lastAttribution = "${Stressors.display(st.id)} ${cleanNumber(lvl)}% — cutout during the sustained soak $hits/$trials, reproducible → threshold candidate"
                    }
                    queue.addLast(recoveryStep(st, i - 1, "recovery hold after confirmation", 8f))
                } else if (tapped) {
                    if (trials < 3) {
                        lastAttribution = "${Stressors.display(st.id)} ${cleanNumber(lvl)}% — cutout during the sustained soak $hits/$trials, repeating level to check reproducibility"
                        queue.addLast(recoveryStep(st, i - 1, "recovery hold after cutout", 7f))
                        queue.addLast(stairStep(st, i, trials + 1))
                    } else {
                        if (st.borderlineIdx == null) st.borderlineIdx = i
                        st.done = true
                        lastAttribution = "${Stressors.display(st.id)} ${cleanNumber(lvl)}% — cutout $hits/$trials, borderline (not reproducible)"
                        queue.addLast(recoveryStep(st, i - 1, "recovery hold after cutout", 7f))
                    }
                } else {
                    // soak completed without a cutout
                    if (hits == 0) {
                        st.done = true
                    } else if (trials >= 3) {
                        if (st.borderlineIdx == null) st.borderlineIdx = i
                        st.done = true
                    }
                }
            }
            StepKind.SHAM -> {
                val st = states[cur.stressor] ?: return
                // single closing record for the control step (D6: was logged twice on a tap)
                st.log.add(TrialLog(0f, 0, "sham", currentTapped, sham = true))
            }
            StepKind.RECOVERY -> {
                val st = cur.stressor?.let { states[it] }
                st?.log?.add(TrialLog(cur.level, 0, "recovery", currentTapped))
            }
            StepKind.COMBO -> {
                val hitCount = if (tapped) 1 else 0
                combos.add(
                    ComboResult(
                        stressors = cur.combo,
                        levels = cur.comboLevels,
                        cutOut = tapped,
                        trialNo = cur.trialNo,
                        label = cur.comboLabel,
                        tStartMs = currentStart - startMs,
                        tEndMs = now - startMs,
                        events = hitCount,
                        maxFallback = cur.comboMaxFallback
                    )
                )
                if (tapped) {
                    val lv = cur.combo.indices.joinToString(" + ") { "${Stressors.display(cur.combo[it])} ${cleanNumber(cur.comboLevels[it])}%" }
                    lastAttribution = "${cur.comboLabel} ($lv) — cutout attributed to the combination"
                    queue.addLast(recoveryZeroStep("recovery hold at 0% after combo cutout", 6f))
                    if (cur.combo.size == 2) addTripleIfPossible(cur)
                }
            }
            StepKind.RAMP_DOWN -> {
            }
        }
    }

    private var comboFallback = false

    private fun prepareCombos() {
        val confirmed = states.values
            .filter { it.confirmedIdx != null }
            .sortedWith(compareBy({ levels[it.confirmedIdx!!] }, { it.id }))
        val fallback = confirmed.size < 2
        val pool: List<Pair<String, Float>> = if (!fallback) {
            confirmed.map { it.id to levels[it.confirmedIdx!!] }
        } else {
            // no (or only one) reproducible single-stressor threshold: combine the tested stressors
            // at their highest tested level (the maximum safe level) with a sustained hold, so a
            // cutout that only appears under combined load is still found.
            states.values
                .filter { it.maxTested != null && it.maxTested!! > 0f }
                .sortedWith(compareBy({ it.maxTested!! }, { it.id }))
                .map { it.id to (it.maxTested ?: levels.last()) }
        }
        comboFallback = fallback
        comboEligible = pool.map { it.first }
        comboQueue.clear()
        triplesAdded.clear()
        comboCounter = 0
        if (pool.isEmpty()) {
            combosSkippedReason = "no stressor finished a staircase — nothing to combine"
            return
        }
        if (pool.size < 2) {
            combosSkippedReason = "only one stressor was tested (${Stressors.display(pool[0].first)}) — no pair to combine"
            return
        }
        combosSkippedReason = ""
        var index = 0
        // adjacent pairs of the sorted pool = nearest neighbours by level (or by id at equal levels)
        for (i in 0 until pool.size - 1) {
            val a = pool[i]
            val b = pool[i + 1]
            index++
            comboQueue.addLast(
                ComboPlan(
                    stressors = listOf(a.first, b.first),
                    levels = listOf(a.second, b.second),
                    index = index,
                    maxFallback = fallback
                )
            )
        }
    }

    private fun addTripleIfPossible(cur: AutoStep) {
        val remaining = comboEligible.filter { it !in cur.combo }
        if (remaining.isEmpty()) return
        val pairAvg = cur.comboLevels.average().toFloat()
        val third = remaining.minWithOrNull(
            compareBy<String>({ abs(levelOf(it) - pairAvg) }, { it })
        ) ?: return
        val ids = (cur.combo + third).sortedWith(compareBy({ levelOf(it) }, { it }))
        val key = ids.joinToString(",")
        if (!triplesAdded.add(key)) return
        val offset = combos.size
        comboQueue.addFirst(
            ComboPlan(
                stressors = ids,
                levels = ids.map { levelOf(it) },
                index = 100 + offset,
                maxFallback = comboFallback
            )
        )
    }

    private fun levelOf(id: String): Float {
        val st = states[id] ?: return 0f
        return st.confirmedIdx?.let { levels[it] } ?: st.maxTested ?: 0f
    }

    // ---------------------------------------------------------------------------------------
    // Introspection for UI / report
    // ---------------------------------------------------------------------------------------

    fun stepInfo(now: Long): StepInfo? {
        val cur = current ?: return null
        val total = ((currentEnd - currentStart) / 1000f).coerceAtLeast(0.01f)
        val elapsed = ((now - currentStart) / 1000f).coerceIn(0f, total)
        val ramp = cur.rampSec.coerceAtMost(total)
        val dwellElapsed = (elapsed - ramp).coerceAtLeast(0f)
        return StepInfo(
            kind = cur.kind,
            title = cur.title,
            stepElapsedSec = elapsed,
            stepTotalSec = total,
            progress = (elapsed / total).coerceIn(0f, 1f),
            rampSec = ramp,
            holdSec = cur.holdSec,
            dwellElapsedSec = dwellElapsed
        )
    }

    fun elapsedMs(now: Long): Long = if (started) (now - startMs).coerceAtLeast(0L) else 0L
    fun remainingMs(now: Long): Long = if (started) (budgetMs - (now - startMs)).coerceAtLeast(0L) else budgetMs
    fun budgetSec(): Int = cfg.budgetMin * 60
    fun currentTitle(): String = current?.title ?: "starting"

    /** Human readable preview of what comes after the current step. */
    fun nextLabel(): String {
        if (finished) return "end report"
        if (queue.isNotEmpty()) return queue.first().title
        return when (stage) {
            Stage.NOT_STARTED -> "baseline"
            Stage.BASELINE -> if (screenOrder.isNotEmpty()) "screening: ${Stressors.display(screenOrder[0])} at ${cleanNumber(cfg.screeningLevel)}%" else "ramp-down"
            Stage.SCREENING -> {
                if (screenIdx < screenOrder.size) {
                    "screening: ${Stressors.display(screenOrder[screenIdx])} at ${cleanNumber(cfg.screeningLevel)}%"
                } else {
                    upcomingStairLabel() ?: "combinations"
                }
            }
            Stage.STAIRCASE -> upcomingStairLabel() ?: "combinations"
            Stage.COMBOS -> {
                val nextPlan = comboQueue.firstOrNull()
                if (nextPlan != null) nextPlan.label + " at " + nextPlan.levels.joinToString(" + ") { cleanNumber(it) + "%" } else "ramp-down"
            }
            Stage.RAMP_DOWN, Stage.DONE -> "end report"
        }
    }

    private fun upcomingStairLabel(): String? {
        val active = activeStair
        if (active != null) {
            val st = states[active] ?: return null
            if (!st.done) {
                if (cfg.shamEnabled && !st.shamDone && st.trialCounter >= st.shamAt) return "control check"
                if (st.needsSoak && !st.soakDone) return "${Stressors.display(active)} soak at ${cleanNumber(levels.last())}% for ${cfg.soakSec} s"
                return "${Stressors.display(active)} staircase at ${cleanNumber(levels[st.idx])}%"
            }
            if (cfg.shamEnabled && !st.shamDone) return "control check"
        }
        for (i in (stairPos + 1) until stairOrder.size) {
            val id = stairOrder[i]
            val st = states[id] ?: continue
            if (!st.done) {
                if (cfg.shamEnabled && !st.shamDone && st.trialCounter >= st.shamAt) return "control check"
                if (st.needsSoak && !st.soakDone) return "${Stressors.display(id)} soak at ${cleanNumber(levels.last())}% for ${cfg.soakSec} s"
                return "${Stressors.display(id)} staircase at ${cleanNumber(levels[st.idx])}%"
            }
        }
        return null
    }

    fun thresholds(): List<StressorThreshold> = stressorIds.map { id ->
        val st = states[id] ?: StairState(id, levels.size)
        val confIdx = st.confirmedIdx
        val bordIdx = st.borderlineIdx
        val conf = confIdx?.let { levels[it] }
        val bord = bordIdx?.let { levels[it] }
        val soakNote = if (st.soakDone && cfg.soakSec > 0) " incl. ${cfg.soakSec} s soak at max" else ""
        val screeningIdx = levels.indexOfLast { it <= cfg.screeningLevel }.coerceAtLeast(0)
        val screeningRetested = screeningIdx < levels.size && st.trials[screeningIdx] > 0
        val outcome = when {
            confIdx != null -> "reproducible at ${cleanNumber(levels[confIdx])}% (${st.hits[confIdx]}/${st.trials[confIdx]} cutouts)"
            bordIdx != null -> "borderline at ${cleanNumber(levels[bordIdx])}% (${st.hits[bordIdx]}/${st.trials[bordIdx]} cutouts, not reproducible)"
            st.screenTaps > 0 && !screeningRetested -> "cutout during screening; staircase not concluded"
            st.maxTested != null -> "not reproduced up to ${cleanNumber(st.maxTested!!)}%$soakNote"
            st.screenTaps > 0 -> "cutout during screening; staircase not concluded"
            else -> "not tested"
        }
        StressorThreshold(
            stressor = id,
            tested = st.screenDone || st.maxTested != null || st.done,
            levels = levels,
            trials = st.trials.toList(),
            cutOuts = st.hits.toList(),
            confirmedLevel = conf,
            borderlineLevel = bord,
            reversals = st.reversals,
            screenTaps = st.screenTaps,
            shamTaps = st.shamTaps,
            shamDone = st.shamDone,
            soakDone = st.soakDone,
            maxLevelTested = st.maxTested,
            reproducible = confIdx != null,
            outcome = outcome,
            trialsLog = st.log.toList()
        )
    }

    fun combosJson(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        combos.forEach { c ->
            arr.put(
                org.json.JSONObject()
                    .put("stressors", org.json.JSONArray(c.stressors))
                    .put("levels", org.json.JSONArray(c.levels.map { round1(it) }))
                    .put("cutOut", c.cutOut)
                    .put("trialNo", c.trialNo)
                    .put("label", c.label)
                    .put("tStartMs", c.tStartMs)
                    .put("tEndMs", c.tEndMs)
                    .put("events", c.events)
                    .put("maxFallback", c.maxFallback)
            )
        }
        return arr
    }

    /**
     * Conclusion derived from recorded trial data plus objective gap attribution.
     * [gap] comes from [GapEvaluator.analyze] on the run's objective gaps, so capture evidence
     * (audio dropouts) is evaluated alongside listener taps and never silently ignored.
     */
    fun conclusion(gap: GapAnalysis = GapAnalysis()): Conclusion {
        val th = thresholds()
        val confirmed = th.filter { it.confirmedLevel != null }
        val borderline = th.filter { it.confirmedLevel == null && it.borderlineLevel != null }
        val comboHits = combos.filter { it.cutOut }
        val gapConfirmed = gap.confirmed
        val gapBorderline = gap.borderline
        val gapComboRows = gap.comboRows
        val likely = ArrayList<String>()
        val combosLikely = ArrayList<String>()
        confirmed.forEach { t ->
            likely.add("${Stressors.display(t.stressor)} at ${cleanNumber(t.confirmedLevel!!)}%")
        }
        comboHits.forEach { c ->
            combosLikely.add("${c.label} at " + c.levels.joinToString(" + ") { cleanNumber(it) + "%" })
        }
        val gapLikely = gapConfirmed.map { g ->
            "${Stressors.display(g.stressor)} at ${cleanNumber(g.confirmedLevel!!)}% (objective gaps: ${g.outcome})"
        }
        val gapComboLikely = gapComboRows.map { r ->
            "${r.label} (${r.gaps} gap(s), total ${r.totalMs} ms, longest ${r.longestMs} ms)"
        }
        val gapBorderText = gapBorderline.map { g ->
            "${Stressors.display(g.stressor)} — ${g.outcome}"
        }
        fun appendGapPhaseNotes(sb: StringBuilder) {
            if (gap.shamGaps > 0) sb.append("Objective gaps during control checks (no stress applied): ${gap.shamGaps} — treated as false positives, not attributed. ")
            if (gap.baselineGaps > 0) sb.append("Objective gaps during baseline (no stress active): ${gap.baselineGaps} — logged, not attributed. ")
            if (gap.otherGaps > 0) sb.append("Objective gaps during recovery/other phases: ${gap.otherGaps} — listed in the gap table, not used as a threshold. ")
        }
        val hasTapLikely = confirmed.isNotEmpty() || comboHits.isNotEmpty()
        val hasGapLikely = gapConfirmed.isNotEmpty() || gapComboRows.isNotEmpty()
        val headline: String
        val text: String
        when {
            hasTapLikely || hasGapLikely -> {
                headline = "likely cause identified"
                val sb = StringBuilder()
                if (confirmed.isNotEmpty()) {
                    sb.append("Reproducible cutouts under single stressors: ")
                    sb.append(confirmed.joinToString("; ") { "${Stressors.display(it.stressor)} at ${cleanNumber(it.confirmedLevel!!)}% (${it.outcome})" })
                    sb.append(". ")
                }
                if (gapLikely.isNotEmpty()) {
                    sb.append("Reproducible objective audio gaps (capture): ")
                    sb.append(gapLikely.joinToString("; "))
                    sb.append(". ")
                }
                if (comboHits.isNotEmpty()) {
                    sb.append("Cut-outs in combination phase: ")
                    sb.append(combosLikely.joinToString("; "))
                    sb.append(" — attributed to the combination, not to a single stressor. ")
                }
                if (gapComboLikely.isNotEmpty()) {
                    sb.append("Objective audio gaps in combination phase: ")
                    sb.append(gapComboLikely.joinToString("; "))
                    sb.append(" — attributed to the combination, not to a single stressor. ")
                }
                if (borderline.isNotEmpty()) {
                    sb.append("Borderline (not reproducible): ")
                    sb.append(borderline.joinToString("; ") { "${Stressors.display(it.stressor)} at ${cleanNumber(it.borderlineLevel!!)}% (${it.outcome})" })
                    sb.append(". ")
                }
                if (gapBorderline.isNotEmpty()) {
                    sb.append("Objective gaps without a repeated level (not reproducible): ")
                    sb.append(gapBorderText.joinToString("; "))
                    sb.append(". ")
                }
                if (baselineTaps > 0) sb.append("$baselineTaps tap(s) during baseline are treated as false positives. ")
                appendGapPhaseNotes(sb)
                text = sb.toString().trim()
            }
            borderline.isNotEmpty() || th.any { it.shamTaps > 0 } || gap.totalGaps > 0 -> {
                headline = "not conclusively reproduced"
                val sb = StringBuilder()
                if (borderline.isNotEmpty()) {
                    sb.append("No stressor produced the required repeated cutouts (${cfg.confirmHits} hits at one level). Borderline observations: ")
                    sb.append(borderline.joinToString("; ") { "${Stressors.display(it.stressor)} at ${cleanNumber(it.borderlineLevel!!)}% (${it.outcome})" })
                    sb.append(". ")
                }
                val shams = th.filter { it.shamTaps > 0 }
                if (shams.isNotEmpty()) {
                    sb.append("False-positive taps during control checks: ")
                    sb.append(shams.joinToString(", ") { "${Stressors.display(it.stressor)} ×${it.shamTaps}" })
                    sb.append(". ")
                }
                if (gap.totalGaps > 0) {
                    if (gapBorderline.isNotEmpty()) {
                        sb.append("Objective audio gaps were recorded but not repeated at one stress level (need ${cfg.confirmHits} gap-positive trials): ")
                        sb.append(gapBorderText.joinToString("; "))
                        sb.append(". ")
                    } else {
                        sb.append("No objective gaps occurred in stress phases; ${gap.totalGaps} gap(s) recorded in phases that are not attributed to a stress level. ")
                    }
                    appendGapPhaseNotes(sb)
                }
                text = sb.toString().trim()
            }
            else -> {
                headline = "not reproduced"
                val maxLv = th.mapNotNull { it.maxLevelTested }.maxOrNull()
                val tested = th.filter { it.tested }.joinToString(", ") { Stressors.display(it.stressor) }
                val extras = ArrayList<String>()
                if (cfg.soakSec > 0 && th.any { it.soakDone }) extras.add("${cfg.soakSec} s soak at max level")
                if (combos.isNotEmpty()) {
                    extras.add(if (combos.any { it.maxFallback }) "sustained fallback combinations (${combos.size})" else "combinations (${combos.size})")
                }
                text = if (th.none { it.tested }) {
                    "No cutouts were reported, no objective audio gaps were detected, and no staircase was completed."
                } else {
                    "No cutouts or objective audio gaps were observed for: $tested at any tested level${maxLv?.let { " (up to ${cleanNumber(it)}%)" } ?: ""}${if (extras.isNotEmpty()) ", including " + extras.joinToString(" and ") else ""}. The issue was not reproduced at the maximum safe levels tested."
                }
            }
        }
        return Conclusion(
            headline = headline,
            text = text,
            likelyStressors = likely,
            likelyCombos = combosLikely,
            baselineFalseTaps = baselineTaps,
            gapLikely = gapConfirmed.map { "${Stressors.display(it.stressor)} at ${cleanNumber(it.confirmedLevel!!)}%" },
            gapCombos = gapComboLikely,
            gapBorderline = gapBorderText,
            objectiveGapCount = gap.totalGaps,
            gapAttributedGaps = gap.attributedGaps,
            gapShamGaps = gap.shamGaps,
            gapBaselineGaps = gap.baselineGaps,
            gapOtherGaps = gap.otherGaps
        )
    }
}

data class Conclusion(
    val headline: String,
    val text: String,
    val likelyStressors: List<String>,
    val likelyCombos: List<String>,
    val baselineFalseTaps: Int,
    val gapLikely: List<String> = emptyList(),
    val gapCombos: List<String> = emptyList(),
    val gapBorderline: List<String> = emptyList(),
    val objectiveGapCount: Int = 0,
    val gapAttributedGaps: Int = 0,
    val gapShamGaps: Int = 0,
    val gapBaselineGaps: Int = 0,
    val gapOtherGaps: Int = 0
)
