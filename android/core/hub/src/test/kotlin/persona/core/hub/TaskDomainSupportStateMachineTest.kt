package persona.core.hub

import kotlin.random.Random
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import persona.core.contracts.JsonCodec
import persona.core.contracts.Todo
import persona.core.contracts.TodoAsk
import persona.core.contracts.generated.CoreTaskIdle
import persona.core.contracts.generated.CoreTaskIdleReason
import persona.core.contracts.generated.CoreTaskNeeds
import persona.core.contracts.generated.CoreTaskNeedsKind
import persona.core.contracts.generated.CoreTaskPhase
import persona.core.contracts.generated.OwnerAsk
import persona.core.contracts.generated.TodoLine
import persona.core.contracts.generated.TodoLineKey
import persona.core.contracts.generated.TodoListSection
import persona.core.contracts.generated.TodoPhase
import persona.core.contracts.generated.TodoReason
import persona.core.contracts.generated.TodoSummary
import persona.core.contracts.parseTime

/**
 * Bounded seeded model-based verification for the mixed-hub needs-you ask projection
 * (`REVIEW.md:56-61` New-FSM anti-rot). A deterministic reference state machine mirrors the documented
 * retention rules for `mergeInto`, `mergeCoreTaskDetail`, `mergeTodoWrite` and `needsBoundedDetail`;
 * fixed-seed traces replay narrow summaries, Core details (with/without view and needs), failed/skipped
 * bounded detail enrichment, write receipts, phase transitions and repeated polls across legacy,
 * modern and mixed-rollover hubs, asserting the five state-machine invariants after every transition.
 */
class TaskDomainSupportStateMachineTest {
    private companion object {
        const val SEED = 0x50146_001L
        const val TASK_ID = "sm_task"
        const val TASK_TITLE = "State machine task"
        const val OWNER = "conv_sm"
        const val UPDATED = "2026-12-30T04:00:00Z"
        const val FAILED_AT = "2026-12-30T08:00:00Z"
        const val STEP_FAILED_AT = "2026-12-30T07:00:00Z"
        const val FRESH_ROUND = "2026-12-30T09:00:00Z"
        val ROUNDS = listOf(
            "2026-12-30T05:00:00Z", "2026-12-30T05:10:00Z", "2026-12-30T05:20:00Z",
            "2026-12-30T05:30:00Z", "2026-12-30T05:40:00Z", "2026-12-30T05:50:00Z",
            "2026-12-30T06:00:00Z", "2026-12-30T06:10:00Z", "2026-12-30T06:20:00Z",
            "2026-12-30T06:30:00Z", "2026-12-30T06:40:00Z", "2026-12-30T06:50:00Z",
            "2026-12-30T07:10:00Z", "2026-12-30T07:20:00Z",
        )
        val NEED_KINDS = listOf("decision", "plan", "question", "permission", "verify", "retry")
    }

    private enum class HubMode { LEGACY, MODERN, MIXED, DOWNGRADED }

    /**
     * Independent domain-truth state of one cached row. The oracle below derives every expected outcome from these
     * truths and the documented mixed-hub contract; it never calls production helpers.
     */
    private data class SpecState(
        val modernObserved: Boolean = false,
        val phase: CoreTaskPhase? = null,
        val needsKind: String? = null,
        val needsSince: String? = null,
        val askPending: Boolean? = null,
        val activeAsk: TodoAsk? = null,
        val viewAsks: List<OwnerAsk>? = null,
        val viewSince: String? = null,
        val viewPhase: TodoPhase? = TodoPhase.NeedsYou,
        val failedStartActive: Boolean = false,
        val failedStartSuperseded: Boolean? = null,
        val userCheck: Boolean = false,
        val doneAt: String? = null,
        val cancelledAt: String? = null,
        val itemType: String? = null,
    )

    private val SpecState.activeParentDecision: TodoAsk? get() = activeAsk?.takeIf { refDecisionOrBlocked(it) }
    private val SpecState.openStepAsks: List<OwnerAsk> get() = viewAsks.orEmpty().filter { it.refStep() }
    private val SpecState.openRetryAsks: List<OwnerAsk> get() = viewAsks.orEmpty().filter { it.refRetry() && !it.refStep() }
    private val SpecState.openParentRun: List<OwnerAsk> get() = viewAsks.orEmpty().filter { it.refParentRun() }
    private val SpecState.confirmedDetailSince: String? get() = viewSince
    private val SpecState.coreProjection: Boolean
        get() = phase != null || needsKind != null || askPending != null || itemType == "task"

    private data class RefWire(
        val phase: CoreTaskPhase,
        val needsKind: String? = null,
        val needsSince: String? = null,
        val askPending: Boolean? = null,
        val doneAt: String? = null,
        val cancelledAt: String? = null,
        val failedStartSuperseded: Boolean? = null,
        val idle: CoreTaskIdle? = null,
        val hasViewPayload: Boolean = false,
    ) {
        fun toWire() = CoreTaskRowWire(
            id = TASK_ID,
            title = TASK_TITLE,
            phase = phase,
            updatedAt = UPDATED,
            doneAt = doneAt,
            cancelledAt = cancelledAt,
            failedStartSuperseded = failedStartSuperseded,
            needs = needsKind?.let { CoreTaskNeedsWire(kind = it, since = needsSince) },
            askPending = askPending,
            origin = OWNER,
            idle = idle,
        )
    }

    private data class RefView(
        val asks: List<OwnerAsk>?,
        val phase: TodoPhase = TodoPhase.NeedsYou,
        val reason: TodoReason = TodoReason.Unknown(""),
        val lineKey: String? = null,
        val since: String? = null,
    )

    private data class RefDetail(
        val phase: CoreTaskPhase,
        val needsKeyPresent: Boolean = false,
        val needsKind: String? = null,
        val needsSince: String? = null,
        val askPendingKeyPresent: Boolean = false,
        val askPending: Boolean? = null,
        val ask: TodoAsk? = null,
        val view: RefView? = null,
        val doneAt: String? = null,
        val cancelledAt: String? = null,
        val failedStartSuperseded: Boolean? = null,
    ) {
        fun toRaw(): JsonObject = buildJsonObject {
            put("id", TASK_ID)
            put("title", TASK_TITLE)
            put("phase", phase.raw)
            put("updated_at", UPDATED)
            put("origin", OWNER)
            putJsonArray("agents") {}
            doneAt?.let { put("done_at", it) }
            cancelledAt?.let { put("cancelled_at", it) }
            failedStartSuperseded?.let { put("failed_start_superseded", it) }
            if (needsKeyPresent) {
                if (needsKind == null) put("needs", JsonNull)
                else putJsonObject("needs") {
                    put("kind", needsKind)
                    needsSince?.let { put("since", it) }
                }
            }
            if (askPendingKeyPresent) put("ask_pending", askPending ?: false)
            ask?.let { putJsonObject("ask") { putAsk(this, it) } }
            view?.let { v ->
                putJsonObject("view") {
                    put("phase", v.phase.raw)
                    put("section", TodoListSection.NeedsYou.raw)
                    v.since?.let { put("since", it) }
                    if (v.asks == null) put("asks", JsonNull)
                    else putJsonArray("asks") { v.asks.forEach { ask -> addJsonObject { putOwnerAsk(this, ask) } } }
                }
            }
        }
    }

    private data class RefWrite(
        val title: String = "written",
        val doneAt: String? = null,
        val cancelledAt: String? = null,
        val startError: String? = null,
        val hasStartError: Boolean = false,
    ) {
        fun toRaw(): JsonObject = buildJsonObject {
            put("id", TASK_ID)
            put("title", title)
            put("updated_at", UPDATED)
            doneAt?.let { put("done_at", it) }
            cancelledAt?.let { put("cancelled_at", it) }
            if (hasStartError) startError?.let { put("start_error", it) }
        }
    }

    // --- Reference ask classification (documented contract, independent of production helpers). ---

    private fun OwnerAsk.refStep() = id.startsWith("step:")
    private fun OwnerAsk.refRetry() = kind == "retry" || id.startsWith("todo:retry@") || id.contains("/todo:retry@")
    private fun OwnerAsk.refBlocked() = delivery == "blocked" && !chosen.isNullOrBlank()
    private fun OwnerAsk.refDecisionLike() =
        !refStep() && (refBlocked() || id.startsWith("todo:decision@") || (home == "todo" && kind == "decision"))
    private fun OwnerAsk.refParentTask() = !refStep() && !refRetry() && (home == "todo" || refDecisionLike())
    private fun OwnerAsk.refParentRun() = home != "todo" && !refStep() && !refRetry()

    private fun refDecisionOrBlocked(ask: TodoAsk?): Boolean =
        ask != null && (ask.outcome == "decide" || (ask.delivery == "blocked" && !ask.chosen.isNullOrBlank()))

    private fun refSameInstant(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        if (a == b) return true
        return parseTime(a)?.let { l -> parseTime(b)?.let { r -> l == r } } ?: false
    }

    private fun refSameRound(owner: OwnerAsk, ask: TodoAsk?): Boolean {
        if (!refDecisionOrBlocked(ask) || !owner.refDecisionLike()) return false
        val askedAt = ask!!.askedAt.takeIf { it.isNotBlank() } ?: return false
        if (!owner.round.isNullOrBlank()) return refSameInstant(owner.round, askedAt)
        return owner.id == "todo:decision@$askedAt"
    }

    private fun refHasRound(asks: List<OwnerAsk>?, ask: TodoAsk?): Boolean = asks?.any { refSameRound(it, ask) } == true

    private fun OwnerAsk.refTimestamp() =
        (round?.takeIf { it.isNotBlank() } ?: id.substringAfterLast('@', "").takeIf { it.isNotBlank() })?.let(::parseTime)

    private fun refStaleDecision(ask: TodoAsk?, phase: CoreTaskPhase, needsKind: String?, needsSince: String?, asks: List<OwnerAsk>?): Boolean {
        if (!refDecisionOrBlocked(ask)) return false
        if (phase == CoreTaskPhase.PendingReview) return true
        if (phase != CoreTaskPhase.NeedsYou) return false
        val sameRound = refHasRound(asks, ask)
        if (needsKind != null && needsKind != "decision") return !sameRound
        val next = parseTime(needsSince)
        val current = ask!!.askedAt.takeIf { it.isNotBlank() }?.let(::parseTime)
        return next != null && current != null && next.isAfter(current)
    }

    private fun refSupersededByNeeds(
        ask: OwnerAsk,
        newKind: String,
        newSince: String?,
        oldKind: String?,
        clearedFailedStart: Boolean,
        keepSameRoundDecision: Boolean,
        activeAsk: TodoAsk?,
    ): Boolean {
        val newAt = parseTime(newSince)
        val timestamp = ask.refTimestamp()
        return when {
            ask.refStep() -> false
            ask.refRetry() -> clearedFailedStart
            ask.refParentTask() -> when {
                refDecisionOrBlocked(activeAsk) -> !(keepSameRoundDecision && refSameRound(ask, activeAsk))
                oldKind != null && newKind != oldKind -> true
                else -> false
            }
            ask.refParentRun() -> when {
                newKind == "decision" -> true
                timestamp != null && newAt != null && timestamp.isBefore(newAt) -> true
                oldKind != null && newKind != oldKind && ask.kind == oldKind &&
                    (newAt == null || timestamp == null || !timestamp.isAfter(newAt)) -> false
                else -> false
            }
            else -> false
        }
    }

