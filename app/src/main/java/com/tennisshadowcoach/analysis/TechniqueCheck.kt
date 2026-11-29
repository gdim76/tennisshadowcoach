package com.tennisshadowcoach.analysis

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Tolerances of the comparison with the reference template (M5).  A correction fires only when the
 * user's value is outside the reference range by more than the tolerance.
 *
 * Measured on the owner's 124 swings (data/scripts/compare_with_reference.py): his knees at the
 * unit turn are 8–18° straighter than the reference and the elbow 0.06–0.24 torso lengths lower.
 * The share of swings with a correction falls smoothly with the tolerance (knees: 74% at 10°, 30% at
 * 15°, 2% at 20°; elbow: 51% at 0.15, 27% at 0.2), so there is no natural boundary.  The owner is
 * learning and is not the reference (decision 28.11.2026): the tolerances stay close to the
 * reference instead of being fitted to his swings; only one correction is said per swing, the
 * earliest in the chain, so the next one comes up once the first is fixed.
 * (The elbow figures were measured at the unit-turn frame; the rule now uses the highest elbow
 * over the takeback, see [TechniqueCheck.elbowTakeback]: 37% of 151 swings at 0.15.)
 * Keep them in sync with RULES in compare_with_reference.py.
 */
data class TechniqueConfig(
    val kneeToleranceDegrees: Float = 10f,
    val trunkLeanToleranceDegrees: Float = 10f,
    /**
     * 0.1, not 0.15 (29.11.2026): on the owner's labelled swings from four live sessions the highest
     * elbow is -0.19 or higher when he holds it up and -0.28 or lower when he lowers it; with 0.15
     * (threshold -0.32) lowered elbows at -0.28..-0.30 went unnoticed.  0.1 gives -0.27, in the gap.
     */
    val elbowHeightToleranceTorso: Float = 0.1f,
    /** The unit turn may begin before the segmentation window starts. */
    val turnSearchBeforeStartSeconds: Float = 1f,
    val visibilityThreshold: Float = 0.5f,
    /**
     * The leading arm needs less: in a half-turned view the elbow's visibility hovers around 0.5
     * even when it is clearly visible (live test 29.11.2026: 0.33-0.6 on a lowered elbow, which then
     * went unmeasured).  0.3 as in FramingCheck; an elbow hidden behind the trunk stays below it.
     */
    val elbowVisibilityThreshold: Float = 0.3f
)

/** A 3D direction or offset in MediaPipe world axes (y points down). */
data class Direction(val x: Float, val y: Float, val z: Float) {
    fun dot(other: Direction) = x * other.x + y * other.y + z * other.z
    fun length() = sqrt(dot(this))

    companion object {
        /** World vertical, pointing up. */
        val WORLD_UP = Direction(0f, -1f, 0f)
    }
}

/** Features of one frame used by the comparison; null where the needed landmarks are not visible. */
data class TechniqueFrame(
    /** The smaller of the two 3D knee angles: robust to MediaPipe swapping the legs between views. */
    val mostBentKnee: Float?,
    /** Trunk lean against the vertical in use (world vertical until [relativeTo] is applied). */
    val trunkLean: Float?,
    /** Leading elbow above the leading shoulder along the vertical in use, torso lengths (negative = below). */
    val elbowHeight: Float?,
    /** Unit hips-to-shoulders direction, for re-measuring against the body's own vertical. */
    val trunk: Direction? = null,
    /** (leading elbow - leading shoulder) / torso length. */
    val elbowOffset: Direction? = null
) {
    /**
     * Lean and elbow height against [up] instead of the world vertical.  MediaPipe world axes follow
     * the camera, so a phone tilted on its tripod tilts the world vertical (live test 28.11.2026:
     * 15° of forward "lean" for a whole session).  Frames without the raw vectors stay as they are.
     */
    fun relativeTo(up: Direction?): TechniqueFrame {
        if (up == null) return this
        return copy(
            trunkLean = trunk?.let { Math.toDegrees(acos(abs(it.dot(up)).coerceIn(0f, 1f).toDouble())).toFloat() } ?: trunkLean,
            elbowHeight = elbowOffset?.dot(up) ?: elbowHeight
        )
    }
}

/** Measured phase frames of one swing (indices into the caller's frame list). */
data class SwingPhases(val unitTurn: Int, val racketDrop: Int, val impact: Int)

/**
 * Compares a swing with the reference template: same phases and features as
 * `data/scripts/analyze_reference_video.py`, same rules as `compare_with_reference.py`.
 * Pure Kotlin, shared by the offline analysis and the live mirror.
 */
