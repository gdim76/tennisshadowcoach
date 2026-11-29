package com.tennisshadowcoach.analysis

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** M5 steps 6–9: comparison of a swing with the reference template. */
class TechniqueCheckTest {
    private val template = ReferenceTemplate.parse(File("src/main/assets/${ReferenceTemplate.ASSET_PATH}").readText())

    @Test fun `template keeps only phases consistent across views, as the union of the views`() {
        assertEquals("forehand_intuitive_tennis_slow_motion", template.id)
        assertEquals("Intuitive Tennis", template.author)
        assertEquals(ReferenceFeature.entries.toSet(), template.ranges.keys)
        // S1 p10..p90 131.38..140.512 and S2 142.407..148.617 -> union.
        val knee = requireNotNull(template.range(ReferenceFeature.KNEE_LOAD))
        assertEquals(131.38f, knee.start, 0.01f)
        assertEquals(148.617f, knee.endInclusive, 0.01f)
        val elbow = requireNotNull(template.range(ReferenceFeature.ELBOW_HEIGHT_TAKEBACK))
        assertTrue("elbow below the shoulder in the reference: $elbow", elbow.endInclusive < 0f)
    }

    @Test fun `reference swing compared with itself gives no correction`() {
        fun mid(feature: ReferenceFeature) = requireNotNull(template.range(feature)).let { (it.start + it.endInclusive) / 2f }
        val unitTurn = TechniqueFrame(mid(ReferenceFeature.KNEE_LOAD), null, mid(ReferenceFeature.ELBOW_HEIGHT_TAKEBACK))
        val drop = TechniqueFrame(mid(ReferenceFeature.KNEE_LOAD), null, null)
        val impact = TechniqueFrame(null, mid(ReferenceFeature.TRUNK_LEAN_AT_IMPACT), null)
        val corrections = TechniqueCheck.corrections(listOf(unitTurn, drop, impact), SwingPhases(0, 1, 2), template)
        assertEquals(emptyList<SwingCorrection>(), corrections)
    }

    @Test fun `a clearly different swing gets corrections in kinematic chain order, all are said`() {
        val unitTurn = TechniqueFrame(mostBentKnee = 175f, trunkLean = null, elbowHeight = -0.8f)
        val drop = TechniqueFrame(175f, null, -0.8f)
        val impact = TechniqueFrame(null, 35f, -0.9f)
        val corrections = TechniqueCheck.corrections(listOf(unitTurn, drop, impact), SwingPhases(0, 1, 2), template)
        assertEquals(listOf(SwingCorrection.STRAIGHT_KNEES, SwingCorrection.TRUNK_LEAN, SwingCorrection.ELBOW_LOW), corrections)
        assertEquals(corrections, TechniqueCheck.ordered(false, corrections))
        assertEquals(listOf(SwingCorrection.NO_SHOULDER_TURN) + corrections, TechniqueCheck.ordered(true, corrections))
        assertEquals(
            "Согни колени. Корпус ровнее. Подними локоть.",
            VoicePromptPolicy().onSwing(0, corrections)
        )
        val high = TechniqueFrame(null, null, 0.5f)
        assertEquals(
            listOf(SwingCorrection.ELBOW_HIGH),
            TechniqueCheck.corrections(listOf(high, high, high), SwingPhases(0, 1, 2), template)
        )
    }

    @Test fun `unmeasured features give no correction, knee load is the median over the loading span`() {
        val hidden = TechniqueFrame(null, null, null)
        assertEquals(emptyList<SwingCorrection>(), TechniqueCheck.corrections(listOf(hidden, hidden, hidden), SwingPhases(0, 1, 2), template))
        // One straight frame in the loading span does not decide: median of 175, 140, 140 is 140.
        val frames = listOf(TechniqueFrame(175f, null, null), TechniqueFrame(140f, null, null), TechniqueFrame(140f, null, null))
        assertEquals(140f, TechniqueCheck.kneeLoad(frames, SwingPhases(0, 2, 2))!!, 0.001f)
        assertEquals(emptyList<SwingCorrection>(), TechniqueCheck.corrections(frames, SwingPhases(0, 2, 2), template))
        // Knees hidden on most of the span: not measured.
        assertEquals(null, TechniqueCheck.kneeLoad(listOf(TechniqueFrame(175f, null, null), hidden, hidden), SwingPhases(0, 2, 2)))
    }

    @Test fun `a tilted phone does not read as a trunk lean, a lean during the swing still does`() {
        // Phone pitched by 20°: the upright trunk points 20° off the world vertical at rest and at impact.
        val tilt = Math.toRadians(20.0)
        val upright = Direction(0f, -kotlin.math.cos(tilt).toFloat(), kotlin.math.sin(tilt).toFloat())
        val rest = TechniqueFrame(null, null, null, trunk = upright)
        val up = requireNotNull(TechniqueCheck.restUp(List(10) { rest }, (0 until 10).toList()))
        val elbow = Direction(0f, 0.1f, 0f)  // slightly below the shoulder, ignore the tilt for it here
        val swing = listOf(TechniqueFrame(150f, null, null, upright, elbow), TechniqueFrame(150f, null, null, upright, elbow))
        val phases = SwingPhases(0, 0, 1)
        assertEquals(emptyList<SwingCorrection>(), TechniqueCheck.corrections(swing, phases, template, up = up).filter { it == SwingCorrection.TRUNK_LEAN })
        // 40° forward against the same tilted vertical is a real lean.
        val lean = Math.toRadians(60.0)
        val leaning = Direction(0f, -kotlin.math.cos(lean).toFloat(), kotlin.math.sin(lean).toFloat())
        val leaned = listOf(swing[0], TechniqueFrame(150f, null, null, leaning, elbow))
        assertTrue(TechniqueCheck.corrections(leaned, phases, template, up = up).contains(SwingCorrection.TRUNK_LEAN))
    }