    private fun refKeptByDetail(
        ask: OwnerAsk,
        detailPhase: CoreTaskPhase?,
        detailKind: String?,
        detailSince: String?,
        previousKind: String?,
        activeAsk: TodoAsk?,
        authoritative: Boolean,
    ): Boolean {
        if (detailPhase != CoreTaskPhase.NeedsYou) return refSameRound(ask, activeAsk)
        if (detailKind == null) {
            if (!authoritative) {
                return ask.refStep() || ask.refRetry() || ask.refParentRun() || refSameRound(ask, activeAsk)
            }
            return refSameRound(ask, activeAsk)
        }
        val newAt = parseTime(detailSince)
        val timestamp = ask.refTimestamp()
        return when {
            ask.refStep() -> true
            ask.refRetry() -> detailKind == "retry"
            ask.refParentTask() -> refSameRound(ask, activeAsk)
            ask.refParentRun() -> when {
                detailKind == "decision" -> false
                timestamp != null && newAt != null && timestamp.isBefore(newAt) -> false
                previousKind != null && detailKind != previousKind && ask.kind == previousKind &&
                    (newAt == null || timestamp == null || !timestamp.isAfter(newAt)) -> false
                else -> true
            }
            else -> refSameRound(ask, activeAsk)
        }
    }

    private fun List<OwnerAsk>?.refWithoutParentRetry(): List<OwnerAsk>? =
        this?.filterNot { it.refRetry() && !it.refStep() }?.takeIf { it.isNotEmpty() }

    private fun List<OwnerAsk>?.refWithoutDecisionAsks(includeSynthetic: Boolean): List<OwnerAsk>? =
        this?.filterNot {
            !it.refStep() && (
                it.refBlocked() || it.id.startsWith("todo:decision@") ||
                    (it.home == "todo" && it.kind == "decision" && (includeSynthetic || !it.round.isNullOrBlank()))
                )
        }?.takeIf { it.isNotEmpty() }

    private fun refPhaseValue(phase: CoreTaskPhase): TodoPhase = when (phase) {
        CoreTaskPhase.NeedsYou -> TodoPhase.NeedsYou
        CoreTaskPhase.Working -> TodoPhase.Working
        CoreTaskPhase.Waiting -> TodoPhase.Waiting
        CoreTaskPhase.PendingReview -> TodoPhase.Ready
        CoreTaskPhase.Done, CoreTaskPhase.Cancelled -> TodoPhase.Done
        CoreTaskPhase.Idle -> TodoPhase.Todo
        is CoreTaskPhase.Unknown -> TodoPhase.Unknown(phase.raw)
    }

    /** Older-hub omission is ambiguous while the row never observed modern needs/ask_pending or holds a decision. */
    private fun specPreservedOmission(prev: SpecState, wire: RefWire, askPendingObserved: Boolean): Boolean {
        val needsYou = wire.phase == CoreTaskPhase.NeedsYou
        val terminal = refPhaseValue(wire.phase) == TodoPhase.Done ||
            wire.phase == CoreTaskPhase.Cancelled || wire.cancelledAt != null || wire.failedStartSuperseded == true
        val summaryNeeds = wire.needsKind?.takeIf { it.isNotBlank() }
        val askPendingKnown = wire.askPending != null || askPendingObserved
        return needsYou && !terminal && wire.askPending == null && !askPendingKnown &&
            summaryNeeds == null && prev.askPending == null &&
            (prev.activeAsk != null || (prev.needsKind == null && !prev.viewAsks.isNullOrEmpty()))
    }

    private fun specUserCheckAfter(prev: SpecState, phase: CoreTaskPhase): Boolean = when (phase) {
        CoreTaskPhase.PendingReview -> true
        CoreTaskPhase.Done, CoreTaskPhase.Cancelled -> prev.userCheck
        else -> false
    }

    private fun specHeldDecisionRound(spec: SpecState, wire: RefWire): Boolean {
        val ask = spec.activeAsk ?: return false
        return wire.needsKind == "decision" && refDecisionOrBlocked(ask) && refHasRound(spec.viewAsks, ask) &&
            (wire.needsSince == null || ask.askedAt.let { refSameInstant(wire.needsSince, it) })
    }

    private fun specStaleDecision(spec: SpecState, wire: RefWire): Boolean {
        val ask = spec.activeAsk ?: return false
        if (!refDecisionOrBlocked(ask)) return false
        if (wire.phase == CoreTaskPhase.PendingReview) return true
        if (wire.phase != CoreTaskPhase.NeedsYou) return false
        val sameRound = refHasRound(spec.viewAsks, ask)
        if (wire.needsKind != null && wire.needsKind != "decision") return !sameRound
        val next = parseTime(wire.needsSince)
        val current = ask.askedAt.takeIf { it.isNotBlank() }?.let(::parseTime)
        return next != null && current != null && next.isAfter(current)
    }

    /**
     * Independent prediction of whether a summary poll needs one bounded detail read. It reads only the domain
     * truths of [SpecState] and the poll's leading need; production `needsBoundedDetail` is asserted against it.
     */
    private fun specNeedsBoundedDetail(spec: SpecState, wire: RefWire): Boolean {
        val prevAsk = spec.activeAsk
        val needsKind = wire.needsKind?.takeIf { it.isNotBlank() }
        // A pending parent ask must be hydrated or confirmed stale.
        if (wire.askPending == true && prevAsk == null) return true
        if (wire.askPending == true && specStaleDecision(spec, wire)) return true
        if (wire.phase == CoreTaskPhase.PendingReview && refDecisionOrBlocked(prevAsk)) return true
        // Frozen updated_at: only a moved waiting state asks for detail.
        val held = specHeldDecisionRound(spec, wire)
        if (spec.needsKind != null && needsKind == null && spec.askPending != null) return true
        if (spec.askPending == true && wire.askPending != true && !held) return true
        if (prevAsk != null && wire.askPending != true && !held && spec.askPending != null) return true
        val effectiveAskPending = wire.askPending ?: if (wire.phase == CoreTaskPhase.NeedsYou) spec.askPending else false
        if (effectiveAskPending == false && prevAsk != null && !held) return true
        if (spec.phase != null && spec.phase != wire.phase) return true
        if (spec.viewPhase != null && spec.viewPhase != refPhaseValue(wire.phase)) return true
        if (wire.phase == CoreTaskPhase.PendingReview && !spec.userCheck) return true
        if (needsKind == null) return false
        // A modern hub returning after withdrawal (no cached leading need, parent ask or view asks) reads one detail.
        if (spec.needsKind == null && prevAsk == null && spec.viewAsks.isNullOrEmpty()) return true
        val since = parseTime(wire.needsSince)
        if (since != null) {
            val known = listOfNotNull(prevAsk?.askedAt?.let(::parseTime), spec.confirmedDetailSince?.let(::parseTime))
            if (known.isEmpty() || since.isAfter(known.max())) return true
        }
        val previousKind = spec.needsKind ?: spec.viewAsks?.firstOrNull()?.kind
        if (previousKind != null && needsKind != previousKind) return true
        return false
    }

    /**
     * Independent specification oracle for a Core row fold. It derives the expected cached row from the domain
     * truths in [SpecState] and the documented mixed-hub contract (legacy ambiguity, modern omitempty withdrawal,
     * leading-need retention, terminal/phase withdrawal) without calling production helpers.
     */
    private fun specMergeInto(
        prev: SpecState,
        wire: RefWire,
        detailAuthoritative: Boolean = false,
        askPendingObserved: Boolean = prev.askPending != null,
        originalCore: Boolean = prev.coreProjection,
    ): SpecState {
        val phaseValue = refPhaseValue(wire.phase)
        val closed = phaseValue == TodoPhase.Done
        val cancelled = wire.phase == CoreTaskPhase.Cancelled || wire.cancelledAt != null
        val superseded = wire.failedStartSuperseded == true
        val terminal = closed || cancelled || superseded
        val needsYou = wire.phase == CoreTaskPhase.NeedsYou
        val summaryNeeds = wire.needsKind?.takeIf { it.isNotBlank() }
        val oldAsks = prev.viewAsks
        val oldKind = prev.needsKind
        val askPendingKnown = wire.askPending != null || askPendingObserved

        if (terminal) {
            return SpecState(
                modernObserved = prev.modernObserved || wire.askPending != null,
                phase = wire.phase,
                askPending = false,
                activeAsk = null,
                viewAsks = null,
                viewSince = prev.viewSince,
                viewPhase = phaseValue,
                failedStartActive = false,
                failedStartSuperseded = if (cancelled || (closed && !superseded)) null else true,
                userCheck = specUserCheckAfter(prev, wire.phase),
                doneAt = wire.doneAt,
                cancelledAt = wire.cancelledAt,
                itemType = "task",
            )
        }
        if (!needsYou) {
            val taskAskWithdrawn = wire.askPending == false || (wire.askPending == null && askPendingKnown)
            val clearedFailedStartLeave = when (wire.phase) {
                CoreTaskPhase.Working, CoreTaskPhase.Waiting, CoreTaskPhase.PendingReview -> true
                CoreTaskPhase.Idle -> !detailAuthoritative && wire.idle != null &&
                    wire.idle.reason != CoreTaskIdleReason.StartFailed
                else -> false
            }
            val retryNeedsCleared = clearedFailedStartLeave && oldKind == "retry"
            val surviving = if (taskAskWithdrawn || (detailAuthoritative && originalCore)) {
                null
            } else {
                var asks = oldAsks
                if (clearedFailedStartLeave) asks = asks.refWithoutParentRetry()
                asks = asks.refWithoutDecisionAsks(wire.phase == CoreTaskPhase.PendingReview && !retryNeedsCleared)
                asks = asks?.filterNot { it.refStep() }?.takeIf { it.isNotEmpty() }
                if (!detailAuthoritative && oldKind != "retry") asks = null
                asks
            }
            return SpecState(
                modernObserved = true,
                phase = wire.phase,
                askPending = wire.askPending ?: false,
                activeAsk = if (detailAuthoritative && wire.askPending != false) prev.activeAsk else null,
                viewAsks = surviving,
                viewSince = prev.viewSince,
                viewPhase = phaseValue,
                failedStartActive = detailAuthoritative && wire.phase == CoreTaskPhase.Idle && prev.failedStartActive,
                failedStartSuperseded = null,
                userCheck = specUserCheckAfter(prev, wire.phase),
                doneAt = wire.doneAt,
                cancelledAt = wire.cancelledAt,
                itemType = "task",
            )
        }
        if (specPreservedOmission(prev, wire, askPendingObserved)) {
            return prev.copy(
                phase = CoreTaskPhase.NeedsYou,
                viewPhase = phaseValue,
                failedStartSuperseded = wire.failedStartSuperseded ?: prev.failedStartSuperseded,
                userCheck = false,
                doneAt = wire.doneAt,
                cancelledAt = wire.cancelledAt,
                itemType = "task",
            )
        }
        // Staying in Needs you: the leading need (if any) drives retention and failed-start clearing.
        val clearedFailedStart = if (wire.needsKind != null) wire.needsKind != "retry" else prev.coreProjection
        val detailActiveDecision = detailAuthoritative && wire.askPending == null &&
            refDecisionOrBlocked(prev.activeAsk) && refHasRound(oldAsks, prev.activeAsk)
        val needsDecisionSameRound = wire.askPending == null && specHeldDecisionRound(prev, wire)
        val nextAskPending = when {
            wire.askPending != null -> wire.askPending
            detailActiveDecision && askPendingObserved -> true
            needsDecisionSameRound -> prev.askPending
            askPendingKnown -> false
            prev.activeAsk == null && oldAsks == null && prev.needsKind == null -> false
            summaryNeeds != null && prev.activeAsk == null -> false
            else -> prev.askPending
        }
        val sameRoundDecisionActive = refDecisionOrBlocked(prev.activeAsk) &&
            refHasRound(oldAsks, prev.activeAsk) && (nextAskPending != false || needsDecisionSameRound)
        val clearedAsk = when {
            wire.askPending == false -> true
            detailAuthoritative -> false
            nextAskPending == false && !sameRoundDecisionActive -> true
            specStaleDecision(prev, wire) -> true
            else -> false
        }
        val clearedDecision = clearedAsk ||
            (detailAuthoritative && !refDecisionOrBlocked(prev.activeAsk) && summaryNeeds != "decision")
        val needsKindChanged = oldKind != null && wire.needsKind != oldKind
        val taskAskWithdrawn = !(detailActiveDecision || needsDecisionSameRound) && (
            wire.askPending == false || (wire.askPending == null && askPendingKnown)
            )
        val hasStepDecision = oldAsks?.any { it.refStep() && it.kind == "decision" } == true
        val effectiveSummaryNeeds = summaryNeeds?.takeIf {
            !(nextAskPending == false && it == "decision" && wire.needsSince == null && !hasStepDecision)
        }
        val preserveViewNeeds = effectiveSummaryNeeds != null
        val nextAsks = when {
            taskAskWithdrawn && !preserveViewNeeds -> null
            needsKindChanged && wire.needsKind == null && !detailActiveDecision -> null
            else -> {
                var asks = oldAsks
                if (clearedFailedStart) asks = asks.refWithoutParentRetry()
                if (clearedDecision) asks = asks.refWithoutDecisionAsks(wire.phase == CoreTaskPhase.PendingReview)
                if (effectiveSummaryNeeds != null) {
                    val keepSameRound = sameRoundDecisionActive && refDecisionOrBlocked(prev.activeAsk)
                    asks = asks?.filterNot { ask ->
                        refSupersededByNeeds(
                            ask, effectiveSummaryNeeds, wire.needsSince, oldKind, clearedFailedStart,
                            keepSameRound, prev.activeAsk,
                        )
                    }?.takeIf { it.isNotEmpty() }
                } else {
                    asks = asks?.filterNot { it.refStep() || it.refRetry() }?.takeIf { it.isNotEmpty() }
                }
                if (taskAskWithdrawn && preserveViewNeeds) {
                    asks = asks?.filterNot { it.refParentTask() }?.takeIf { it.isNotEmpty() }
                }
                asks
            }
        }
        val nextAsk = if (clearedAsk) null else prev.activeAsk
        val withdrawnViewAsks = summaryNeeds == null && nextAsks == null && nextAsk == null && !oldAsks.isNullOrEmpty()
        val detailNeedsFallback = detailActiveDecision && summaryNeeds == null
        val hubNeedsKnown = wire.askPending != null || prev.askPending != null || askPendingObserved
        val nextNeedsKind = when {
            effectiveSummaryNeeds != null -> effectiveSummaryNeeds
            detailNeedsFallback && prev.needsKind != null -> prev.needsKind
            hubNeedsKnown -> null
            else -> prev.needsKind
        }
        val nextNeedsSince = when {
            effectiveSummaryNeeds != null -> wire.needsSince
            detailNeedsFallback && prev.needsKind != null -> prev.needsSince
            hubNeedsKnown -> null
            else -> prev.needsSince
        }
        return SpecState(
            modernObserved = prev.modernObserved || nextAskPending != null || nextNeedsKind != null,
            phase = wire.phase,
            needsKind = nextNeedsKind,
            needsSince = nextNeedsSince,
            askPending = nextAskPending,
            activeAsk = nextAsk,
            viewAsks = nextAsks,
            viewSince = if (withdrawnViewAsks) null else prev.viewSince,
            viewPhase = phaseValue,
            failedStartActive = !clearedFailedStart && prev.failedStartActive,
            failedStartSuperseded = when {
                clearedFailedStart -> null
                wire.failedStartSuperseded != null -> wire.failedStartSuperseded
                else -> prev.failedStartSuperseded
            },
            userCheck = false,
            doneAt = wire.doneAt,
            cancelledAt = wire.cancelledAt,
            itemType = "task",
        )
    }

