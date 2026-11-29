package com.tennisshadowcoach.analysis

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class MotionMetricsEngineTest {
    @Test fun `computes 3d knee angle from synthetic landmarks`() {
        val pose = frame(0, wristX = 0f).withWorld(23, WorldLandmark(0f, 1f, 0f))
            .withWorld(25, WorldLandmark(0f, 0f, 0f)).withWorld(27, WorldLandmark(1f, 0f, 0f))
        val result = MotionMetricsEngine.analyze(List(9) { pose.copy(index = it, timestampUs = it * 33_333L) }, LeadingHand.RIGHT)
        assertEquals(90f, result.frames[4].readings.getValue(MetricId.LEFT_KNEE).world3d!!, 0.1f)
    }

    @Test fun `computes 3d unsigned trunk lean from world vertical`() {
        val pose = frame(0, wristX = 0f)
            .withWorld(11, WorldLandmark(-.5f, 1f, 1f))
            .withWorld(12, WorldLandmark(.5f, 1f, 1f))
            .withWorld(23, WorldLandmark(-.5f, 0f, 0f))
            .withWorld(24, WorldLandmark(.5f, 0f, 0f))
        val result = MotionMetricsEngine.analyze(
            List(9) { pose.copy(index = it, timestampUs = it * 33_333L) },
            LeadingHand.RIGHT
        )
        assertEquals(45f, result.frames[4].readings.getValue(MetricId.TRUNK_LEAN).world3d!!, .1f)
    }

    @Test fun `masks a one-frame median outlier instead of limiting true speed`() {
        val positions = List(25) { if (it == 12) 8f else it / 24f }
        val analysis = MotionMetricsEngine.analyze(
            positions.mapIndexed(::frame), LeadingHand.RIGHT,
            MetricsConfig(outlierMedianDeviationTorsoLengths = .35f)
        )
        assertNotNull(analysis.frames[11].readings[MetricId.WRIST_SPEED]?.world3d)
        assertNotNull(analysis.frames[13].readings[MetricId.WRIST_SPEED]?.world3d)
    }

    @Test fun `legacy absolute jump threshold would reject 64 leading wrist frames on the 8 swing recording`() {
        val frames = CsvPoseFrames.read(knownRecordings().first().csv)
        val imageInput = frames.map { frame ->
            frame.landmarks[16]?.takeIf { (it.visibility ?: 0f) >= .5f }?.let { LegacyVec(it.x, it.y, it.z) }
        }
        val imageMasked = legacyMaskJumps(imageInput, frames)
        val imageRejected = imageInput.indices.count { imageInput[it] != null && imageMasked[it] == null }
        val imageAvailableAfterInterpolation = shortGapPresence(imageMasked, maxGap = 5)
        val worldInput = frames.indices.map { index ->
            frames[index].worldLandmarks[16]?.takeIf { imageAvailableAfterInterpolation[index] }?.let { LegacyVec(it.x, it.y, it.z) }
        }
        val worldMasked = legacyMaskJumps(worldInput, frames)
        val worldRejected = worldInput.indices.filter { worldInput[it] != null && worldMasked[it] == null }.toSet()
        val imageRejectedIndices = imageInput.indices.filter { imageInput[it] != null && imageMasked[it] == null }.toSet()
        val uniqueRejected = imageRejectedIndices + worldRejected
        println("legacy max_landmark_jump_per_second=6: image=${imageRejectedIndices.size}, world=${worldRejected.size}, unique=${uniqueRejected.size}")
        assertEquals(60, imageRejected)
        assertEquals(24, worldRejected.size)
        assertEquals(64, uniqueRejected.size)
    }

    @Test fun `known recordings match their manual swing counts with defaults`() {
        knownRecordings().forEach { recording ->
            assertEquals(recording.name, recording.expectedSwings, analyze(recording).swings.size)
        }
    }

    @Test fun `known recordings stay stable across the full M1 configuration matrix`() {
        val mismatches = mutableListOf<String>()
        // front_frac 0.4–0.7 (owner's decision 2026-11-28): at 0.8 a real but weaker swing must reach
        // 80 % of the strongest swings and is lost on 10-front.  Recordings that mix arm-only
        // movements with swings opt out via "matrix_check": false in their metadata.
        knownRecordings().filter { it.matrixCheck }.forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            for (front in listOf(.4f, .5f, .6f, .7f)) {
                for (back in listOf(.15f, .2f, .25f, .3f)) {
                    for (window in listOf(5, 9, 17)) {
                        val analysis = MotionMetricsEngine.analyze(
                            frames, recording.leadingHand,
                            MetricsConfig(frontFrac = front, backFrac = back, swingCoordinateSmoothingWindowFrames = window)
                        )
                        if (analysis.swings.size != recording.expectedSwings) {
                            mismatches += "${recording.name}: front=$front back=$back window=$window " +
                                "expected=${recording.expectedSwings} actual=${analysis.swings.size}"
                        }
                    }
                }
            }
        }
        assertTrue("Configuration-matrix mismatches:\n${mismatches.joinToString("\n")}", mismatches.isEmpty())
    }

    @Test fun `online replay matches offline swing count after three swing calibration`() {
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            val offline = analyze(recording)
            if (offline.swings.size <= 3) return@forEach
            val calibrationEnd = offline.swings[2].endFrame
            val config = MetricsConfig()
            val yaw = ShoulderTurn.yawSeries(frames.map { it.worldLandmarks })
            val online = OnlineSwingSegmenter(config) { peak, last ->
                ShoulderTurn.turnDegrees(yaw, peak, config.shoulderTurnBeforeFrames, config.shoulderTurnAfterFrames, last)
            }
            (0..calibrationEnd).forEach { index ->
                online.add(frames[index].index, frames[index].timestampUs, offline.debug.coordinate[index])
            }
            online.completeCalibration()
            (calibrationEnd + 1..frames.lastIndex).forEach { index ->
                online.add(frames[index].index, frames[index].timestampUs, offline.debug.coordinate[index])
            }
            val final = online.finish()
            println("${recording.name}: offline=${offline.swings.map { it.startFrame to it.endFrame }}, online=${online.detectedSwings().map { it.startFrame to it.endFrame }}")
            assertEquals("online replay ${recording.name}", offline.swings.size, online.detectedSwings().size)
            assertEquals("online live count ${recording.name}", offline.swings.size, final.completedCount)
        }
    }

    @Test fun `live landmark replay matches offline count after two or three swing calibration`() {
        val mismatches = mutableListOf<String>()
        for (calibrationSwings in listOf(2, 3)) knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            val offline = analyze(recording)
            if (offline.swings.size <= calibrationSwings) return@forEach
            val calibrationEnd = offline.swings[calibrationSwings - 1].endFrame
            val tracker = OnlineLiveSwingTracker(recording.leadingHand)
            (0..calibrationEnd).forEach { index ->
                tracker.add(frames[index].index, frames[index].timestampUs, frames[index].landmarks, frames[index].worldLandmarks)
            }
            tracker.completeCalibration()
            var state = OnlineLiveSwingTracker.State(true, 0, false)
            (calibrationEnd + 1..frames.lastIndex).forEach { index ->
                state = tracker.add(frames[index].index, frames[index].timestampUs, frames[index].landmarks, frames[index].worldLandmarks)
            }
            state = tracker.finish()
            println("${recording.name} (calibration $calibrationSwings): offline=${offline.swings.map { it.startFrame to it.endFrame }}, live=${tracker.detectedSwings().map { it.startFrame to it.endFrame }}")
            if (state.completedCount != offline.swings.size) {
                mismatches += "${recording.name} (calibration $calibrationSwings): offline=${offline.swings.size} live=${state.completedCount}"
            }
        }
        assertTrue("Live landmark replay mismatches:\n${mismatches.joinToString("\n")}", mismatches.isEmpty())
    }

    @Test fun `known recordings stay stable across setup gate and slow movement parameter ranges`() {
        val mismatches = mutableListOf<String>()
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            for (tolerance in listOf(.2f, .25f, .3f, .4f)) for (run in listOf(.5f, 1f, 2f)) for (speed in listOf(.2f, .3f, .4f)) {
                val count = MotionMetricsEngine.analyze(
                    frames, recording.leadingHand,
                    MetricsConfig(inPositionTorsoTolerance = tolerance, minInPositionSeconds = run, minSwingSpeedFraction = speed)
                ).swings.size
                if (count != recording.expectedSwings) {
                    mismatches += "${recording.name}: tolerance=$tolerance run=$run speed=$speed expected=${recording.expectedSwings} actual=$count"
                }
            }
        }
        assertTrue("Gate/speed parameter mismatches:\n${mismatches.joinToString("\n")}", mismatches.isEmpty())
    }

    @Test fun `selfie front recording ignores setup at the phone and the racket raise`() {
        val recording = knownRecordings().single { it.name.contains("5-5-front") }
        val frames = CsvPoseFrames.read(recording.csv)
        fun seconds(frame: Int) = (frames[frame].timestampUs - frames.first().timestampUs) / 1_000_000f
        val defaults = analyze(recording)
        // 0–4.5 s: pressing record, walking away and into place (video-checked).
        assertTrue(defaults.swings.all { seconds(it.startFrame) > 4.5f })
        assertTrue(defaults.debug.allSegments.none { seconds(it.peakFrame) < 3f })
        // Raising the racket into the ready position (~6 s) crosses a low front threshold,
        // but is far slower than the swings, so it is recorded and not counted.
        val lowFront = MotionMetricsEngine.analyze(frames, recording.leadingHand, MetricsConfig(frontFrac = .4f))
        val raise = lowFront.debug.allSegments.single { seconds(it.peakFrame) in 5f..7f }
        // Raising the racket is far slower than the swings: the slow-movement rule excludes it.
        assertTrue(raise.tooSlow)
        assertFalse(raise.counted)
        assertEquals(recording.expectedSwings, lowFront.swings.size)
    }

    @Test fun `every metric is computed regardless of the declared view`() {
        knownRecordings().forEach { recording ->
            val analysis = analyze(recording)
            val knees = analysis.swingMetrics.map { it.leadingKnee }
            assertTrue(recording.name, knees.all { it.available })
            assertTrue("${recording.name}: knee at impact measured", knees.count { it.atImpact != null } >= recording.expectedSwings / 2)
            assertTrue(recording.name, analysis.frames.any { it.readings[MetricId.SHOULDER_HIP_ROTATION]?.world3d != null })
            assertTrue(recording.name, analysis.frames.any { it.readings[MetricId.STANCE_WIDTH]?.world3d != null })
        }
    }

    @Test fun `view is measured for every labelled recording`() {
        knownRecordings().forEach { recording ->
            val view = analyze(recording).view
            println("${recording.name}: declared ${recording.declaredAngle}/${recording.phoneSide}, measured ${view.view} " +
                "hipYaw=${view.hipYawDegrees} shoulderYaw=${view.shoulderYawDegrees} width=${view.imageShoulderWidthToTorso} side=${view.cameraSide} rest=${view.restFrames}")
            assertTrue(recording.name, view.restFrames > 30)
            assertNotNull(recording.name, view.hipYawDegrees)
            // The only recording with a declared phone side: right of a right-hander.
            if (recording.phoneSide == "right" && recording.leadingHand == LeadingHand.RIGHT) {
                assertEquals(recording.name, CameraSide.LEADING, view.cameraSide)
            }
        }
    }

    @Test fun `live counter counts within about 0 point 3 s of the coordinate peak`() {
        val delays = mutableListOf<Float>()
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            val offline = analyze(recording)
            if (offline.swings.size <= 3) return@forEach
            val calibrationEnd = offline.swings[2].endFrame
            val tracker = OnlineLiveSwingTracker(recording.leadingHand)
            (0..calibrationEnd).forEach { tracker.add(frames[it].index, frames[it].timestampUs, frames[it].landmarks, frames[it].worldLandmarks) }
            var count = tracker.completeCalibration().completedCount
            val perClip = mutableListOf<Float>()
            (calibrationEnd + 1..frames.lastIndex).forEach { index ->
                val state = tracker.add(frames[index].index, frames[index].timestampUs, frames[index].landmarks, frames[index].worldLandmarks)
                if (state.completedCount > count) {
                    count = state.completedCount
                    val window = offline.swings.minBy { maxOf(it.startFrame - index, index - it.endFrame, 0) + kotlin.math.abs(index - it.peakFrame) / 1000 }
                    perClip += (frames[index].timestampUs - frames[window.peakFrame].timestampUs) / 1_000_000f
                }
            }
            println("LATENCY ${recording.name}: ${perClip.joinToString { "%.2f".format(it) }}")
            delays += perClip
        }
        val median = delays.sorted()[delays.size / 2]
        println("LATENCY all: min=${"%.2f".format(delays.min())} median=${"%.2f".format(median)} max=${"%.2f".format(delays.max())}")
        // SPEC M3: a swing is counted no later than ~0.3 s after the coordinate peak
        // ("~": one frame of tolerance at 30 fps).
        assertTrue("max latency ${delays.max()} s", delays.max() <= .35f)
    }

    @Test fun `live calibration ignores close-up frames at the phone even when they are the majority`() {
        val failures = mutableListOf<String>()
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            val offline = analyze(recording)
            if (offline.swings.size <= 2) return@forEach
            val calibrationEnd = offline.swings[1].endFrame
            // Opening the mirror at the phone: the body is twice as large (scaled from the top edge
            // of the frame), so the legs and feet leave the frame.
            val closeUp = frames.first { it.landmarks.all { p -> p != null } }.let { template ->
                template.copy(landmarks = template.landmarks.map { p ->
                    p?.copy(x = .5f + (p.x - .5f) * 2f, y = p.y * 2f)
                })
            }
            assertTrue(FramingCheck.evaluate(closeUp.landmarks) in setOf(FramingIssue.FEET_CUT, FramingIssue.LEGS_CUT))
            val tracker = OnlineLiveSwingTracker(recording.leadingHand)
            val step = 33_333L
            val closeUpCount = (calibrationEnd + 1) * 2
            (0 until closeUpCount).forEach { tracker.add(-1, it * step, closeUp.landmarks, closeUp.worldLandmarks) }
            val shift = closeUpCount * step - frames.first().timestampUs
            (0..calibrationEnd).forEach { tracker.add(frames[it].index, frames[it].timestampUs + shift, frames[it].landmarks, frames[it].worldLandmarks) }
            try { tracker.completeCalibration() } catch (e: Throwable) {
                failures += "${recording.name}: calibration failed: ${e.message}"; return@forEach
            }
            (calibrationEnd + 1..frames.lastIndex).forEach { tracker.add(frames[it].index, frames[it].timestampUs + shift, frames[it].landmarks, frames[it].worldLandmarks) }
            val live = tracker.finish().completedCount
            if (live != offline.swings.size) failures += "${recording.name}: offline=${offline.swings.size} live=$live"
        }
        assertTrue("Close-up calibration mismatches:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    @Test fun `framing check reports cut head, cut feet and missing person`() {
        val standing = List(33) { ImageLandmark(.5f, .5f, 0f, .9f) }.toMutableList().apply {
            this[0] = ImageLandmark(.5f, .15f, 0f, .9f)
            this[27] = ImageLandmark(.45f, .9f, 0f, .9f); this[28] = ImageLandmark(.55f, .9f, 0f, .9f)
        }
        assertEquals(null, FramingCheck.evaluate(standing))
        assertEquals(FramingIssue.FEET_CUT, FramingCheck.evaluate(standing.toMutableList().apply { this[27] = ImageLandmark(.45f, 1.05f, 0f, .9f) }))
        assertEquals(FramingIssue.HEAD_CUT, FramingCheck.evaluate(standing.toMutableList().apply { this[0] = ImageLandmark(.5f, -.02f, 0f, .9f) }))
        assertEquals(FramingIssue.NO_PERSON, FramingCheck.evaluate(List(33) { null }))
        // At the phone: face and shoulders visible, hips below the frame.
        assertEquals(FramingIssue.LEGS_CUT, FramingCheck.evaluate(standing.toMutableList().apply {
            this[23] = ImageLandmark(.45f, 1.3f, 0f, .2f); this[24] = ImageLandmark(.55f, 1.3f, 0f, .2f)
        }))
        val far = standing.toMutableList().apply {
            this[0] = ImageLandmark(.5f, .5f, 0f, .9f)
            this[27] = ImageLandmark(.48f, .7f, 0f, .9f); this[28] = ImageLandmark(.52f, .7f, 0f, .9f)
        }
        assertEquals(FramingIssue.TOO_FAR, FramingCheck.evaluate(far))
    }

    @Test fun `arm-only movements are counted with a no-shoulder-turn correction`() {
        val recording = knownRecordings().single { it.name.contains("2of8") }
        val analysis = analyze(recording)
        val swings = analysis.swings
        println("2of8: " + swings.joinToString { "%.0f°%s".format(it.shoulderTurnDegrees, if (it.corrections.isEmpty()) "" else "!") })
        assertEquals(8, swings.size)
        assertTrue(swings.take(6).all { it.corrections == listOf(SwingCorrection.NO_SHOULDER_TURN) })
        assertTrue(swings.drop(6).all { it.corrections.isEmpty() })
    }

    @Test fun `live counter flags arm-only movements`() {
        val recording = knownRecordings().single { it.name.contains("2of8") }
        val frames = CsvPoseFrames.read(recording.csv)
        val windows = analyze(recording).debug.allSegments
        // Calibrate on the arm-only movements, then the two full swings follow.
        val calibrationEnd = windows[5].endFrame
        val tracker = OnlineLiveSwingTracker(recording.leadingHand)
        (0..calibrationEnd).forEach { tracker.add(frames[it].index, frames[it].timestampUs, frames[it].landmarks, frames[it].worldLandmarks) }
        val calibration = tracker.completeCalibration().completedCount
        val flagged = mutableListOf<Boolean>()
        (calibrationEnd + 1..frames.lastIndex).forEach {
            val state = tracker.add(frames[it].index, frames[it].timestampUs, frames[it].landmarks, frames[it].worldLandmarks)
            if (state.justCompleted) flagged += state.corrections.isNotEmpty()
        }
        val counted = tracker.finish().completedCount
        val detected = tracker.detectedSwings()
        println("2of8 live: calibration=$calibration count=$counted flags=$flagged windows=${detected.map { it.peakFrame to it.noShoulderTurn }}")
        // The six arm-only movements are counted during calibration and carry the correction.
        assertEquals(6, calibration)
        assertTrue(detected.filter { it.peakFrame <= calibrationEnd }.all { it.noShoulderTurn })
        // Swings 7–8 reach only ~0.6 of the amplitude set by the arm-only calibration, so one may
        // stay below the threshold (thresholds relative to the calibration, SPEC section 5); the
        // ones counted after calibration have a shoulder turn and no correction.
        assertTrue(flagged.none { it })
        assertTrue("count=$counted", counted in 7..8)
    }

    @Test fun `no-shoulder-turn correction is stable for thresholds 37 to 42 degrees and spans 1 to 1 point 4 s`() {
        val mismatches = mutableListOf<String>()
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            for (threshold in listOf(37f, 40f, 42f)) for (span in listOf(1f, 1.2f, 1.4f)) {
                val swings = MotionMetricsEngine.analyze(
                    frames, recording.leadingHand,
                    MetricsConfig(minShoulderTurnDegrees = threshold, shoulderTurnBeforePeakSeconds = span)
                ).swings
                val flagged = swings.count { SwingCorrection.NO_SHOULDER_TURN in it.corrections }
                if (swings.size != recording.expectedSwings || flagged != recording.expectedNoShoulderTurn) {
                    mismatches += "${recording.name}: threshold=$threshold span=$span swings=${swings.size} flagged=$flagged"
                }
            }
        }
        assertTrue("Shoulder-turn mismatches:\n${mismatches.joinToString("\n")}", mismatches.isEmpty())
    }

    @Test fun `impact is 0 point 1 to 0 point 45 seconds before coordinate peak for all labelled swings`() {
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            val analysis = MotionMetricsEngine.analyze(frames, recording.leadingHand)
            assertEquals(recording.name, recording.expectedSwings, analysis.swings.size)
            analysis.swings.forEachIndexed { index, swing ->
                val impact = requireNotNull(swing.impactFrame) { "${recording.name} swing ${index + 1}: impact missing" }
                val secondsBeforePeak = (frames[swing.peakFrame].timestampUs - frames[impact].timestampUs) / 1_000_000f
                println("${recording.name} swing ${index + 1}: impact ${"%.3f".format(secondsBeforePeak)}s before coordinate peak")
                assertTrue(
                    "${recording.name} swing ${index + 1}: $secondsBeforePeak s",
                    secondsBeforePeak in .1f.. .45f
                )
            }
        }
    }

    @Test fun `legacy wrist magnitude peak violates impact timing on the 8 swing recording`() {
        val recording = knownRecordings().first()
        val frames = CsvPoseFrames.read(recording.csv)
        val analysis = MotionMetricsEngine.analyze(frames, LeadingHand.RIGHT)
        val badLegacyTimings = analysis.swings.count { swing ->
            val legacyFrame = (swing.startFrame..swing.endFrame)
                .filter { analysis.debug.wristSpeed[it] != null }
                .maxByOrNull { analysis.debug.wristSpeed[it]!! }
                ?: return@count false
            val secondsBeforePeak = (frames[swing.peakFrame].timestampUs - frames[legacyFrame].timestampUs) / 1_000_000f
            secondsBeforePeak !in .1f.. .45f
        }
        assertEquals(
            "The old full-window wrist-speed maximum is late for six of eight swings",
            6,
            badLegacyTimings
        )
    }

    @Test fun `eighth swing elbow is withheld on the 8 swing recording`() {
        val analysis = analyze(knownRecordings().first())
        assertEquals(8, analysis.swingMetrics.size)
        val elbow = analysis.swingMetrics[7].leadingElbow
        assertFalse(elbow.reliable)
        assertEquals(null, elbow.atImpact)
    }

    @Test fun `marks swing metric unreliable when fewer than 70 percent of raw frames are valid`() {
        val recording = knownRecordings().first()
        val frames = CsvPoseFrames.read(recording.csv).map { frame ->
            val image = frame.landmarks.toMutableList()
            image[24] = image[24]?.copy(visibility = .1f)
            frame.copy(landmarks = image)
        }
        val analysis = MotionMetricsEngine.analyze(frames, LeadingHand.RIGHT)
        assertFalse(analysis.swingMetrics.isEmpty())
        analysis.swingMetrics.forEach { swing ->
            assertFalse(swing.leadingKnee.reliable)
            assertEquals(null, swing.leadingKnee.atImpact)
        }
    }

    @Test fun `writes independently inspectable swing exports for known recordings`() {
        val outputDirectory = File("build/m1-exports")
        knownRecordings().forEach { recording ->
            val frames = CsvPoseFrames.read(recording.csv)
            val analysis = MotionMetricsEngine.analyze(frames, recording.leadingHand)
            val output = File(outputDirectory, "swings_${recording.csv.name}")
            SwingCsvExporter.write(output, analysis, frames)
            val lines = output.readLines()
            assertTrue(output.name, lines.first().contains("ненадёжные_метрики"))
            assertTrue(output.name, lines.size >= recording.expectedSwings + 1)
        }
    }

    @Test fun `other local CSV files parse and segment without correctness claims`() {
        val dataDirectory = File("data").takeIf { it.isDirectory } ?: File("../data")
        assumeTrue("Local unlabelled CSV files are not present", dataDirectory.isDirectory)
        val knownNames = knownRecordings().map { it.csv.name }.toSet()
        dataDirectory.listFiles { file ->
            file.extension == "csv" && file.name.startsWith("landmarks_") && file.name !in knownNames
        }.orEmpty().forEach { csv ->
            val result = MotionMetricsEngine.analyze(CsvPoseFrames.read(csv), LeadingHand.RIGHT)
            println("${csv.name}: ${result.swings.size} complete swings (manual count unknown)")
        }
    }

    private fun analyze(recording: KnownRecording): MotionAnalysis =
        MotionMetricsEngine.analyze(
            CsvPoseFrames.read(recording.csv),
            recording.leadingHand
        )

    /** Every resource with expected_swings automatically joins the regression matrix. */
    private fun knownRecordings(): List<KnownRecording> {
        val classLoader = requireNotNull(javaClass.classLoader)
        return listOf("m1", "m3").flatMap { resourceDirectory ->
            val directory = File(requireNotNull(classLoader.getResource(resourceDirectory)) {
                "Missing $resourceDirectory resources"
            }.toURI())
            directory.listFiles { file -> file.name.endsWith(".metadata.json") }.orEmpty()
            .mapNotNull { metadata ->
                val metadataText = metadata.readText()
                val expected = EXPECTED_SWINGS.find(metadataText)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val csv = File(directory, metadata.name.removeSuffix(".metadata.json") + ".csv")
                require(csv.isFile) { "Metadata ${metadata.name} has expected_swings but no CSV" }
                val hand = if (metadataText.contains("\"leading_hand\"\\s*:\\s*\"left\"".toRegex())) LeadingHand.LEFT else LeadingHand.RIGHT
                val declaredAngle = DECLARED_ANGLE.find(metadataText)?.groupValues?.get(1) ?: "unspecified"
                val phoneSide = PHONE_SIDE.find(metadataText)?.groupValues?.get(1) ?: "unspecified"
                val noTurn = EXPECTED_NO_TURN.find(metadataText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val matrix = !metadataText.contains("\"matrix_check\"\\s*:\\s*false".toRegex())
                KnownRecording(csv.name, csv, expected, hand, declaredAngle, phoneSide, noTurn, matrix)
            }
        }
            .sortedBy { it.name }
    }

    private fun frame(index: Int, wristX: Float): PoseFrame {
        val image = List(33) { ImageLandmark(0f, 0f, 0f, 1f) }
        val world = List(33) { WorldLandmark(0f, 0f, 0f) }.toMutableList()
        world[11] = WorldLandmark(-.5f, 1f, 0f); world[12] = WorldLandmark(.5f, 1f, 0f)
        world[23] = WorldLandmark(-.5f, 0f, 0f); world[24] = WorldLandmark(.5f, 0f, 0f)
        world[16] = WorldLandmark(wristX, 1f, 0f)
        return PoseFrame(index, index * 33_333L, image, world)
    }

    private fun PoseFrame.withWorld(index: Int, point: WorldLandmark): PoseFrame =
        copy(worldLandmarks = worldLandmarks.toMutableList().also { it[index] = point })

    private fun legacyMaskJumps(values: List<LegacyVec?>, frames: List<PoseFrame>): List<LegacyVec?> {
        var previous: LegacyVec? = null
        var previousTime: Long? = null
        return values.mapIndexed { index, point ->
            val elapsedSeconds = (frames[index].timestampUs - (previousTime ?: frames[index].timestampUs)).coerceAtLeast(1L) / 1_000_000f
            val accepted = point != null && (previous == null || previous!!.distanceTo(point) / elapsedSeconds <= 6f)
            if (accepted) {
                previous = point
                previousTime = frames[index].timestampUs
                point
            } else null
        }
    }

    private fun shortGapPresence(values: List<LegacyVec?>, maxGap: Int): List<Boolean> {
        val present = values.map { it != null }.toMutableList()
        var start = 0
        while (start < present.size) {
            if (present[start]) { start++; continue }
            val end = (start until present.size).firstOrNull { present[it] } ?: break
            if (start > 0 && end - start <= maxGap) {
                for (index in start until end) present[index] = true
            }
            start = end + 1
        }
        return present
    }

    private data class KnownRecording(
        val name: String,
        val csv: File,
        val expectedSwings: Int,
        val leadingHand: LeadingHand,
        /** What the owner declared for diagnostics; the analysis itself never reads it. */
        val declaredAngle: String,
        val phoneSide: String,
        /** Swings the owner marked as arm-only: they must carry the no-shoulder-turn correction. */
        val expectedNoShoulderTurn: Int = 0,
        val matrixCheck: Boolean = true
    )
    private data class LegacyVec(val x: Float, val y: Float, val z: Float) {
        fun distanceTo(other: LegacyVec): Float = kotlin.math.sqrt(
            (x - other.x) * (x - other.x) + (y - other.y) * (y - other.y) + (z - other.z) * (z - other.z)
        )
    }

    private companion object {
        val EXPECTED_SWINGS = Regex("\\\"expected_swings\\\"\\s*:\\s*(\\d+)")
        val EXPECTED_NO_TURN = Regex("\"expected_no_shoulder_turn\"\\s*:\\s*(\\d+)")
        val DECLARED_ANGLE = Regex("\"recording_angle\"\\s*:\\s*\"([a-z_0-9]+)\"")
        val PHONE_SIDE = Regex("\"phone_side\"\\s*:\\s*\"([a-z_]+)\"")
    }
}