    @Test fun `each correction has a short spoken phrase`() {
        listOf(SwingCorrection.STRAIGHT_KNEES, SwingCorrection.TRUNK_LEAN, SwingCorrection.ELBOW_LOW, SwingCorrection.ELBOW_HIGH).forEach {
            assertTrue(it.name, it.spoken.split(' ').size <= 3)
        }
    }

    @Test fun `offline corrections on the owner's recordings match the metadata (Python agrees up to one borderline swing)`() {
        val mismatches = mutableListOf<String>()
        recordings().forEach { (name, csv, expected) ->
            val swings = MotionMetricsEngine.analyze(CsvPoseFrames.read(csv), LeadingHand.RIGHT, template = template).swings
            val counts = countByCorrection(swings.map { it.corrections })
            println("$name: ${swings.size} swings, corrections $counts")
            if (expected != null && counts != expected) mismatches += "$name: expected $expected, got $counts"
        }
        assertTrue(mismatches.joinToString("\n"), mismatches.isEmpty())
    }

    @Test fun `the 2of8 arm-only movements keep the shoulder-turn correction with the template`() {
        val csv = recordings().single { it.first.contains("2of8") }.second
        val swings = MotionMetricsEngine.analyze(CsvPoseFrames.read(csv), LeadingHand.RIGHT, template = template).swings
        assertTrue(swings.take(6).all { it.corrections.firstOrNull() == SwingCorrection.NO_SHOULDER_TURN })
    }

    @Test fun `live replay agrees with offline on at least 85 percent of the corrections`() {
        // Per swing and per correction: a live swing is matched to the offline window whose peak is
        // the latest one before the live count (it fires at the turn after the peak).  Disagreements
        // are borderline values: the live coordinate axis comes from 2-3 calibration swings, so the
        // phase frames can move by a frame, and the elbow height changes fast around impact.
        var decisions = 0
        var agreements = 0
        recordings().forEach { (name, csv, _) ->
            val frames = CsvPoseFrames.read(csv)
            val offline = MotionMetricsEngine.analyze(frames, LeadingHand.RIGHT, template = template).swings
            if (offline.size <= 3) return@forEach
            val calibrationEnd = offline[2].endFrame
            val tracker = OnlineLiveSwingTracker(LeadingHand.RIGHT, template = template)
            (0..calibrationEnd).forEach { tracker.add(frames[it].index, frames[it].timestampUs, frames[it].landmarks, frames[it].worldLandmarks) }
            tracker.completeCalibration()
            val differences = mutableListOf<String>()
            (calibrationEnd + 1..frames.lastIndex).forEach { index ->
                val state = tracker.add(frames[index].index, frames[index].timestampUs, frames[index].landmarks, frames[index].worldLandmarks)
                if (!state.justCompleted) return@forEach
                val match = offline.lastOrNull { it.peakFrame <= index && frames[index].timestampUs - frames[it.peakFrame].timestampUs < 1_000_000 }
                    ?: return@forEach
                SwingCorrection.entries.forEach { correction ->
                    val live = correction in state.corrections
                    val off = correction in match.corrections
                    if (live || off) {
                        decisions++
                        if (live == off) agreements++ else differences += "${correction.name} at ${match.peakFrame} (offline $off)"
                    }
                }
            }
            println("$name live vs offline differences: $differences")
        }
        val share = agreements.toFloat() / decisions
        println("live/offline agreement: $agreements of $decisions corrections (${"%.0f".format(share * 100)}%)")
        assertTrue("agreement $share", share >= 0.85f)
    }

    private fun countByCorrection(corrections: List<List<SwingCorrection>>): Map<String, Int> =
        corrections.flatten().groupingBy { it.name }.eachCount().toSortedMap()

    /** Labelled recordings with `expected_technique_corrections` (all corrections, counted by type) in metadata. */
    private fun recordings(): List<Triple<String, File, Map<String, Int>?>> {
        val classLoader = requireNotNull(javaClass.classLoader)
        return listOf("m1", "m3").flatMap { directoryName ->
            val directory = File(requireNotNull(classLoader.getResource(directoryName)).toURI())
            directory.listFiles { file -> file.name.endsWith(".metadata.json") }.orEmpty().map { metadata ->
                val csv = File(directory, metadata.name.removeSuffix(".metadata.json") + ".csv")
                assertNotNull(csv)
                val root = MiniJson.parse(metadata.readText()) as Map<*, *>
                @Suppress("UNCHECKED_CAST")
                val expected = (root["expected_technique_corrections"] as? Map<String, Number>)
                    ?.mapValues { it.value.toInt() }?.filterValues { it > 0 }?.toSortedMap()
                Triple(csv.name, csv, expected)
            }
        }.sortedBy { it.first }
    }
}