    private fun specMergeDetail(prev: SpecState, detail: RefDetail): SpecState {
        val observedAskPending = detail.askPendingKeyPresent || prev.askPending == true ||
            (prev.askPending == false && prev.needsKind != null)
        // Decoded detail fields: an omitted leading need survives only while an active ask is present.
        val decodedNeedsKind = when {
            detail.needsKeyPresent -> detail.needsKind
            detail.ask != null && prev.needsKind != null -> prev.needsKind
            else -> null
        }
        val decodedNeedsSince = when {
            detail.needsKeyPresent -> detail.needsSince
            detail.ask != null && prev.needsKind != null -> prev.needsSince
            else -> null
        }
        val detailKind = detail.needsKind?.takeIf { it.isNotBlank() } ?: decodedNeedsKind?.takeIf { it.isNotBlank() }
        val detailSince = detail.needsSince ?: decodedNeedsSince
        val authoritative = detail.needsKeyPresent || detail.askPendingKeyPresent ||
            observedAskPending || prev.needsKind != null
        val rawView = detail.view
        val cachedAsks = if (rawView != null) rawView.asks else prev.viewAsks
        val keptAsks = if (prev.coreProjection && rawView == null) {
            cachedAsks?.filter { ask ->
                refKeptByDetail(ask, detail.phase, detailKind, detailSince, prev.needsKind, detail.ask, authoritative)
            }?.takeIf { it.isNotEmpty() }
        } else {
            cachedAsks
        }
        val decoded = prev.copy(
            phase = detail.phase,
            needsKind = decodedNeedsKind,
            needsSince = decodedNeedsSince,
            askPending = if (detail.askPendingKeyPresent) detail.askPending else null,
            activeAsk = detail.ask,
            viewAsks = keptAsks,
            viewSince = if (rawView != null) rawView.since else prev.viewSince,
            viewPhase = if (rawView != null) rawView.phase else prev.viewPhase,
            failedStartActive = if (rawView != null) rawView.reason == TodoReason.FailedStart else prev.failedStartActive,
            failedStartSuperseded = detail.failedStartSuperseded,
            doneAt = detail.doneAt,
            cancelledAt = detail.cancelledAt,
        )
        val wire = RefWire(
            phase = detail.phase,
            needsKind = detail.needsKind,
            needsSince = detail.needsSince,
            askPending = if (detail.askPendingKeyPresent) detail.askPending else null,
            doneAt = detail.doneAt,
            cancelledAt = detail.cancelledAt,
            failedStartSuperseded = detail.failedStartSuperseded,
            hasViewPayload = rawView != null,
        )
        val merged = specMergeInto(
            decoded,
            wire,
            detailAuthoritative = true,
            askPendingObserved = observedAskPending,
            originalCore = prev.coreProjection,
        )
        val kindChanged = prev.needsKind != null && detailKind != null && detailKind != prev.needsKind
        val detailViewSince = if (rawView == null) {
            detailSince?.takeIf { next ->
                val previousSince = prev.viewSince
                previousSince == null || kindChanged ||
                    parseTime(next)?.let { n -> parseTime(previousSince)?.let { p -> n.isAfter(p) } ?: true } == true
            }
        } else {
            null
        }
        val clearViewSince = rawView == null && detailViewSince == null && detailKind == null &&
            merged.phase == CoreTaskPhase.NeedsYou && merged.activeAsk == null &&
            merged.viewAsks.isNullOrEmpty() && !prev.viewAsks.isNullOrEmpty()
        return merged.copy(
            viewSince = when {
                detailViewSince != null -> detailViewSince
                clearViewSince -> null
                else -> merged.viewSince
            },
        )
    }

    private fun specMergeWrite(prev: SpecState, write: RefWrite): SpecState {
        val closed = write.doneAt != null || write.cancelledAt != null
        val cancelled = write.cancelledAt != null
        val lifecycleChanged = write.doneAt != prev.doneAt || write.cancelledAt != prev.cancelledAt
        val clearedStartError = lifecycleChanged && !write.hasStartError
        val dropFailed = clearedStartError || closed
        val nextAsks = when {
            closed -> null
            dropFailed -> prev.viewAsks?.filterNot { it.refRetry() && !it.refStep() }?.takeIf { it.isNotEmpty() }
            else -> prev.viewAsks
        }
        val decodedRetry = prev.needsKind == "retry"
        val clearNeeds = closed || (clearedStartError && decodedRetry)
        val nextPhase = when {
            cancelled -> CoreTaskPhase.Cancelled
            closed -> CoreTaskPhase.Done
            clearedStartError && prev.phase == CoreTaskPhase.NeedsYou && decodedRetry -> CoreTaskPhase.Idle
            else -> prev.phase
        }
        return prev.copy(
            phase = nextPhase,
            needsKind = if (clearNeeds) null else prev.needsKind,
            needsSince = if (clearNeeds) null else prev.needsSince,
            viewAsks = nextAsks,
            viewSince = prev.viewSince,
            viewPhase = if (closed) TodoPhase.Done else prev.viewPhase,
            failedStartActive = if (cancelled || closed || clearedStartError) false else prev.failedStartActive,
            failedStartSuperseded = if (clearedStartError) null else prev.failedStartSuperseded,
            doneAt = write.doneAt,
            cancelledAt = write.cancelledAt,
            itemType = prev.itemType ?: "task",
        )
    }

    private fun materialize(spec: SpecState): Todo = Todo(
        id = TASK_ID,
        title = TASK_TITLE,
        origin = OWNER,
        directionId = OWNER,
        effectiveDirectionId = OWNER,
        updatedAt = UPDATED,
        doneAt = spec.doneAt,
        cancelledAt = spec.cancelledAt,
        startError = if (spec.failedStartActive) "Codex paused on Hooks need review" else null,
        failedStartSuperseded = spec.failedStartSuperseded,
        phase = spec.phase,
        ask = spec.activeAsk,
        askPending = spec.askPending,
        needs = spec.needsKind?.let { CoreTaskNeeds(CoreTaskNeedsKind.of(it), spec.needsSince) },
        itemType = spec.itemType,
        view = TodoSummary(
            phase = spec.viewPhase ?: TodoPhase.Unknown(""),
            section = TodoListSection.NeedsYou,
            reason = when {
                spec.failedStartActive -> TodoReason.FailedStart
                spec.viewAsks.orEmpty().any { it.refDecisionLike() } -> TodoReason.OwnerDecides
                spec.viewAsks.orEmpty().any { it.refParentRun() || (it.refStep() && it.home == "run") } ->
                    TodoReason.AgentAsks
                else -> TodoReason.Unknown("")
            },
            line = if (spec.failedStartActive) TodoLine(key = TodoLineKey.FailedStart.raw) else null,
            since = spec.viewSince,
            asks = spec.viewAsks,
        ),
    )

    /** Asserts the production row against the oracle's domain truths, including the predicted detail-pending flag. */
    private fun assertSpecMatches(ctx: String, actual: Todo, spec: SpecState, poll: RefWire? = null) {
        fun fail(field: String, a: Any?, e: Any?): Nothing =
            throw AssertionError("seed=0x${SEED.toString(16)} $ctx: $field actual=$a expected=$e")
        if (actual.phase != spec.phase) fail("phase", actual.phase, spec.phase)
        if (actual.needs?.kind?.raw != spec.needsKind) fail("needs.kind", actual.needs?.kind?.raw, spec.needsKind)
        if (actual.needs?.since != spec.needsSince) fail("needs.since", actual.needs?.since, spec.needsSince)
        if (actual.askPending != spec.askPending) fail("askPending", actual.askPending, spec.askPending)
        if (actual.ask != spec.activeAsk) fail("ask", actual.ask, spec.activeAsk)
        if (actual.view?.asks != spec.viewAsks) fail("view.asks", actual.view?.asks, spec.viewAsks)
        if (actual.view?.since != spec.viewSince) fail("view.since", actual.view?.since, spec.viewSince)
        if (actual.failedStartSuperseded != spec.failedStartSuperseded) {
            fail("failedStartSuperseded", actual.failedStartSuperseded, spec.failedStartSuperseded)
        }
        if (actual.doneAt != spec.doneAt) fail("doneAt", actual.doneAt, spec.doneAt)
        val failedReason = actual.view?.reason == TodoReason.FailedStart
        val failedLine = actual.view?.line?.key == TodoLineKey.FailedStart.raw
        if (failedReason != spec.failedStartActive) {
            fail("failedStartActive(reason)", actual.view?.reason, spec.failedStartActive)
        }
        if (failedLine != spec.failedStartActive) {
            fail("failedStartActive(line)", actual.view?.line?.key, spec.failedStartActive)
        }
        if (!spec.failedStartActive && actual.startError != null) fail("startError", actual.startError, null)
        val expectedViewPhase = spec.viewPhase ?: TodoPhase.Unknown("")
        if (actual.view?.phase != expectedViewPhase) fail("view.phase", actual.view?.phase, expectedViewPhase)
        if (poll != null) {
            val predicted = specNeedsBoundedDetail(spec, poll)
            val actualPending = poll.toWire().needsBoundedDetail(actual, detailed = true)
            if (actualPending != predicted) {
                fail("needsBoundedDetail", actualPending, predicted)
            }
        }
    }