object TechniqueCheck {
    fun frame(
        image: List<ImageLandmark?>,
        world: List<WorldLandmark?>,
        hand: LeadingHand,
        torsoLength: Float?,
        config: TechniqueConfig = TechniqueConfig()
    ): TechniqueFrame {
        fun visible(vararg indices: Int) = indices.all { (image.getOrNull(it)?.visibility ?: 0f) >= config.visibilityThreshold }
        fun point(index: Int) = world.getOrNull(index)
        val knees = listOfNotNull(
            angle(point(23), point(25), point(27)).takeIf { visible(23, 25, 27) },
            angle(point(24), point(26), point(28)).takeIf { visible(24, 26, 28) }
        )
        val trunk = if (visible(11, 12, 23, 24)) trunkDirection(point(11), point(12), point(23), point(24)) else null
        val (shoulder, elbow, wrist) = if (hand == LeadingHand.RIGHT) Triple(12, 14, 16) else Triple(11, 13, 15)
        val armVisible = listOf(shoulder, elbow, wrist).all { (image.getOrNull(it)?.visibility ?: 0f) >= config.elbowVisibilityThreshold }
        val elbowOffset = if (armVisible && torsoLength != null && torsoLength > EPSILON) {
            val s = point(shoulder); val e = point(elbow)
            if (s != null && e != null) Direction((e.x - s.x) / torsoLength, (e.y - s.y) / torsoLength, (e.z - s.z) / torsoLength) else null
        } else null
        return TechniqueFrame(knees.minOrNull(), null, null, trunk, elbowOffset).relativeTo(Direction.WORLD_UP)
    }

