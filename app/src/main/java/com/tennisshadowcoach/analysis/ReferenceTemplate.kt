package com.tennisshadowcoach.analysis

/**
 * The M5 reference template (a JSON file in `assets/templates/`, built by
 * `data/scripts/build_reference_template.py`) reduced to what the comparison needs.
 *
 * Only phases marked `consistent_across_views` are kept: for them the pose model gives the same
 * value from every recorded view, so the user's view does not have to match the reference view.
 * The range of a phase is the union of the views' 10th–90th percentiles.  Pure Kotlin: the JSON is
 * parsed here, so the template is unit-tested from the real asset file.
 */
data class ReferenceTemplate(
    val id: String,
    val title: String,
    val author: String,
    val ranges: Map<ReferenceFeature, ClosedFloatingPointRange<Float>>
) {
    fun range(feature: ReferenceFeature): ClosedFloatingPointRange<Float>? = ranges[feature]

    companion object {
        const val ASSET_PATH = "templates/forehand_intuitive_tennis_slow_motion.json"

        @Suppress("UNCHECKED_CAST")
        fun parse(json: String): ReferenceTemplate {
            val root = MiniJson.parse(json) as Map<String, Any?>
            val source = root["source"] as Map<String, Any?>
            val views = root["views"] as List<Map<String, Any?>>
            val ranges = mutableMapOf<ReferenceFeature, ClosedFloatingPointRange<Float>>()
            for (feature in ReferenceFeature.entries) {
                val stats = views.map { view ->
                    val metrics = view["metrics"] as Map<String, Any?>
                    val metric = metrics[feature.metric] as? Map<String, Any?> ?: return@map null
                    val phases = metric["phases"] as Map<String, Any?>
                    phases[feature.phase] as? Map<String, Any?>
                }
                if (stats.isEmpty() || stats.any { it == null || it["consistent_across_views"] != true }) continue
                val low = stats.minOf { (it!!["p10"] as Number).toFloat() }
                val high = stats.maxOf { (it!!["p90"] as Number).toFloat() }
                ranges[feature] = low..high
            }
            return ReferenceTemplate(
                id = root["template_id"] as String,
                title = source["title"] as String,
                author = source["author"] as String,
                ranges = ranges
            )
        }
    }
}

/** A template feature at one phase; names match the template JSON. */
enum class ReferenceFeature(val metric: String, val phase: String) {
    /** Median of the more bent knee from the unit turn to the racket drop. */
    KNEE_LOAD("knee_load", "unit_turn_to_racket_drop"),
    TRUNK_LEAN_AT_IMPACT("trunk_lean", "impact"),
    /** Highest leading elbow from the unit turn to impact. */
    ELBOW_HEIGHT_TAKEBACK("leading_elbow_height", "takeback_max")
}

/** Minimal JSON reader (objects, arrays, strings, numbers, booleans, null) for bundled assets. */
internal object MiniJson {
    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value()
        reader.skipSpace()
        require(reader.atEnd()) { "Trailing characters at ${reader.position}" }
        return value
    }

    private class Reader(private val text: String) {
        var position = 0

        fun atEnd() = position >= text.length

        fun skipSpace() {
            while (!atEnd() && text[position].isWhitespace()) position++
        }

        fun value(): Any? {
            skipSpace()
            require(!atEnd()) { "Unexpected end of JSON" }
            return when (val c = text[position]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) number() else error("Unexpected '$c' at $position")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            require(text.startsWith(word, position)) { "Expected $word at $position" }
            position += word.length
            return result
        }

        private fun obj(): Map<String, Any?> {
            position++
            val out = LinkedHashMap<String, Any?>()
            skipSpace()
            if (text[position] == '}') { position++; return out }
            while (true) {
                skipSpace()
                val key = string()
                skipSpace()
                require(text[position] == ':') { "Expected ':' at $position" }
                position++
                out[key] = value()
                skipSpace()
                when (text[position++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> error("Expected ',' or '}' at ${position - 1}")
                }
            }
        }

        private fun array(): List<Any?> {
            position++
            val out = mutableListOf<Any?>()
            skipSpace()
            if (text[position] == ']') { position++; return out }
            while (true) {
                out += value()
                skipSpace()
                when (text[position++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> error("Expected ',' or ']' at ${position - 1}")
                }
            }
        }

        private fun string(): String {
            require(text[position] == '"') { "Expected string at $position" }
            position++
            val out = StringBuilder()
            while (true) {
                val c = text[position++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        when (val e = text[position++]) {
                            'n' -> out.append('\n'); 't' -> out.append('\t'); 'r' -> out.append('\r')
                            'b' -> out.append('\b'); 'f' -> out.append('\u000C')
                            'u' -> { out.append(text.substring(position, position + 4).toInt(16).toChar()); position += 4 }
                            else -> out.append(e)
                        }
                    }
                    else -> out.append(c)
                }
            }
        }

        private fun number(): Double {
            val start = position
            while (!atEnd() && (text[position].isDigit() || text[position] in "+-.eE")) position++
            return text.substring(start, position).toDouble()
        }
    }
}