    private class Counters {
        var sequences = 0
        var steps = 0
        var mergeApplications = 0
        var legacyAmbiguousNarrow = 0
        var legacyAmbiguousDetail = 0
        var authoritativeNarrowWithdrawal = 0
        var authoritativeDetailWithdrawal = 0
        var authoritativeViewReplace = 0
        var phaseLeaveNarrow = 0
        var phaseLeaveDetail = 0
        var leaveWorking = 0
        var leaveWaiting = 0
        var leavePendingReview = 0
        var leaveIdle = 0
        var leaveDone = 0
        var leaveCancelled = 0
        var leaveSuperseded = 0
        var closeCancelSupersede = 0
        var leadingNeedSwitch = 0
        var retryWithAskPendingFalse = 0
        var stepAskRetained = 0
        var blockedStepRetained = 0
        var multipleStepAsks = 0
        var idOnlyRetryAsk = 0
        var unrefreshedPending = 0
        var unrefreshedResolved = 0
        var unrefreshedWithdrawn = 0
        var idempotentRepeats = 0
        var repeatApplications = 0
        var writeReceipts = 0
        var detailWithView = 0
        var detailWithoutView = 0
        var mixedRollover = 0
        var reverseDowngrades = 0
        var reverseAlternationRecoveries = 0
        var activeParentDecision = 0
        var blockedParentDecision = 0
        var nonCoreLegacyDetailKeeps = 0
    }

    private fun countPhaseExit(phase: CoreTaskPhase, cancelledAt: String?, superseded: Boolean?, counters: Counters) {
        when {
            phase == CoreTaskPhase.Cancelled || cancelledAt != null -> counters.leaveCancelled++
            superseded == true -> counters.leaveSuperseded++
            phase == CoreTaskPhase.Done -> counters.leaveDone++
            phase == CoreTaskPhase.Working -> counters.leaveWorking++
            phase == CoreTaskPhase.Waiting -> counters.leaveWaiting++
            phase == CoreTaskPhase.PendingReview -> counters.leavePendingReview++
            phase == CoreTaskPhase.Idle -> counters.leaveIdle++
        }
    }

    private data class RunState(
        val spec: SpecState,
        val mode: HubMode,
        val actual: Todo,
        val lastNarrow: RefWire? = null,
        val unrefreshed: RefWire? = null,
    )

    private sealed interface Step {
        val label: String
    }

    private data class NarrowStep(val wire: RefWire) : Step {
        override val label get() = "narrow(${wire.phase.raw},needs=${wire.needsKind},ap=${wire.askPending})"
    }

    private data class DetailStep(val detail: RefDetail, override val label: String) : Step

    private data class WriteStep(val write: RefWrite, override val label: String) : Step

    private data object RepeatStep : Step {
        override val label = "repeat-last-narrow"
    }

    private data class ReverseRecoveryStep(val wire: RefWire, val detail: RefDetail) : Step {
        override val label get() = "reverse-recover(needs=${wire.needsKind},since=${wire.needsSince})"
    }

    private data class LeaveTarget(
        val phase: CoreTaskPhase,
        val doneAt: String? = null,
        val cancelledAt: String? = null,
        val superseded: Boolean? = null,
        val idle: CoreTaskIdle? = null,
    )

    private fun parentDecision(round: String, blocked: Boolean = false) = OwnerAsk(
        id = "todo:decision@$round",
        kind = "decision",
        home = "todo",
        round = round,
        delivery = if (blocked) "blocked" else null,
        chosen = if (blocked) "Use fallback path" else null,
        risk = "open",
    )

    private fun parentRetry(round: String, idOnly: Boolean = false) = OwnerAsk(
        id = "todo:retry@$round",
        kind = if (idOnly) "" else "retry",
        home = "todo",
        risk = "safe",
    )

    private fun parentRun(round: String, kind: String, session: String = "s1") = OwnerAsk(
        id = "run:m1/$session@$round",
        kind = kind,
        home = "run",
        text = when (kind) {
            "plan" -> "Approve this plan?"
            "question" -> "Which option?"
            else -> "Allow this tool?"
        },
    )

    private fun stepDecision(step: String, round: String, blocked: Boolean = false) = OwnerAsk(
        id = "step:$step/todo:decision@$round",
        kind = "decision",
        home = "todo",
        round = round,
        delivery = if (blocked) "blocked" else null,
        chosen = if (blocked) "Use fallback path" else null,
        risk = "open",
    )

    private fun stepRetry(step: String, round: String, idOnly: Boolean = false) = OwnerAsk(
        id = "step:$step/todo:retry@$round",
        kind = if (idOnly) "" else "retry",
        home = "todo",
        risk = "open",
    )

    private fun stepRun(step: String, round: String, kind: String = "question") = OwnerAsk(
        id = "step:$step/run:m1/s-guide@$round",
        kind = kind,
        home = "run",
        text = "Which guide?",
    )

    private fun decisionAsk(round: String, blocked: Boolean = false) = TodoAsk(
        outcome = "decide",
        verdict = "Choose",
        askedAt = round,
        question = "Continue?",
        delivery = if (blocked) "blocked" else null,
        chosen = if (blocked) "Use fallback path" else null,
    )

    private fun askPreset(index: Int): List<OwnerAsk> = when (index % 15) {
        0 -> listOf(parentDecision("2026-12-30T06:20:00Z"), stepDecision("s1", "2026-12-30T05:00:00Z", blocked = true))
        1 -> listOf(stepDecision("s1", "2026-12-30T05:00:00Z"), stepDecision("s2", "2026-12-30T06:20:00Z", blocked = true))
        2 -> listOf(parentRetry(FAILED_AT), stepRetry("s1", STEP_FAILED_AT))
        3 -> listOf(parentRetry(FAILED_AT, idOnly = true), stepRetry("s1", STEP_FAILED_AT, idOnly = true))
        4 -> listOf(parentRun("2026-12-30T05:40:00Z", "plan"), stepDecision("s1", "2026-12-30T05:00:00Z"))
        5 -> listOf(parentRun("2026-12-30T05:50:00Z", "question", "s2"), stepRun("s2", "2026-12-30T06:10:00Z"))
        6 -> listOf(
            parentRun("2026-12-30T06:00:00Z", "permission", "s3"),
            parentDecision("2026-12-30T06:20:00Z"),
            stepRetry("s3", STEP_FAILED_AT),
        )
        7 -> listOf(
            parentDecision("2026-12-30T06:20:00Z", blocked = true),
            stepRetry("s1", STEP_FAILED_AT),
            parentRun("2026-12-30T05:40:00Z", "plan", "s4"),
        )
        8 -> listOf(
            stepRetry("s1", STEP_FAILED_AT),
            parentRun("2026-12-30T05:40:00Z", "plan"),
            stepDecision("s2", "2026-12-30T05:10:00Z"),
        )
        9 -> listOf(
            parentRetry(FAILED_AT),
            stepRetry("s1", STEP_FAILED_AT),
            stepDecision("s2", "2026-12-30T05:00:00Z"),
            parentRun("2026-12-30T05:50:00Z", "question", "s5"),
        )
        10 -> listOf(parentDecision("2026-12-30T06:20:00Z"))
        11 -> listOf(
            stepDecision("s1", "2026-12-30T05:00:00Z", blocked = true),
            stepDecision("s2", "2026-12-30T06:20:00Z"),
            stepRetry("s3", STEP_FAILED_AT),
            parentRun("2026-12-30T05:40:00Z", "plan", "s6"),
        )
        12 -> listOf(stepDecision("s1", "2026-12-30T05:00:00Z"))
        13 -> listOf(parentRun("2026-12-30T05:40:00Z", "plan"))
        else -> listOf(parentRetry(FAILED_AT))
    }

    private fun pickNeedKind(rng: Random, asks: List<OwnerAsk>): String {
        val kinds = mutableListOf<String>()
        if (asks.any { it.refRetry() }) kinds += "retry"
        if (asks.any { it.refDecisionLike() || (it.refStep() && it.kind == "decision") }) kinds += "decision"
        if (asks.any { it.refParentRun() || (it.refStep() && it.home == "run") }) kinds += listOf("plan", "question", "permission")
        kinds += listOf("verify", "plan")
        return kinds.random(rng)
    }

    private fun pickSince(rng: Random, kind: String, confirmed: String?, activeAsk: TodoAsk?): String {
        if (kind == "retry") return if (rng.nextBoolean()) FAILED_AT else STEP_FAILED_AT
        val confirmedMax = listOfNotNull(parseTime(confirmed), activeAsk?.askedAt?.let(::parseTime)).maxOrNull()
        val advanced = ROUNDS.filter { round ->
            val at = parseTime(round)
            at != null && (confirmedMax == null || at.isAfter(confirmedMax))
        }
        if (advanced.isNotEmpty() && rng.nextInt(10) < 6) return advanced.random(rng)
        return ROUNDS.random(rng)
    }

    private fun initialScenario(rng: Random, index: Int): RunState {
        val asks = askPreset(index + rng.nextInt(15))
        val parentDecisionAsk = asks.firstOrNull { it.id.startsWith("todo:decision@") }
        val activeAsk = parentDecisionAsk?.let { decisionAsk(it.round!!, it.delivery == "blocked") }
        val hasRetry = asks.any { it.refRetry() }
        val mode = when (rng.nextInt(10)) {
            in 0..3 -> HubMode.LEGACY
            in 4..6 -> HubMode.MODERN
            else -> HubMode.MIXED
        }
        val modernInitial = mode == HubMode.MODERN
        val phase = if (modernInitial || rng.nextBoolean()) CoreTaskPhase.NeedsYou else null
        val itemType = if (modernInitial || rng.nextBoolean()) "task" else null
        val needsKind = if (modernInitial) pickNeedKind(rng, asks) else null
        val needsSince = if (needsKind != null) pickSince(rng, needsKind, null, activeAsk) else null
        val askPending = when {
            !modernInitial -> null
            needsKind == "retry" -> listOf<Boolean?>(false, null).random(rng)
            activeAsk != null -> true
            else -> listOf<Boolean?>(true, false, null).random(rng)
        }
        val failedStart = hasRetry || needsKind == "retry"
        val viewSince = needsSince ?: if (failedStart) FAILED_AT else "2026-12-30T05:00:00Z"
        val spec = SpecState(
            modernObserved = modernInitial,
            phase = phase,
            needsKind = needsKind,
            needsSince = needsSince,
            askPending = askPending,
            activeAsk = activeAsk,
            viewAsks = asks,
            viewSince = viewSince,
            viewPhase = TodoPhase.NeedsYou,
            failedStartActive = failedStart,
            failedStartSuperseded = if (failedStart) false else null,
            itemType = itemType,
        )
        return RunState(spec, mode, materialize(spec))
    }

    private fun leaveTarget(rng: Random): LeaveTarget = when (rng.nextInt(7)) {
        0 -> LeaveTarget(CoreTaskPhase.Working)
        1 -> LeaveTarget(CoreTaskPhase.Waiting)
        2 -> LeaveTarget(CoreTaskPhase.PendingReview)
        3 -> LeaveTarget(CoreTaskPhase.Idle, idle = CoreTaskIdle(reason = CoreTaskIdleReason.Finished))
        4 -> LeaveTarget(CoreTaskPhase.Done, doneAt = FAILED_AT)
        5 -> LeaveTarget(CoreTaskPhase.Cancelled, cancelledAt = FAILED_AT)
        else -> LeaveTarget(CoreTaskPhase.Done, doneAt = FAILED_AT, superseded = true)
    }