    /**
     * The body's own vertical: median of the unit hips-to-shoulders direction over [rest] frames
     * (in position, between swings), normalised; null without rest frames.  It removes the camera
     * tilt; a habitual stoop at rest is removed with it, a lean during the swing is not.
     */
    fun restUp(frames: List<TechniqueFrame?>, rest: List<Int>): Direction? {
        val trunks = rest.mapNotNull { frames.getOrNull(it)?.trunk }
        if (trunks.isEmpty()) return null
        fun median(values: List<Float>) = values.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2f }
        val up = Direction(median(trunks.map { it.x }), median(trunks.map { it.y }), median(trunks.map { it.z }))
        val length = up.length()
        return if (length <= EPSILON) null else Direction(up.x / length, up.y / length, up.z / length)
    }

    /**
     * Unit turn: the shoulder line farthest from its orientation at the follow-through peak, searched
     * from [TechniqueConfig.turnSearchBeforeStartSeconds] before the window (not before the previous
     * window's end) to impact.  Racket drop: lowest swing coordinate between the unit turn and impact.
     */
    fun phases(
        coordinate: List<Float?>,
        yaw: List<Float?>,
        timestampsUs: List<Long>,
        start: Int,
        peak: Int,
        impact: Int,
        previousEnd: Int,
        config: TechniqueConfig = TechniqueConfig()
    ): SwingPhases? {
        if (impact < start || impact > peak) return null
        val peakYaw = yaw.getOrNull(peak) ?: return null
        val earliest = timestampsUs[start] - (config.turnSearchBeforeStartSeconds * 1_000_000).toLong()
        var from = start
        while (from > 0 && timestampsUs[from - 1] >= earliest) from--
        from = maxOf(from, previousEnd, 0)
        val unitTurn = (from..impact).filter { yaw.getOrNull(it) != null }
            .maxByOrNull { abs(yaw[it]!! - peakYaw) } ?: return null
        val racketDrop = (unitTurn..impact).filter { coordinate.getOrNull(it) != null }
            .minByOrNull { coordinate[it]!! } ?: return null
        return SwingPhases(unitTurn, racketDrop, impact)
    }

    /**
     * Every correction that fires, in the order of the kinematic chain (legs → trunk → arm).
     * [up] is the body's own vertical ([restUp]); null keeps the world vertical.
     */
    fun corrections(
        rawFrames: List<TechniqueFrame?>,
        phases: SwingPhases,
        template: ReferenceTemplate,
        config: TechniqueConfig = TechniqueConfig(),
        up: Direction? = null
    ): List<SwingCorrection> {
        val frames = if (up == null) rawFrames else rawFrames.mapIndexed { index, frame ->
            if (index in phases.unitTurn..phases.impact) frame?.relativeTo(up) else frame
        }
        fun value(feature: ReferenceFeature): Float? = when (feature) {
            ReferenceFeature.KNEE_LOAD -> kneeLoad(frames, phases)
            ReferenceFeature.TRUNK_LEAN_AT_IMPACT -> frames.getOrNull(phases.impact)?.trunkLean
            ReferenceFeature.ELBOW_HEIGHT_TAKEBACK -> elbowTakeback(frames, phases)
        }
        // Not measured (landmarks hidden, feature not in the template) never gives a correction.
        fun above(feature: ReferenceFeature, tolerance: Float): Boolean {
            val range = template.range(feature) ?: return false
            val measured = value(feature) ?: return false
            return measured > range.endInclusive + tolerance
        }
        fun below(feature: ReferenceFeature, tolerance: Float): Boolean {
            val range = template.range(feature) ?: return false
            val measured = value(feature) ?: return false
            return measured < range.start - tolerance
        }
        return listOfNotNull(
            SwingCorrection.STRAIGHT_KNEES.takeIf { above(ReferenceFeature.KNEE_LOAD, config.kneeToleranceDegrees) },
            SwingCorrection.TRUNK_LEAN.takeIf { above(ReferenceFeature.TRUNK_LEAN_AT_IMPACT, config.trunkLeanToleranceDegrees) },
            SwingCorrection.ELBOW_LOW.takeIf { below(ReferenceFeature.ELBOW_HEIGHT_TAKEBACK, config.elbowHeightToleranceTorso) },
            SwingCorrection.ELBOW_HIGH.takeIf { above(ReferenceFeature.ELBOW_HEIGHT_TAKEBACK, config.elbowHeightToleranceTorso) }
        )
    }

    /**
     * Median of the more bent knee from the unit turn to the racket drop; null unless more than half
     * of those frames show a knee.  A span rather than one frame: the phase frame moves by a few
     * frames between the offline and the live analysis, and the knee changes fast while loading.
     */
    fun kneeLoad(frames: List<TechniqueFrame?>, phases: SwingPhases): Float? {
        val span = phases.unitTurn..phases.racketDrop
        val values = span.mapNotNull { frames.getOrNull(it)?.mostBentKnee }.sorted()
        if (values.size * 2 <= span.count()) return null
        val middle = values.size / 2
        return if (values.size % 2 == 1) values[middle] else (values[middle - 1] + values[middle]) / 2f
    }

    /**
     * Highest leading elbow from the unit turn to impact; null unless the elbow is visible in more
     * than half of those frames.  Not the value at the unit turn: in the live test (28.11.2026) the
     * owner lifted the elbow later in the takeback and was told to lift it.  An elbow pressed to
     * the body is usually hidden behind it in a front view; it is then not measured, not guessed.
     */
    fun elbowTakeback(frames: List<TechniqueFrame?>, phases: SwingPhases): Float? {
        val span = phases.unitTurn..phases.impact
        val values = span.mapNotNull { frames.getOrNull(it)?.elbowHeight }
        return if (values.size * 2 > span.count()) values.max() else null
    }

    /** The measured values of a swing for logs: knee load, trunk lean, elbow height (empty when hidden). */
    fun describe(rawFrames: List<TechniqueFrame?>, phases: SwingPhases, up: Direction? = null): String {
        val frames = rawFrames.mapIndexed { index, frame -> if (index in phases.unitTurn..phases.impact) frame?.relativeTo(up) else frame }
        fun format(value: Float?, pattern: String) = value?.let { pattern.format(java.util.Locale.ROOT, it) } ?: ""
        return "knee=${format(kneeLoad(frames, phases), "%.0f")} lean=${format(frames.getOrNull(phases.impact)?.trunkLean, "%.0f")}" +
            " elbow=${format(elbowTakeback(frames, phases), "%.2f")} turn_to_impact=${phases.impact - phases.unitTurn}"
    }

    /**
     * All corrections of a swing, said together after it (owner's decision 28.11.2026: check every
     * rule and say all of them, then the next swing).  No shoulder turn comes first, then the
     * kinematic chain legs → trunk → arm.
     */
    fun ordered(noShoulderTurn: Boolean, technique: List<SwingCorrection>): List<SwingCorrection> =
        listOfNotNull(SwingCorrection.NO_SHOULDER_TURN.takeIf { noShoulderTurn }) + technique

    /** Index of the steepest rise of [coordinate] in start..peak (the app's impact rule, 5-point slope). */
    fun steepestRise(coordinate: List<Float?>, start: Int, peak: Int): Int? {
        var best: Int? = null
        var bestSlope = Float.NEGATIVE_INFINITY
        for (centre in start..peak) {
            var numerator = 0f
            var weights = 0f
            for (offset in -2..2) {
                val value = coordinate.getOrNull((centre + offset).coerceIn(0, coordinate.lastIndex)) ?: continue
                numerator += offset * value
                weights += offset * offset
            }
            if (weights > 0f && numerator / weights > bestSlope) {
                bestSlope = numerator / weights
                best = centre
            }
        }
        return best
    }

    private fun angle(a: WorldLandmark?, b: WorldLandmark?, c: WorldLandmark?): Float? {
        if (a == null || b == null || c == null) return null
        val ux = a.x - b.x; val uy = a.y - b.y; val uz = a.z - b.z
        val vx = c.x - b.x; val vy = c.y - b.y; val vz = c.z - b.z
        val denominator = sqrt(ux * ux + uy * uy + uz * uz) * sqrt(vx * vx + vy * vy + vz * vz)
        if (denominator <= EPSILON) return null
        return Math.toDegrees(acos(((ux * vx + uy * vy + uz * vz) / denominator).coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    private fun trunkDirection(ls: WorldLandmark?, rs: WorldLandmark?, lh: WorldLandmark?, rh: WorldLandmark?): Direction? {
        if (ls == null || rs == null || lh == null || rh == null) return null
        val dx = (ls.x + rs.x - lh.x - rh.x) / 2f
        val dy = (ls.y + rs.y - lh.y - rh.y) / 2f
        val dz = (ls.z + rs.z - lh.z - rh.z) / 2f
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        if (length <= EPSILON) return null
        return Direction(dx / length, dy / length, dz / length)
    }

    private const val EPSILON = 1e-6f
}