/** JVM-only reader for exported M0 CSV tracks. It intentionally has no Android dependency. */
internal object CsvPoseFrames {
    fun read(file: File): List<PoseFrame> {
        val rows = file.useLines { lines -> lines.toList() }
        require(rows.isNotEmpty()) { "Empty CSV: ${file.name}" }
        val columns = rows.first().split(',').withIndex().associate { it.value to it.index }
        fun value(row: List<String>, name: String): Float? {
            val column = columns[name] ?: return null
            return row.getOrNull(column)?.toFloatOrNull()
        }
        fun required(row: List<String>, name: String) = row[columns.getValue(name)]
        return rows.drop(1).filter { it.isNotBlank() }.map { line ->
            val row = line.split(',')
            val image = (0 until 33).map { i ->
                val x = value(row, "image_${i}_x") ?: return@map null
                ImageLandmark(x, value(row, "image_${i}_y") ?: return@map null, value(row, "image_${i}_z") ?: return@map null, value(row, "image_${i}_visibility"))
            }
            val world = (0 until 33).map { i ->
                val x = value(row, "world_${i}_x") ?: return@map null
                WorldLandmark(x, value(row, "world_${i}_y") ?: return@map null, value(row, "world_${i}_z") ?: return@map null)
            }
            PoseFrame(required(row, "frame_index").toInt(), required(row, "timestamp_us").toLong(), image, world)
        }
    }
}