    private fun leaveWire(target: LeaveTarget, askPending: Boolean? = null) = RefWire(
        phase = target.phase,
        askPending = askPending,
        doneAt = target.doneAt,
        cancelledAt = target.cancelledAt,
        failedStartSuperseded = target.superseded,
        idle = target.idle,
    )

    private fun legacyDetail(state: RunState, rng: Random): RefDetail {
        val spec = state.spec
        val inNeedsYou = spec.phase == CoreTaskPhase.NeedsYou ||
            (spec.phase == null && spec.viewPhase == TodoPhase.NeedsYou)
        val nonCore = spec.phase == null && spec.itemType == null
        val leave = inNeedsYou && (rng.nextInt(10) == 0 || (nonCore && rng.nextBoolean()))
        val target = if (leave) leaveTarget(rng) else null
        return RefDetail(
            phase = target?.phase ?: CoreTaskPhase.NeedsYou,
            ask = spec.activeAsk,
            doneAt = target?.doneAt,
            cancelledAt = target?.cancelledAt,
            failedStartSuperseded = target?.superseded,
        )
    }

    private fun modernDetail(state: RunState, rng: Random): RefDetail {
        val spec = state.spec
        return when (rng.nextInt(10)) {
            0 -> {
                val base = spec.viewAsks.orEmpty()
                val chosen = when (rng.nextInt(3)) {
                    0 -> base
                    1 -> base.filter { it.refStep() || it.refParentRun() }
                    else -> emptyList()
                }
                val withNeeds = rng.nextBoolean()
                val kind = if (withNeeds) pickNeedKind(rng, chosen.ifEmpty { base }) else null
                val since = if (kind != null) pickSince(rng, kind, spec.viewSince, spec.activeAsk) else null
                val ap = if (withNeeds && rng.nextBoolean()) listOf<Boolean?>(null, true, false).random(rng) else null
                RefDetail(
                    phase = CoreTaskPhase.NeedsYou,
                    needsKeyPresent = kind != null,
                    needsKind = kind,
                    needsSince = since,
                    askPendingKeyPresent = ap != null,
                    askPending = ap,
                    view = RefView(asks = chosen),
                )
            }
            1 -> RefDetail(
                phase = CoreTaskPhase.NeedsYou,
                needsKeyPresent = true,
                needsKind = null,
                needsSince = null,
                askPendingKeyPresent = true,
                askPending = false,
                ask = spec.activeAsk,
            )
            2 -> {
                val target = leaveTarget(rng)
                RefDetail(
                    phase = target.phase,
                    ask = spec.activeAsk,
                    doneAt = target.doneAt,
                    cancelledAt = target.cancelledAt,
                    failedStartSuperseded = target.superseded,
                )
            }
            3 -> RefDetail(phase = CoreTaskPhase.NeedsYou, ask = spec.activeAsk)
            else -> {
                val kind = pickNeedKind(rng, spec.viewAsks.orEmpty())
                val since = pickSince(rng, kind, spec.viewSince, spec.activeAsk)
                val ap = if (kind == "retry") listOf<Boolean?>(null, false, true).random(rng)
                else listOf<Boolean?>(null, true, false).random(rng)
                RefDetail(
                    phase = CoreTaskPhase.NeedsYou,
                    needsKeyPresent = true,
                    needsKind = kind,
                    needsSince = since,
                    askPendingKeyPresent = ap != null,
                    askPending = ap,
                    ask = if (spec.activeAsk != null && rng.nextInt(4) != 0) spec.activeAsk else null,
                )
            }
        }
    }

    private fun writeStep(state: RunState, rng: Random): Step {
        val spec = state.spec
        return when {
            spec.doneAt != null || spec.cancelledAt != null ->
                WriteStep(RefWrite(title = "written", doneAt = FAILED_AT), "write-close")
            rng.nextInt(3) != 0 -> WriteStep(RefWrite(title = "written"), "write-plain")
            rng.nextBoolean() -> WriteStep(RefWrite(title = "closed", doneAt = FAILED_AT), "write-close")
            else -> WriteStep(RefWrite(title = "cancelled", cancelledAt = FAILED_AT), "write-cancel")
        }
    }

    private fun needsWire(state: RunState, rng: Random): NarrowStep {
        val kind = pickNeedKind(rng, state.spec.viewAsks.orEmpty())
        val since = pickSince(rng, kind, state.spec.viewSince, state.spec.activeAsk)
        val ap = if (kind == "retry") listOf<Boolean?>(null, false, true).random(rng)
        else listOf<Boolean?>(null, true, false).random(rng)
        return NarrowStep(RefWire(CoreTaskPhase.NeedsYou, kind, since, ap))
    }

    private fun reverseRecoveryStep(state: RunState, rng: Random): ReverseRecoveryStep {
        val kind = state.spec.needsKind ?: pickNeedKind(rng, state.spec.viewAsks.orEmpty())
        val ap = if (kind == "retry") listOf<Boolean?>(null, false).random(rng)
        else listOf<Boolean?>(null, false).random(rng)
        val wire = RefWire(CoreTaskPhase.NeedsYou, kind, FRESH_ROUND, ap)
        val asks = when (kind) {
            "retry" -> listOf(parentRetry(FRESH_ROUND), stepRetry("s1", FRESH_ROUND))
            "decision" -> listOf(parentDecision(FRESH_ROUND), stepDecision("s1", FRESH_ROUND))
            "plan", "question", "permission" -> listOf(parentRun(FRESH_ROUND, kind), stepDecision("s1", FRESH_ROUND))
            else -> listOf(stepDecision("s1", FRESH_ROUND), stepRetry("s2", FRESH_ROUND))
        }
        val detail = RefDetail(
            phase = CoreTaskPhase.NeedsYou,
            needsKeyPresent = true,
            needsKind = kind,
            needsSince = FRESH_ROUND,
            view = RefView(asks = asks, since = FRESH_ROUND),
        )
        return ReverseRecoveryStep(wire, detail)
    }

    private fun nextStep(state: RunState, rng: Random): Step {
        val spec = state.spec
        val modern = state.mode == HubMode.MODERN
        val roll = rng.nextInt(100)
        val inNeedsYou = spec.phase == CoreTaskPhase.NeedsYou ||
            (spec.phase == null && spec.viewPhase == TodoPhase.NeedsYou)
        if (inNeedsYou) {
            if (!modern) {
                return when {
                    roll < 34 -> NarrowStep(RefWire(CoreTaskPhase.NeedsYou))
                    roll < 52 -> NarrowStep(leaveWire(leaveTarget(rng)))
                    roll < 72 -> DetailStep(legacyDetail(state, rng), "detail-legacy")
                    roll < 86 -> writeStep(state, rng)
                    else -> if (state.lastNarrow == null) writeStep(state, rng) else RepeatStep
                }
            }
            if (spec.viewAsks.orEmpty().any { it.refRetry() && it.kind.isEmpty() } && rng.nextBoolean()) {
                return needsWire(state, rng)
            }
            return when {
                roll < 18 -> NarrowStep(RefWire(CoreTaskPhase.NeedsYou))
                roll < 42 -> needsWire(state, rng)
                roll < 56 -> {
                    val target = leaveTarget(rng)
                    val ap = if (target.phase == CoreTaskPhase.PendingReview && rng.nextBoolean()) true else null
                    NarrowStep(leaveWire(target, ap))
                }
                roll < 63 -> NarrowStep(RefWire(CoreTaskPhase.NeedsYou, askPending = false))
                roll < 69 -> NarrowStep(RefWire(CoreTaskPhase.NeedsYou, askPending = true))
                roll < 84 -> DetailStep(modernDetail(state, rng), "detail-modern")
                roll < 92 -> writeStep(state, rng)
                else -> if (state.lastNarrow == null) writeStep(state, rng) else RepeatStep
            }
        }
        return when {
            roll < 42 -> if (modern) needsWire(state, rng) else NarrowStep(RefWire(CoreTaskPhase.NeedsYou))
            roll < 56 -> NarrowStep(leaveWire(leaveTarget(rng)))
            roll < 74 -> DetailStep(if (modern) modernDetail(state, rng) else legacyDetail(state, rng), "detail-return")
            roll < 88 -> writeStep(state, rng)
            else -> if (state.lastNarrow == null) writeStep(state, rng) else RepeatStep
        }
    }

    private fun fail(ctx: String, detail: String): Nothing =
        throw AssertionError("seed=0x${SEED.toString(16)} $ctx: $detail")

    private fun checkNarrow(ctx: String, before: SpecState, wire: RefWire, merged: Todo, counters: Counters) {
        val needsYou = wire.phase == CoreTaskPhase.NeedsYou
        val summaryNeeds = wire.needsKind?.takeIf { it.isNotBlank() }
        val unknownOmission = specPreservedOmission(before, wire, before.askPending != null)
        val closed = refPhaseValue(wire.phase) == TodoPhase.Done
        val cancelled = wire.phase == CoreTaskPhase.Cancelled || wire.cancelledAt != null
        val superseded = wire.failedStartSuperseded == true
        val beforeAsks = before.viewAsks.orEmpty()
        if (unknownOmission) {
            if (merged.view?.asks != before.viewAsks) {
                fail(ctx, "ambiguous omission dropped asks actual=${merged.view?.asks} expected=${before.viewAsks}")
            }
            val failedReason = merged.view?.reason == TodoReason.FailedStart
            val failedLine = merged.view?.line?.key == TodoLineKey.FailedStart.raw
            if (failedReason != before.failedStartActive || failedLine != before.failedStartActive ||
                merged.failedStartSuperseded != before.failedStartSuperseded
            ) {
                fail(ctx, "ambiguous omission cleared failed-start state")
            }
            if (before.needsKind == null && before.askPending == null && beforeAsks.isNotEmpty()) {
                counters.legacyAmbiguousNarrow++
            }
        }
        if (closed || cancelled || superseded) {
            if (merged.view?.asks != null) fail(ctx, "terminal phase kept asks ${merged.view?.asks}")
            counters.closeCancelSupersede++
            countPhaseExit(wire.phase, wire.cancelledAt, wire.failedStartSuperseded, counters)
            return
        }
        if (!needsYou) {
            counters.phaseLeaveNarrow++
            countPhaseExit(wire.phase, wire.cancelledAt, wire.failedStartSuperseded, counters)
            if (before.needsKind == "retry") {
                if (merged.view?.asks.orEmpty().any { it.refStep() || it.refRetry() || it.refDecisionLike() }) {
                    fail(ctx, "leaving NeedsYou kept withdrawn asks ${merged.view?.asks}")
                }
            } else if (merged.view?.asks != null) {
                fail(ctx, "leaving NeedsYou kept asks ${merged.view?.asks}")
            }
            return
        }
        if (wire.askPending == false && summaryNeeds == null) {
            if (merged.view?.asks != null) fail(ctx, "explicit ask_pending=false kept asks ${merged.view?.asks}")
            counters.authoritativeNarrowWithdrawal++
        }
        if (summaryNeeds == null && wire.askPending == null && !unknownOmission &&
            (before.askPending != null || before.needsKind != null)
        ) {
            if (merged.view?.asks != null) fail(ctx, "authoritative needs omission kept asks ${merged.view?.asks}")
            counters.authoritativeNarrowWithdrawal++
        }
        if (summaryNeeds != null) {
            val after = merged.view?.asks.orEmpty()
            val steps = beforeAsks.filter { it.refStep() }
            if (!after.containsAll(steps)) fail(ctx, "leading need dropped step asks $steps from $after")
            if (steps.isNotEmpty()) counters.stepAskRetained++
            if (steps.size > 1) counters.multipleStepAsks++
            if (steps.any { it.refBlocked() }) counters.blockedStepRetained++
            if (summaryNeeds == "retry") {
                val retries = beforeAsks.filter { it.refRetry() }
                if (!after.containsAll(retries)) fail(ctx, "retry lead dropped retry asks $retries from $after")
                if (wire.askPending == false) counters.retryWithAskPendingFalse++
            }
            if (before.needsKind != null && before.needsKind != summaryNeeds) counters.leadingNeedSwitch++
            if (beforeAsks.any { it.refRetry() && it.kind.isEmpty() }) counters.idOnlyRetryAsk++
        }
    }

    private fun applyNarrow(state: RunState, wire: RefWire, ctx: String, counters: Counters): RunState {
        val before = state.spec
        val needsYou = wire.phase == CoreTaskPhase.NeedsYou
        val summaryNeeds = wire.needsKind?.takeIf { it.isNotBlank() }
        val confirmed = listOfNotNull(parseTime(before.viewSince), before.activeAsk?.askedAt?.let(::parseTime)).maxOrNull()
        val wireSince = parseTime(wire.needsSince)
        val unrefreshed = needsYou && summaryNeeds != null && wire.askPending != true && before.activeAsk == null &&
            wireSince != null && (confirmed == null || wireSince.isAfter(confirmed))
        val predictedBefore = specNeedsBoundedDetail(before, wire)
        val actualBefore = wire.toWire().needsBoundedDetail(state.actual, detailed = true)
        if (actualBefore != predictedBefore) {
            fail(ctx, "needsBoundedDetail before merge actual=$actualBefore predicted=$predictedBefore")
        }
        if (unrefreshed && !actualBefore) fail(ctx, "unrefreshed round did not request bounded detail")
        val merged = wire.toWire().mergeInto(state.actual, OWNER)
        val expected = specMergeInto(before, wire)
        assertSpecMatches(ctx, merged, expected, wire)
        checkNarrow(ctx, before, wire, merged, counters)
        if (unrefreshed) {
            counters.unrefreshedPending++
            if (!wire.toWire().needsBoundedDetail(merged, detailed = true)) {
                fail(ctx, "unrefreshed round stopped retrying after failed enrichment")
            }
        }
        var nextUnrefreshed = if (unrefreshed) wire else state.unrefreshed
        if (!unrefreshed && nextUnrefreshed != null) {
            val unknown = specPreservedOmission(before, wire, before.askPending != null)
            val withdrawal = !needsYou || (wire.askPending == false && summaryNeeds == null) ||
                (summaryNeeds == null && wire.askPending == null && !unknown &&
                    (before.askPending != null || before.needsKind != null))
            if (withdrawal) {
                if (wire.askPending != true && wire.toWire().needsBoundedDetail(merged, detailed = true)) {
                    fail(ctx, "withdrawn need kept bounded detail pending")
                }
                counters.unrefreshedWithdrawn++
                nextUnrefreshed = null
            }
        }
        counters.mergeApplications++
        return state.copy(spec = expected, actual = merged, lastNarrow = wire, unrefreshed = nextUnrefreshed)
    }

    private fun applyDetail(state: RunState, detail: RefDetail, ctx: String, counters: Counters): RunState {
        val before = state.spec
        val summaryWire = RefWire(
            phase = detail.phase,
            needsKind = detail.needsKind,
            needsSince = detail.needsSince,
            askPending = if (detail.askPendingKeyPresent) detail.askPending else null,
            doneAt = detail.doneAt,
            cancelledAt = detail.cancelledAt,
            failedStartSuperseded = detail.failedStartSuperseded,
            hasViewPayload = detail.view != null,
        )
        val predictedBefore = specNeedsBoundedDetail(before, summaryWire)
        val actualBefore = summaryWire.toWire().needsBoundedDetail(state.actual, detailed = true)
        if (actualBefore != predictedBefore) {
            fail(ctx, "detail poll needsBoundedDetail actual=$actualBefore predicted=$predictedBefore")
        }
        val merged = requireNotNull(mergeCoreTaskDetail(state.actual, detail.toRaw(), OWNER)) { "$ctx: detail returned null" }
        val expected = specMergeDetail(before, detail)
        assertSpecMatches(ctx, merged, expected, summaryWire)
        val observedAskPending = detail.askPendingKeyPresent || before.askPending == true ||
            (before.askPending == false && before.needsKind != null)
        var decodedNeedsKind = if (detail.needsKeyPresent) detail.needsKind else null
        if (detail.ask != null && !detail.needsKeyPresent && before.needsKind != null) decodedNeedsKind = before.needsKind
        val previousKind = before.needsKind
        val detailKind = detail.needsKind?.takeIf { it.isNotBlank() } ?: decodedNeedsKind?.takeIf { it.isNotBlank() }
        val detailAuthoritative = detail.needsKeyPresent || detail.askPendingKeyPresent ||
            observedAskPending || previousKind != null
        val beforeAsks = before.viewAsks.orEmpty()
        val needsYou = detail.phase == CoreTaskPhase.NeedsYou
        if (!needsYou) {
            counters.phaseLeaveDetail++
            countPhaseExit(detail.phase, detail.cancelledAt, detail.failedStartSuperseded, counters)
            if (before.coreProjection) {
                if (merged.view?.asks != null) fail(ctx, "Core projection detail leave kept asks ${merged.view?.asks}")
            } else {
                counters.nonCoreLegacyDetailKeeps++
                val surviving = merged.view?.asks.orEmpty()
                if (surviving.any { it.refStep() || it.refBlocked() || it.id.startsWith("todo:decision@") }) {
                    fail(ctx, "legacy detail leave kept withdrawn asks $surviving")
                }
                if (detail.phase != CoreTaskPhase.Idle && surviving.any { it.refRetry() }) {
                    fail(ctx, "legacy detail leave kept retry asks $surviving")
                }
            }
            if (state.unrefreshed != null && summaryWire.askPending != true) {
                if (summaryWire.toWire().needsBoundedDetail(merged, detailed = true)) {
                    fail(ctx, "pending round survived detail leave")
                }
                counters.unrefreshedWithdrawn++
            }
            counters.mergeApplications++
            return state.copy(spec = expected, actual = merged, unrefreshed = null)
        }
        if (detail.view != null) {
            counters.detailWithView++
            val chosen = detail.view.asks.orEmpty()
            val surviving = merged.view?.asks.orEmpty()
            if (!chosen.containsAll(surviving)) fail(ctx, "view replacement kept withdrawn asks $surviving not in $chosen")
            counters.authoritativeViewReplace++
        } else {
            counters.detailWithoutView++
        }
        if (detailKind == null && detail.view == null) {
            if (!detailAuthoritative) {
                val expectedKept = if (before.coreProjection) {
                    beforeAsks.filter { ask ->
                        refKeptByDetail(ask, detail.phase, null, null, previousKind, detail.ask, false)
                    }.takeIf { it.isNotEmpty() }
                } else {
                    before.viewAsks
                }
                if (merged.view?.asks != expectedKept) {
                    fail(ctx, "ambiguous detail omission dropped asks actual=${merged.view?.asks} expected=$expectedKept")
                }
                if (beforeAsks.isNotEmpty()) counters.legacyAmbiguousDetail++
            } else {
                val surviving = merged.view?.asks.orEmpty()
                if (surviving.any { it.refStep() || it.refRetry() || it.refParentRun() }) {
                    fail(ctx, "authoritative detail omission kept view-level asks $surviving")
                }
                if (surviving.any { !refSameRound(it, detail.ask) }) {
                    fail(ctx, "authoritative detail omission kept stale parent ask $surviving")
                }
                if (detail.askPendingKeyPresent && detail.askPending == false && merged.view?.asks != null) {
                    fail(ctx, "explicit ask_pending=false detail kept asks ${merged.view?.asks}")
                }
                counters.authoritativeDetailWithdrawal++
            }
        }
        if (detail.needsKind != null) {
            val kind = detailKind ?: detail.needsKind
            if (detail.view == null) {
                val surviving = merged.view?.asks.orEmpty()
                val steps = beforeAsks.filter { it.refStep() }
                if (!surviving.containsAll(steps)) fail(ctx, "detail leading need dropped step asks $steps from $surviving")
                if (steps.isNotEmpty()) counters.stepAskRetained++
                if (kind == "retry") {
                    val retries = beforeAsks.filter { it.refRetry() }
                    if (!surviving.containsAll(retries)) {
                        fail(ctx, "retry detail need dropped retry asks $retries from $surviving")
                    }
                    if (detail.askPendingKeyPresent && detail.askPending == false) counters.retryWithAskPendingFalse++
                }
            }
            if (previousKind != null && previousKind != kind) counters.leadingNeedSwitch++
        }
        var nextUnrefreshed = state.unrefreshed
        if (nextUnrefreshed != null && summaryWire.askPending != true) {
            if (detailKind != null && detailKind == nextUnrefreshed.needsKind &&
                detail.needsSince == nextUnrefreshed.needsSince && detail.askPending != true
            ) {
                val pending = nextUnrefreshed.toWire().needsBoundedDetail(merged, detailed = true)
                val predicted = specNeedsBoundedDetail(expected, nextUnrefreshed)
                if (pending != predicted) {
                    fail(ctx, "unrefreshed prediction actual=$pending predicted=$predicted")
                }
                if (!pending) {
                    counters.unrefreshedResolved++
                    nextUnrefreshed = null
                }
            } else if (detail.needsKind == null && detailAuthoritative &&
                merged.needs == null && merged.ask == null
            ) {
                if (summaryWire.toWire().needsBoundedDetail(merged, detailed = true)) {
                    fail(ctx, "authoritative detail withdrawal kept pending round")
                }
                counters.unrefreshedWithdrawn++
                nextUnrefreshed = null
            }
        }
        counters.mergeApplications++
        return state.copy(spec = expected, actual = merged, unrefreshed = nextUnrefreshed)
    }

    private fun applyWrite(state: RunState, write: RefWrite, ctx: String, counters: Counters): RunState {
        val before = state.spec
        val beforeStartError = state.actual.startError
        val merged = mergeTodoWrite(state.actual, write.toRaw(), TASK_ID, OWNER)
        val expected = specMergeWrite(before, write)
        assertSpecMatches(ctx, merged, expected, state.lastNarrow)
        counters.writeReceipts++
        if (write.doneAt != null || write.cancelledAt != null) {
            if (merged.view?.asks != null) fail(ctx, "write close kept asks ${merged.view?.asks}")
            if (merged.needs != null) fail(ctx, "write close kept needs ${merged.needs}")
        } else if (before.doneAt == null && before.cancelledAt == null) {
            if (merged.view?.asks != before.viewAsks) fail(ctx, "plain write dropped asks")
            if (merged.needs?.kind?.raw != before.needsKind) fail(ctx, "plain write dropped needs")
            if (merged.startError != beforeStartError) fail(ctx, "plain write dropped startError")
        }
        counters.mergeApplications++
        return state.copy(spec = expected, actual = merged)
    }

    private fun applyRepeat(state: RunState, ctx: String, counters: Counters): RunState {
        val wire = state.lastNarrow ?: return state
        val w = wire.toWire()
        val once = w.mergeInto(state.actual, OWNER)
        val specOnce = specMergeInto(state.spec, wire)
        assertSpecMatches("$ctx.repeat-once", once, specOnce, wire)
        val twice = w.mergeInto(once, OWNER)
        val specTwice = specMergeInto(specOnce, wire)
        assertSpecMatches("$ctx.repeat-twice", twice, specTwice, wire)
        if (twice.ask != once.ask || twice.askPending != once.askPending ||
            twice.needs != once.needs || twice.view?.asks != once.view?.asks
        ) {
            fail(ctx, "repeated narrow poll not idempotent once=$once twice=$twice")
        }
        counters.idempotentRepeats++
        counters.repeatApplications += 2
        counters.mergeApplications += 2
        return state.copy(spec = specTwice, actual = twice)
    }

    private fun applyReverse(state: RunState, step: ReverseRecoveryStep, ctx: String, counters: Counters): RunState {
        val afterNarrow = applyNarrow(state, step.wire, "$ctx.reverse-narrow", counters)
        val afterDetail = applyDetail(afterNarrow, step.detail, "$ctx.reverse-detail", counters)
        if (specNeedsBoundedDetail(afterDetail.spec, step.wire) ||
            step.wire.toWire().needsBoundedDetail(afterDetail.actual, detailed = true)
        ) {
            fail(ctx, "reverse recovery did not settle to zero spin")
        }
        return afterDetail.copy(mode = HubMode.MODERN)
    }

    private fun applyStep(state: RunState, step: Step, ctx: String, counters: Counters): RunState = when (step) {
        is NarrowStep -> applyNarrow(state, step.wire, ctx, counters)
        is DetailStep -> applyDetail(state, step.detail, ctx, counters)
        is WriteStep -> applyWrite(state, step.write, ctx, counters)
        RepeatStep -> applyRepeat(state, ctx, counters)
        is ReverseRecoveryStep -> applyReverse(state, step, ctx, counters)
    }

    @Test fun boundedSeededMixedHubStateMachine() {
        val rng = Random(SEED)
        val counters = Counters()
        for (seq in 0 until 280) {
            counters.sequences++
            var state = initialScenario(rng, seq)
            val initialAsks = state.spec.viewAsks.orEmpty()
            if (state.spec.activeAsk != null) counters.activeParentDecision++
            if (initialAsks.any { it.id.startsWith("todo:decision@") && it.refBlocked() }) counters.blockedParentDecision++
            if (initialAsks.count { it.refStep() } > 1) counters.multipleStepAsks++
            assertSpecMatches("seq=$seq init", state.actual, state.spec)
            val steps = 12 + (seq % 9)
            val trace = mutableListOf<String>()
            for (stepIndex in 0 until steps) {
                if (state.mode == HubMode.MIXED && rng.nextInt(5) == 0) {
                    state = state.copy(mode = HubMode.MODERN)
                    counters.mixedRollover++
                    trace += "rollover"
                }
                if (state.mode == HubMode.MODERN && rng.nextInt(9) == 0) {
                    state = state.copy(mode = HubMode.DOWNGRADED)
                    counters.reverseDowngrades++
                    trace += "downgrade"
                }
                val step = if (state.mode == HubMode.DOWNGRADED && rng.nextInt(2) == 0) {
                    reverseRecoveryStep(state, rng)
                } else {
                    nextStep(state, rng)
                }
                trace += step.label
                val ctx = "seq=$seq step=$stepIndex trace=${trace.joinToString(" -> ")}"
                state = applyStep(state, step, ctx, counters)
                if (step is ReverseRecoveryStep) counters.reverseAlternationRecoveries++
                counters.steps++
            }
        }
        assertTrue("sequences >= 250", counters.sequences >= 250)
        assertTrue("reverse downgrade", counters.reverseDowngrades > 0)
        assertTrue("reverse alternation recovery", counters.reverseAlternationRecoveries > 0)
        assertTrue("legacy ambiguous narrow omission", counters.legacyAmbiguousNarrow > 0)
        assertTrue("legacy ambiguous detail omission", counters.legacyAmbiguousDetail > 0)
        assertTrue("authoritative narrow withdrawal", counters.authoritativeNarrowWithdrawal > 0)
        assertTrue("authoritative detail withdrawal", counters.authoritativeDetailWithdrawal > 0)
        assertTrue("authoritative view replacement", counters.authoritativeViewReplace > 0)
        assertTrue("phase leave narrow", counters.phaseLeaveNarrow > 0)
        assertTrue("phase leave detail", counters.phaseLeaveDetail > 0)
        assertTrue("leave Working", counters.leaveWorking > 0)
        assertTrue("leave Waiting", counters.leaveWaiting > 0)
        assertTrue("leave PendingReview", counters.leavePendingReview > 0)
        assertTrue("leave Idle", counters.leaveIdle > 0)
        assertTrue("leave Done", counters.leaveDone > 0)
        assertTrue("leave Cancelled", counters.leaveCancelled > 0)
        assertTrue("leave Superseded", counters.leaveSuperseded > 0)
        assertTrue("close/cancel/supersede", counters.closeCancelSupersede > 0)
        assertTrue("leading need switch", counters.leadingNeedSwitch > 0)
        assertTrue("retry ask_pending=false", counters.retryWithAskPendingFalse > 0)
        assertTrue("step ask retained", counters.stepAskRetained > 0)
        assertTrue("blocked step ask retained", counters.blockedStepRetained > 0)
        assertTrue("multiple step asks", counters.multipleStepAsks > 0)
        assertTrue("id-only retry ask", counters.idOnlyRetryAsk > 0)
        assertTrue("unrefreshed pending", counters.unrefreshedPending > 0)
        assertTrue("unrefreshed resolved", counters.unrefreshedResolved > 0)
        assertTrue("unrefreshed withdrawn", counters.unrefreshedWithdrawn > 0)
        assertTrue("idempotent repeats", counters.idempotentRepeats > 0)
        assertTrue("write receipts", counters.writeReceipts > 0)
        assertTrue("detail with view", counters.detailWithView > 0)
        assertTrue("detail without view", counters.detailWithoutView > 0)
        assertTrue("mixed rollover", counters.mixedRollover > 0)
        assertTrue("active parent decision", counters.activeParentDecision > 0)
        assertTrue("blocked parent decision", counters.blockedParentDecision > 0)
        assertTrue("non-Core legacy detail compatibility", counters.nonCoreLegacyDetailKeeps > 0)
        // Each repeat applies the same wire twice and each reverse step folds a narrow plus a detail.
        assertTrue(
            "merge applications match steps plus repeats plus reverse recoveries",
            counters.mergeApplications == counters.steps + counters.idempotentRepeats + counters.reverseAlternationRecoveries,
        )
        println(
            "state-machine seed=0x${SEED.toString(16)} sequences=${counters.sequences} " +
                "steps=${counters.steps} mergeApplications=${counters.mergeApplications} " +
                "repeats=${counters.idempotentRepeats} reverseRecoveries=${counters.reverseAlternationRecoveries} " +
                "ambiguousNarrow=${counters.legacyAmbiguousNarrow} ambiguousDetail=${counters.legacyAmbiguousDetail} " +
                "viewReplace=${counters.authoritativeViewReplace} unrefreshed=${counters.unrefreshedPending}",
        )
    }

    @Test fun witnessModernDowngradeToLegacyOmissionRecoversOnModernReturn() {
        val t0 = "2026-12-30T08:00:00Z"
        val asks = listOf(parentRetry(t0), stepRetry("s1", t0))
        fun modernRow() = Todo(
            id = TASK_ID,
            title = TASK_TITLE,
            origin = OWNER,
            directionId = OWNER,
            effectiveDirectionId = OWNER,
            updatedAt = UPDATED,
            phase = CoreTaskPhase.NeedsYou,
            askPending = false,
            needs = CoreTaskNeeds(CoreTaskNeedsKind.Retry, t0),
            view = TodoSummary(
                phase = TodoPhase.NeedsYou,
                section = TodoListSection.NeedsYou,
                reason = TodoReason.FailedStart,
                line = TodoLine(key = TodoLineKey.FailedStart.raw),
                since = t0,
                asks = asks,
            ),
        )
        val modernWire = CoreTaskRowWire(
            id = TASK_ID,
            title = TASK_TITLE,
            phase = CoreTaskPhase.NeedsYou,
            updatedAt = UPDATED,
            needs = CoreTaskNeedsWire(kind = "retry", since = t0),
            origin = OWNER,
        )
        val legacyNarrow = CoreTaskRowWire(
            id = TASK_ID,
            title = TASK_TITLE,
            phase = CoreTaskPhase.NeedsYou,
            updatedAt = UPDATED,
            origin = OWNER,
        )
        val viewDetail = RefDetail(
            phase = CoreTaskPhase.NeedsYou,
            needsKeyPresent = true,
            needsKind = "retry",
            needsSince = t0,
            view = RefView(asks = asks, since = t0),
        ).toRaw()
        val legacyDetail = RefDetail(phase = CoreTaskPhase.NeedsYou).toRaw()
        val coreDetail = RefDetail(
            phase = CoreTaskPhase.NeedsYou,
            needsKeyPresent = true,
            needsKind = "retry",
            needsSince = t0,
        ).toRaw()

        // MODERN -> legacy narrow omission: asks, leading need and confirmed timestamp withdraw; modern return recovers.
        val downgradedNarrow = legacyNarrow.mergeInto(modernRow(), OWNER)
        assertNull(downgradedNarrow.view?.asks)
        assertNull(downgradedNarrow.needs)
        assertNull(downgradedNarrow.view?.since)
        assertTrue(modernWire.needsBoundedDetail(downgradedNarrow, detailed = true))
        val recoveredNarrow = requireNotNull(mergeCoreTaskDetail(downgradedNarrow, viewDetail, OWNER))
        assertEquals(asks, recoveredNarrow.view?.asks)
        assertEquals(t0, recoveredNarrow.view?.since)
        assertFalse(modernWire.needsBoundedDetail(recoveredNarrow, detailed = true))
        assertFalse(modernWire.needsBoundedDetail(modernWire.mergeInto(recoveredNarrow, OWNER), detailed = true))

        // MODERN -> legacy direct detail omission: same withdrawal, then one bounded recovery read and zero spin.
        val downgradedDetail = requireNotNull(mergeCoreTaskDetail(modernRow(), legacyDetail, OWNER))
        assertNull(downgradedDetail.view?.asks)
        assertNull(downgradedDetail.needs)
        assertNull(downgradedDetail.view?.since)
        assertTrue(modernWire.needsBoundedDetail(downgradedDetail, detailed = true))
        val recoveredDetail = requireNotNull(mergeCoreTaskDetail(downgradedDetail, viewDetail, OWNER))
        assertEquals(asks, recoveredDetail.view?.asks)
        assertEquals(t0, recoveredDetail.view?.since)
        assertFalse(modernWire.needsBoundedDetail(recoveredDetail, detailed = true))

        // A Core-only detail without view confirms the round timestamp and still settles to zero spin.
        assertTrue(modernWire.needsBoundedDetail(downgradedDetail, detailed = true))
        val coreRecovered = requireNotNull(mergeCoreTaskDetail(downgradedDetail, coreDetail, OWNER))
        assertNull(coreRecovered.view?.asks)
        assertEquals(t0, coreRecovered.view?.since)
        assertFalse(modernWire.needsBoundedDetail(coreRecovered, detailed = true))
        assertFalse(modernWire.needsBoundedDetail(modernWire.mergeInto(coreRecovered, OWNER), detailed = true))
    }

    private fun raw(json: String) = JsonCodec.parseToJsonElement(json).jsonObject

    @Test fun witnessLegacyAmbiguousOmissionKeepsStepRetryRunAsksAndAuthoritativeWithdrawalClears() {
        val asks = listOf(
            parentRun("2026-12-30T05:40:00Z", "plan"),
            stepDecision("s1", "2026-12-30T05:00:00Z"),
            stepDecision("s2", "2026-12-30T05:10:00Z", blocked = true),
            parentRetry(FAILED_AT),
            stepRetry("s3", STEP_FAILED_AT),
        )
        val legacy = materialize(
            SpecState(
                phase = null,
                askPending = null,
                viewAsks = asks,
                viewSince = "2026-12-30T05:00:00Z",
                itemType = "task",
            ),
        )
        val narrow = CoreTaskRowWire(id = TASK_ID, title = TASK_TITLE, phase = CoreTaskPhase.NeedsYou, updatedAt = UPDATED)
        val merged = narrow.mergeInto(legacy, OWNER)
        assertEquals(asks, merged.view?.asks)
        assertEquals("open", merged.view?.asks?.get(2)?.risk)
        assertNull(merged.needs)
        assertNull(merged.askPending)

        val detailRaw = raw(
            """{"id":"$TASK_ID","title":"$TASK_TITLE","phase":"needs_you","updated_at":"$UPDATED","origin":"$OWNER","agents":[]}""",
        )
        val detailed = requireNotNull(mergeCoreTaskDetail(merged, detailRaw, OWNER))
        assertEquals(asks, detailed.view?.asks)
        assertNull(detailed.needs)
        assertNull(detailed.askPending)

        val withdrawn = narrow.copy(askPending = false).mergeInto(detailed, OWNER)
        assertNull(withdrawn.view?.asks)
        assertNull(withdrawn.needs)

        val left = CoreTaskRowWire(
            id = TASK_ID,
            title = TASK_TITLE,
            phase = CoreTaskPhase.Working,
            updatedAt = UPDATED,
        ).mergeInto(detailed, OWNER)
        assertNull(left.view?.asks)
    }

    @Test fun witnessLegacyDetailKeepsUnsentViewWhileCoreProjectionLeavingNeedsYouClears() {
        val legacy = Todo(
            id = "t1",
            title = "old title",
            notes = "keep notes",
            updatedAt = "2026-12-22T00:00:00Z",
            ask = TodoAsk(askedAt = "2026-12-02T00:00:00Z", question = "Continue?"),
            view = TodoSummary(
                phase = TodoPhase.NeedsYou,
                section = TodoListSection.NeedsYou,
                rank = 17,
                asks = listOf(OwnerAsk(id = "ask-1", kind = "decision", home = "todo")),
            ),
        )
        val detail = raw("""{"id":"t1","title":"detail","notes":"detail notes","phase":"working","updated_at":"2026-12-22T00:00:00Z"}""")

        val kept = requireNotNull(mergeCoreTaskDetail(legacy, detail, OWNER))
        assertEquals("ask-1", kept.view?.asks?.single()?.id)
        assertEquals(17, kept.view?.rank)

        val core = legacy.copy(itemType = "task")
        val cleared = requireNotNull(mergeCoreTaskDetail(core, detail, OWNER))
        assertNull(cleared.view?.asks)

        val narrowWorking = CoreTaskRowWire(id = "t1", title = "detail", phase = CoreTaskPhase.Working, updatedAt = UPDATED)
        assertNull(narrowWorking.mergeInto(core, OWNER).view?.asks)
        assertNull(narrowWorking.mergeInto(legacy, OWNER).view?.asks)
    }

    @Test fun witnessUnrefreshedRunAndStepRoundsRetryUntilDetailSucceedsOrNeedWithdraws() {
        val updatedAt = "2026-12-30T04:00:00Z"
        val t1 = "2026-12-30T05:00:00Z"
        val t2 = "2026-12-30T06:00:00Z"
        val stepAskT1 = OwnerAsk(id = "step:s1/run:m1/s1@$t1", kind = "question", home = "run", text = "Which guide?")
        val previous = Todo(
            id = "step_retry",
            title = "Pick guide",
            origin = "dir-run",
            updatedAt = updatedAt,
            phase = CoreTaskPhase.NeedsYou,
            askPending = false,
            needs = CoreTaskNeeds(CoreTaskNeedsKind.Question, t1),
            view = TodoSummary(
                phase = TodoPhase.NeedsYou,
                section = TodoListSection.NeedsYou,
                reason = TodoReason.AgentAsks,
                since = t1,
                asks = listOf(stepAskT1),
            ),
        )
        val wireT2 = CoreTaskRowWire(
            id = "step_retry",
            title = "Pick guide",
            phase = CoreTaskPhase.NeedsYou,
            updatedAt = updatedAt,
            needs = CoreTaskNeedsWire(kind = "question", since = t2),
            origin = "dir-run",
        )
        val detailT2 = raw(
            """{"id":"step_retry","title":"Pick guide","phase":"needs_you","updated_at":"$updatedAt","needs":{"kind":"question","since":"$t2"},"origin":"dir-run","agents":[]}""",
        )
        assertTrue(wireT2.needsBoundedDetail(previous, detailed = true))
        val failed = wireT2.mergeInto(previous, OWNER)
        assertEquals(listOf(stepAskT1), failed.view?.asks)
        assertTrue(wireT2.needsBoundedDetail(failed, detailed = true))
        val detailed = requireNotNull(mergeCoreTaskDetail(failed, detailT2, OWNER))
        assertEquals(listOf(stepAskT1), detailed.view?.asks)
        assertEquals(t2, detailed.view?.since)
        assertFalse(wireT2.needsBoundedDetail(detailed, detailed = true))

        val withdrawn = wireT2.copy(askPending = false, needs = null).mergeInto(failed, OWNER)
        assertNull(withdrawn.view?.asks)
        assertFalse(wireT2.copy(askPending = false, needs = null).needsBoundedDetail(withdrawn, detailed = true))
    }

    @Test fun witnessRetryAsksSurviveAskPendingFalseAndDetailRetryWhileStepAsksSurviveVerify() {
        val parentRetryAsk = parentRetry(FAILED_AT, idOnly = true)
        val stepRetryAsk = stepRetry("s1", STEP_FAILED_AT, idOnly = true)
        val stepAsk = stepDecision("s2", "2026-12-30T05:00:00Z")
        val asks = listOf(parentRetryAsk, stepRetryAsk, stepAsk)
        val row = materialize(
            SpecState(
                modernObserved = true,
                phase = CoreTaskPhase.NeedsYou,
                needsKind = "retry",
                needsSince = FAILED_AT,
                askPending = false,
                viewAsks = asks,
                viewSince = FAILED_AT,
                failedStartActive = true,
                failedStartSuperseded = false,
                itemType = "task",
            ),
        )
        val retryWire = CoreTaskRowWire(
            id = TASK_ID,
            title = TASK_TITLE,
            phase = CoreTaskPhase.NeedsYou,
            updatedAt = UPDATED,
            askPending = false,
            needs = CoreTaskNeedsWire(kind = "retry", since = FAILED_AT),
            origin = OWNER,
        )
        val narrow = retryWire.mergeInto(row, OWNER)
        assertEquals(asks, narrow.view?.asks)
        assertEquals("safe", narrow.view?.asks?.first()?.risk)

        val detailRaw = raw(
            """{"id":"$TASK_ID","title":"$TASK_TITLE","phase":"needs_you","updated_at":"$UPDATED","needs":{"kind":"retry","since":"$FAILED_AT"},"origin":"$OWNER","agents":[]}""",
        )
        val detailed = requireNotNull(mergeCoreTaskDetail(narrow, detailRaw, OWNER))
        assertEquals(asks, detailed.view?.asks)
        assertEquals("open", detailed.view?.asks?.last()?.risk)

        val verify = retryWire.copy(needs = CoreTaskNeedsWire(kind = "verify", since = "2026-12-30T07:00:00Z"))
            .mergeInto(detailed, OWNER)
        assertEquals(listOf(stepRetryAsk, stepAsk), verify.view?.asks)
        assertEquals("open", verify.view?.asks?.first()?.risk)
    }

    @Test fun witnessAmbiguousOmissionPreservesFailedStartStateAndWithdrawalClears() {
        val parentRetryAsk = parentRetry(FAILED_AT)
        val stepRetryAsk = stepRetry("s1", STEP_FAILED_AT)
        val row = materialize(
            SpecState(
                phase = CoreTaskPhase.NeedsYou,
                askPending = null,
                viewAsks = listOf(parentRetryAsk, stepRetryAsk),
                viewSince = FAILED_AT,
                failedStartActive = true,
                failedStartSuperseded = false,
                doneAt = FAILED_AT,
                itemType = "task",
            ),
        )
        val narrow = CoreTaskRowWire(id = TASK_ID, title = TASK_TITLE, phase = CoreTaskPhase.NeedsYou, updatedAt = UPDATED)
        val merged = narrow.mergeInto(row, OWNER)
        assertEquals(listOf(parentRetryAsk, stepRetryAsk), merged.view?.asks)
        assertEquals("Codex paused on Hooks need review", merged.startError)
        assertEquals(false, merged.failedStartSuperseded)
        assertEquals(TodoReason.FailedStart, merged.view?.reason)
        assertEquals(TodoLineKey.FailedStart.raw, merged.view?.line?.key)

        val detailRaw = raw(
            """{"id":"$TASK_ID","title":"$TASK_TITLE","phase":"needs_you","updated_at":"$UPDATED","origin":"$OWNER","agents":[]}""",
        )
        val detailed = requireNotNull(mergeCoreTaskDetail(merged, detailRaw, OWNER))
        assertEquals(listOf(parentRetryAsk, stepRetryAsk), detailed.view?.asks)
        assertEquals(TodoReason.FailedStart, detailed.view?.reason)
        assertEquals(TodoLineKey.FailedStart.raw, detailed.view?.line?.key)

        val withdrawn = narrow.copy(askPending = false).mergeInto(detailed, OWNER)
        assertNull(withdrawn.view?.asks)
        assertNull(withdrawn.startError)
        assertEquals(TodoReason.Unknown(""), withdrawn.view?.reason)
        assertNull(withdrawn.view?.line)
    }

    @Test fun witnessDetailWithoutAskConfirmsParentDecisionWithdrawalButKeepsStepAsks() {
        val round = "2026-12-30T06:20:00Z"
        val stepRound = "2026-12-30T05:00:00Z"
        val parentAsk = parentDecision(round)
        val stepAsk = stepDecision("s1", stepRound)
        val row = materialize(
            SpecState(
                phase = CoreTaskPhase.NeedsYou,
                askPending = null,
                activeAsk = decisionAsk(round),
                viewAsks = listOf(parentAsk, stepAsk),
                viewSince = round,
                itemType = "task",
            ),
        )
        val narrow = CoreTaskRowWire(id = TASK_ID, title = TASK_TITLE, phase = CoreTaskPhase.NeedsYou, updatedAt = UPDATED)
        val merged = narrow.mergeInto(row, OWNER)
        assertEquals(listOf(parentAsk, stepAsk), merged.view?.asks)

        val omitRaw = raw(
            """{"id":"$TASK_ID","title":"$TASK_TITLE","phase":"needs_you","updated_at":"$UPDATED","origin":"$OWNER","agents":[]}""",
        )
        val confirmedGone = requireNotNull(mergeCoreTaskDetail(merged, omitRaw, OWNER))
        assertEquals(listOf(stepAsk), confirmedGone.view?.asks)
        assertNull(confirmedGone.ask)

        val withAskRaw = raw(
            """{"id":"$TASK_ID","title":"$TASK_TITLE","phase":"needs_you","updated_at":"$UPDATED","origin":"$OWNER","agents":[],"ask":{"outcome":"decide","verdict":"Choose","asked_at":"$round","question":"Continue?"}}""",
        )
        val confirmedOpen = requireNotNull(mergeCoreTaskDetail(merged, withAskRaw, OWNER))
        assertEquals(listOf(parentAsk, stepAsk), confirmedOpen.view?.asks)
        assertEquals("open", confirmedOpen.view?.asks?.first()?.risk)
    }
}

private fun putAsk(out: kotlinx.serialization.json.JsonObjectBuilder, ask: TodoAsk) {
    ask.outcome?.let { out.put("outcome", it) }
    out.put("verdict", ask.verdict)
    out.put("asked_at", ask.askedAt)
    ask.question?.let { out.put("question", it) }
    ask.delivery?.let { out.put("delivery", it) }
    ask.chosen?.let { out.put("chosen", it) }
}

private fun putOwnerAsk(out: kotlinx.serialization.json.JsonObjectBuilder, ask: OwnerAsk) {
    out.put("id", ask.id)
    out.put("kind", ask.kind)
    out.put("home", ask.home)
    ask.round?.let { out.put("round", it) }
    ask.text?.let { out.put("text", it) }
    ask.delivery?.let { out.put("delivery", it) }
    ask.chosen?.let { out.put("chosen", it) }
    ask.risk?.let { out.put("risk", it) }
}
