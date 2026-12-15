package com.mimamoruca.cardscan.core

/**
 * Builds a card number from digit groups ("4111" "1111" "1111" "1111") voted over several frames.
 *
 * Why: requiring one frame to contain all 13–19 digits read perfectly is slow or impossible
 * for embossed digits and small text. Here every group is voted on independently, so frame 1
 * may supply groups 1–3 and frame 2 group 4.
 *
 * Per frame the caller passes the OCR rows that may hold the number, each as its tokens
 * left to right (e.g. ML Kit elements on one horizontal row). For each row:
 * - Tokens are OCR-corrected (O/o→0, I/l→1, S→5, B→8). Tokens that still are not digits are dropped.
 * - The row is matched to a known layout ([LAYOUTS]: 4-4-4-4, 4-6-5, 4-6-4, 4-4-4-4-3,
 *   or one unseparated 13–19 digit token) with the same number of groups. Groups whose length
 *   fits the layout get a vote; one group with a wrong length (a lost or extra digit) is tolerated.
 * - Only the best-matching row of the frame votes, so other numbers on the card do not mix in.
 * - A partial row (e.g. only the first 8 digits were readable) votes too, when the caller gives
 *   each token's horizontal position on the card ([Row.centersX], 0 = left edge, 1 = right edge):
 *   each token goes to the group whose usual position is nearest ([slotCenters]). So frame 1 may
 *   read the first 8 digits and frame 2 the last 8. Partial rows are used only when no row of
 *   the frame matches a whole layout.
 *
 * A number is assembled when every group of a layout has at least [requiredVotes] votes and
 * leads the next reading of that group. It is then checked ([isPlausibleCardNumber]: Luhn and
 * brand/length). If it is not a plausible card number, all votes are discarded and reading starts
 * over ("やり直し").
 *
 * [keepLayout] (off by default): once a layout has been read, a row that fits another layout only
 * with a wrong-length group is not used for that other layout (it is placed into the current layout
 * by position instead, if it can be), and the current layout changes only after
 * [LAYOUT_SWITCH_FRAMES] consecutive frames whose best row fits another layout completely.
 * So one group that is read with a lost digit (4-4-4-4 seen as 3 groups) does not switch to 4-6-4.
 *
 * Tokens that cover several whole groups (ML Kit returned "41111111" for two groups) are split at
 * the group boundaries of a layout, but only when every token boundary is a group boundary.
 *
 * With [Row.widthsX] (token widths) a partial row is placed by the spacing between its tokens, measured
 * in digit widths, not by its absolute position on the guide: a card held smaller than the guide does
 * not shift the groups into the wrong slots. When the tokens fit several placements equally well,
 * the row does not vote (missing digits are never guessed).
 *
 * [windowFrames]: votes older than this many frames are dropped (default: never).
 */
class CardNumberGroupVoter(
    private val requiredVotes: Int = CardScanConfig.DEFAULT_REQUIRED_GROUP_VOTES,
    private val keepLayout: Boolean = false,
    private val windowFrames: Int = Int.MAX_VALUE,
) {
    init {
        require(requiredVotes >= 1) { "requiredVotes must be >= 1, was $requiredVotes" }
        require(windowFrames >= requiredVotes) { "windowFrames must be >= requiredVotes, was $windowFrames" }
    }

    /**
     * One OCR row: its tokens left to right and, optionally, each token's horizontal centre on the
     * card (0..1). Without positions, only rows matching a whole layout can vote.
     * [widthsX]: each token's width in the same unit as [centersX]; enables placement by spacing.
     */
    class Row(val tokens: List<String>, val centersX: List<Float>? = null, val widthsX: List<Float>? = null) {
        init {
            require(centersX == null || centersX.size == tokens.size) { "centersX must match tokens" }
            require(widthsX == null || (centersX != null && widthsX.size == tokens.size)) { "widthsX needs centersX of the same size" }
        }
    }

    /** Why digit groups of a frame did not vote (debug counts). */
    enum class GroupReject { WRONG_LENGTH, NO_LAYOUT, AMBIGUOUS_POSITION, OTHER_LAYOUT }

    sealed interface Result {
        /** Still collecting. [usedRowIndex] is the row that voted in this frame, if any. */
        data class Pending(val usedRowIndex: Int?) : Result

        /** Assembled and plausible. */
        class Confirmed(val number: String, val usedRowIndex: Int) : Result {
            override fun toString(): String =
                "Confirmed(number=${ScannedCard.maskCardNumber(number)}, usedRowIndex=$usedRowIndex)"
        }

        /** Assembled but not a plausible card number; votes were reset. */
        data class Rejected(val reason: RejectReason, val usedRowIndex: Int) : Result
    }

    enum class RejectReason { LUHN, BRAND_LENGTH }

    /** Progress for debug display. Contains counts only, never digits. */
    data class Progress(
        val layout: String?,
        val topVotesPerGroup: List<Int>,
        val requiredVotes: Int,
        val retries: Int,
        /** Per group: how many different readings got votes (1 = the readings agree). */
        val readingsPerGroup: List<Int> = emptyList(),
        /** Per group: frames whose row had this group with a wrong number of digits (no vote). */
        val wrongLengthPerGroup: List<Int> = emptyList(),
        /** How often the current layout changed (e.g. 4-4-4-4 → 4-6-4) since the last reset. */
        val layoutChanges: Int = 0,
        /** Last frame: digit groups seen in the rows / groups that voted / reasons for the others. */
        val lastDetected: Int = 0,
        val lastAccepted: Int = 0,
        val lastRejects: Map<GroupReject, Int> = emptyMap(),
        val luhnRejected: Int = 0,
        val brandRejected: Int = 0,
        /** Why the votes were last cleared ("LUHN", "BRAND_LENGTH", "CARD_CHANGED", ...), null if never. */
        val lastResetReason: String? = null,
    )

    private class GroupVotes {
        val counts = HashMap<String, Int>()
        private val entries = ArrayDeque<Pair<Long, String>>()

        fun add(value: String, frame: Long) {
            counts[value] = (counts[value] ?: 0) + 1
            entries.addLast(frame to value)
        }

        /** Drops votes of frames up to [oldest]. */
        fun prune(oldest: Long) {
            while (entries.isNotEmpty() && entries.first().first <= oldest) {
                val value = entries.removeFirst().second
                val left = (counts[value] ?: 1) - 1
                if (left <= 0) counts.remove(value) else counts[value] = left
            }
        }

        /** Best value if it has enough votes and strictly leads the runner-up. */
        fun winner(required: Int): String? {
            val sorted = counts.entries.sortedByDescending { it.value }
            val top = sorted.firstOrNull() ?: return null
            val second = sorted.getOrNull(1)?.value ?: 0
            return if (top.value >= required && top.value > second) top.key else null
        }

        fun topCount(): Int = counts.values.maxOrNull() ?: 0

        var wrongLength = 0
    }

    private val votes = HashMap<List<Int>, List<GroupVotes>>()
    private var lastLayout: List<Int>? = null
    private var retries = 0
    private var layoutChanges = 0
    private var pendingLayout: List<Int>? = null
    private var pendingLayoutFrames = 0
    private var frame = 0L
    private var lastDetected = 0
    private var lastAccepted = 0
    private val lastRejects = HashMap<GroupReject, Int>()
    private var luhnRejected = 0
    private var brandRejected = 0
    private var lastResetReason: String? = null

    var isConfirmed: Boolean = false
        private set

    /** Rows without positions (whole-layout rows only). */
    fun onFrame(rows: List<List<String>>): Result = onRows(rows.map { Row(it) })

    fun onRows(rows: List<Row>): Result {
        if (isConfirmed) return Result.Pending(null)
        frame++
        if (windowFrames != Int.MAX_VALUE) {
            val oldest = frame - windowFrames
            votes.values.forEach { groups -> groups.forEach { it.prune(oldest) } }
        }
        lastRejects.clear()
        lastDetected = rows.sumOf { row -> row.tokens.count { correctToken(it) != null } }
        lastAccepted = 0

        val best = (if (keepLayout && lastLayout != null) bestKeepingLayout(rows, lastLayout!!) else bestAnyLayout(rows))
        if (best == null) {
            if (lastDetected > 0) countReject(if (ambiguousRows > 0) GroupReject.AMBIGUOUS_POSITION else GroupReject.NO_LAYOUT, lastDetected)
            return Result.Pending(null)
        }
        val (rowIndex, match) = best

        val layoutVotes = votes.getOrPut(match.layout) { match.layout.map { GroupVotes() } }
        match.groups.forEachIndexed { i, group ->
            if (group != null) {
                layoutVotes[i].add(group, frame)
                lastAccepted++
            } else if (!match.partial) {
                layoutVotes[i].wrongLength++
                countReject(GroupReject.WRONG_LENGTH, 1)
            }
        }
        updateLayout(match.layout)

        val winners = layoutVotes.map { it.winner(requiredVotes) }
        if (winners.any { it == null }) return Result.Pending(rowIndex)

        val number = winners.joinToString("") { it!! }
        val reject = when {
            !LuhnValidator.isValid(number) -> RejectReason.LUHN
            !isPlausibleCardNumber(number) -> RejectReason.BRAND_LENGTH
            else -> null
        }
        if (reject != null) {
            if (reject == RejectReason.LUHN) luhnRejected++ else brandRejected++
            reset(countRetry = true, reason = reject.name)
            return Result.Rejected(reject, rowIndex)
        }
        isConfirmed = true
        return Result.Confirmed(number, rowIndex)
    }

    private var ambiguousRows = 0

    private fun countReject(reason: GroupReject, count: Int) {
        lastRejects[reason] = (lastRejects[reason] ?: 0) + count
    }

    private fun bestAnyLayout(rows: List<Row>): Pair<Int, RowMatch>? {
        ambiguousRows = 0
        return rows.mapIndexedNotNull { index, row -> matchWholeRow(row)?.let { index to it } }
            .maxWithOrNull(compareBy({ it.second.matched }, { it.second.digits }))
            ?: rows.mapIndexedNotNull { index, row -> matchPartialRow(row)?.let { index to it } }
                .maxByOrNull { it.second.digits }
    }

    /**
     * [keepLayout]: whole rows of [current] first, then rows placed into [current] by position,
     * then rows that fit another layout completely (no wrong-length group).
     */
    private fun bestKeepingLayout(rows: List<Row>, current: List<Int>): Pair<Int, RowMatch>? {
        ambiguousRows = 0
        val whole = rows.mapIndexedNotNull { index, row -> matchWholeRow(row)?.let { index to it } }
        val byMatch = compareBy<Pair<Int, RowMatch>>({ it.second.matched }, { it.second.digits })
        return whole.filter { it.second.layout == current }.maxWithOrNull(byMatch)
            ?: rows.mapIndexedNotNull { index, row -> matchPartialRow(row, listOf(current))?.let { index to it } }
                .maxByOrNull { it.second.digits }
            ?: whole.filter { it.second.matched == it.second.layout.size }.maxWithOrNull(byMatch)
    }

    private fun updateLayout(layout: List<Int>) {
        val current = lastLayout
        if (current == null || current == layout) {
            lastLayout = layout
            pendingLayout = null
            pendingLayoutFrames = 0
            return
        }
        if (!keepLayout) {
            lastLayout = layout
            layoutChanges++
            return
        }
        pendingLayoutFrames = if (pendingLayout == layout) pendingLayoutFrames + 1 else 1
        pendingLayout = layout
        if (pendingLayoutFrames >= LAYOUT_SWITCH_FRAMES) {
            lastLayout = layout
            layoutChanges++
            pendingLayout = null
            pendingLayoutFrames = 0
        }
    }

    fun progress(): Progress {
        val layout = lastLayout
        val groups = layout?.let { votes[it] }
        return Progress(
            layout = layout?.joinToString("-"),
            topVotesPerGroup = groups?.map { g -> g.topCount() }.orEmpty(),
            requiredVotes = requiredVotes,
            retries = retries,
            readingsPerGroup = groups?.map { g -> g.counts.size }.orEmpty(),
            wrongLengthPerGroup = groups?.map { g -> g.wrongLength }.orEmpty(),
            layoutChanges = layoutChanges,
            lastDetected = lastDetected,
            lastAccepted = lastAccepted,
            lastRejects = HashMap(lastRejects),
            luhnRejected = luhnRejected,
            brandRejected = brandRejected,
            lastResetReason = lastResetReason,
        )
    }

    /** Clears all votes. [reason] is kept for the debug display ("CARD_CHANGED", ...). */
    fun reset(countRetry: Boolean = false, reason: String? = null) {
        if (reason != null) lastResetReason = reason
        votes.clear()
        lastLayout = null
        pendingLayout = null
        pendingLayoutFrames = 0
        layoutChanges = 0
        isConfirmed = false
        if (countRetry) retries++
    }

    private class RowMatch(
        val layout: List<Int>,
        val groups: List<String?>,
        val matched: Int,
        val digits: Int,
        /** Placed by position (groups not seen are null, not wrong). */
        val partial: Boolean = false,
    )

    private fun matchRow(rawTokens: List<String>): RowMatch? {
        val tokens = rawTokens.mapNotNull { correctToken(it) }
        if (tokens.isEmpty()) return null

        var best: RowMatch? = null
        for (layout in LAYOUTS) {
            if (layout.size != tokens.size) continue
            val groups = tokens.mapIndexed { i, token -> token.takeIf { it.length == layout[i] } }
            val matched = groups.count { it != null }
            // One wrong-length group is tolerated, but never in a single-token layout.
            if (matched < layout.size - (if (layout.size >= 3) 1 else 0)) continue
            val candidate = RowMatch(layout, groups, matched, groups.sumOf { it?.length ?: 0 })
            if (best == null || candidate.matched > best.matched) best = candidate
        }
        // Exact match > tokens that each cover whole groups > one wrong-length group tolerated.
        if (best != null && best.matched == best.layout.size) return best
        return matchMergedTokens(tokens) ?: best
    }

    /**
     * Whole-row matching for [row]. When the token widths are known and the spacing shows a skipped group
     * (a gap of several digits), the row is not matched token by token: 3 groups with one missing are not
     * read as 4-6-4. Such rows are placed by spacing instead ([matchBySpacing]).
     */
    private fun matchWholeRow(row: Row): RowMatch? {
        val centers = row.centersX
        val widths = row.widthsX
        if (centers != null && widths != null) {
            val spans = row.tokens.indices.filter { correctToken(row.tokens[it]) != null && widths[it] > 0f }
                .map { Triple(centers[it] - widths[it] / 2f, centers[it] + widths[it] / 2f, correctToken(row.tokens[it])!!.length) }
                .sortedBy { it.first }
            if (spans.size >= 2) {
                val pitch = spans.map { (it.second - it.first) / it.third }.sorted()[spans.size / 2]
                if (pitch > 0f && spans.zipWithNext().any { (a, b) -> (b.first - a.second) / pitch > MAX_ADJACENT_GAP_DIGITS }) return null
                val match = matchRow(row.tokens) ?: return null
                // A tolerated wrong-length group must still be as wide as the layout's group (a misread, not
                // a different group): 3 groups of 4 are not 4-6-4.
                if (match.matched < match.layout.size && match.layout.size == spans.size) {
                    val fits = match.groups.indices.all { i ->
                        match.groups[i] != null ||
                            kotlin.math.abs((spans[i].second - spans[i].first) / pitch - match.layout[i]) <= WRONG_LENGTH_WIDTH_TOLERANCE
                    }
                    if (!fits) return null
                }
                return match
            }
        }
        return matchRow(row.tokens)
    }

    /**
     * Tokens that each cover one or more whole groups ("41111111" "1111" "1111" for 4-4-4-4).
     * Used only when no layout matches token by token. The digit total must equal the layout's and every
     * token boundary must fall on a group boundary, so no digit is moved between groups.
     */
    private fun matchMergedTokens(tokens: List<String>): RowMatch? {
        val total = tokens.sumOf { it.length }
        val tokenEnds = tokens.runningFold(0) { acc, t -> acc + t.length }.drop(1).toSet()
        val joined = tokens.joinToString("")
        for (layout in LAYOUTS) {
            if (layout.size <= tokens.size || layout.sum() != total) continue
            val groupEnds = layout.runningFold(0) { acc, n -> acc + n }.drop(1)
            if (!groupEnds.toSet().containsAll(tokenEnds)) continue
            val starts = listOf(0) + groupEnds.dropLast(1)
            val groups = layout.indices.map { i -> joined.substring(starts[i], groupEnds[i]) }
            return RowMatch(layout, groups, layout.size, total)
        }
        return null
    }

    /**
     * Places tokens by the spacing between them (in digit widths): token i at group a and token i+1 at group b
     * are separated by the groups between them plus one gap per group boundary. Every placement of the tokens
     * (lengths must fit) is scored by how well the measured spacings fit; the absolute position on the card
     * only breaks a tie between placements that fit the spacings equally. Returns null when nothing fits or
     * the best placement is not clearly better than the next one.
     */
    private fun matchBySpacing(row: Row, layouts: List<List<Int>>): RowMatch? {
        val centers = row.centersX ?: return null
        val widths = row.widthsX ?: return null
        val items = row.tokens.indices.mapNotNull { i ->
            correctToken(row.tokens[i])?.takeIf { widths[i] > 0f }?.let { Triple(it, centers[i] - widths[i] / 2f, centers[i] + widths[i] / 2f) }
        }.sortedBy { it.second }
        if (items.size < MIN_PARTIAL_TOKENS) return null
        val pitch = items.map { (it.third - it.second) / it.first.length }.sorted()[items.size / 2]
        if (pitch <= 0f) return null

        class Placement(val layout: List<Int>, val slots: List<Int>, val spacingError: Float, val positionError: Float)
        val placements = mutableListOf<Placement>()
        for (layout in layouts.distinct()) {
            if (layout.size <= items.size) continue
            val slotCenters = slotCenters(layout)
            val spacing = slotCenters.zipWithNext { a, b -> b - a }.minOrNull() ?: continue
            fun place(i: Int, from: Int, chosen: List<Int>) {
                if (i == items.size) {
                    // The gap between groups (g, in digit widths) differs between cards: fit it to this row.
                    // Pair k: measured gap = g × (groups skipped + 1) + digits of the skipped groups.
                    val pairs = (0 until chosen.size - 1).map { k ->
                        val skipped = chosen[k + 1] - chosen[k] - 1
                        val skippedDigits = (chosen[k] + 1 until chosen[k + 1]).sumOf { layout[it] }
                        val measured = (items[k + 1].second - items[k].third) / pitch
                        Triple(skipped + 1, skippedDigits, measured)
                    }
                    val gapEstimates = pairs.map { (n, d, m) -> (m - d) / n }
                    val gap = gapEstimates.average().toFloat()
                    val error = if (gap !in MIN_GROUP_GAP_DIGITS..MAX_GROUP_GAP_DIGITS) {
                        Float.MAX_VALUE
                    } else {
                        pairs.indices.maxOf { k -> kotlin.math.abs(gapEstimates[k] - gap).toFloat() * pairs[k].first } / GAP_FIT_TOLERANCE_DIGITS
                    }
                    val position = chosen.indices.map { k ->
                        kotlin.math.abs(slotCenters[chosen[k]] - (items[k].second + items[k].third) / 2f) / spacing
                    }.average().toFloat()
                    placements += Placement(layout, chosen, error, position)
                    return
                }
                for (slot in from until layout.size) {
                    if (items[i].first.length == layout[slot]) place(i + 1, slot + 1, chosen + slot)
                }
            }
            place(0, 0, emptyList())
        }
        val fitting = placements.filter { it.spacingError <= MAX_SPACING_ERROR }
            .sortedWith(compareBy({ it.positionError }))
        val best = fitting.firstOrNull() ?: return null
        val second = fitting.getOrNull(1)
        if (best.positionError > MAX_POSITION_ERROR ||
            (second != null && best.positionError >= second.positionError * CLEAR_POSITION_RATIO)
        ) {
            ambiguousRows++
            return null
        }
        val groups = arrayOfNulls<String>(best.layout.size)
        best.slots.forEachIndexed { k, slot -> groups[slot] = items[k].first }
        return RowMatch(best.layout, groups.toList(), items.size, items.sumOf { it.first.length }, partial = true)
    }

    /**
     * Places the tokens of a row that has fewer groups than a layout, by their position on the card.
     * Tries the layout read last first, then [LAYOUTS]. Needs at least 2 tokens of the right lengths,
     * each nearest to a different group, in left-to-right order.
     */
    private fun matchPartialRow(row: Row, layouts: List<List<Int>> = listOfNotNull(lastLayout) + LAYOUTS): RowMatch? {
        if (row.widthsX != null) return matchBySpacing(row, layouts)
        val centers = row.centersX ?: return null
        val pairs = row.tokens.indices.mapNotNull { i -> correctToken(row.tokens[i])?.let { it to centers[i] } }
        if (pairs.size < MIN_PARTIAL_TOKENS) return null

        for (layout in layouts.distinct()) {
            if (layout.size <= pairs.size) continue
            val slots = slotCenters(layout)
            val spacing = slots.zipWithNext { a, b -> b - a }.min()
            val groups = arrayOfNulls<String>(layout.size)
            var previousSlot = -1
            var ok = true
            for ((token, x) in pairs) {
                val slot = slots.indices.minBy { kotlin.math.abs(slots[it] - x) }
                if (slot <= previousSlot || token.length != layout[slot] ||
                    kotlin.math.abs(slots[slot] - x) > spacing * MAX_SLOT_DISTANCE
                ) {
                    ok = false
                    break
                }
                groups[slot] = token
                previousSlot = slot
            }
            if (ok) return RowMatch(layout, groups.toList(), pairs.size, pairs.sumOf { it.first.length }, partial = true)
        }
        return null
    }

    companion object {
        private const val MIN_PARTIAL_TOKENS = 2

        /** A gap wider than this many digits between two tokens means a group between them was not read. */
        private const val MAX_ADJACENT_GAP_DIGITS = 4f

        /** A wrong-length group's width may differ from its layout length by this many digits. */
        private const val WRONG_LENGTH_WIDTH_TOLERANCE = 1.2f

        /** The gap between digit groups, in digit widths (measured from token widths), lies in this range. */
        private const val MIN_GROUP_GAP_DIGITS = 0.2f
        private const val MAX_GROUP_GAP_DIGITS = 3.2f

        /** The gaps of one row may differ from their common value by this many digit widths. */
        private const val GAP_FIT_TOLERANCE_DIGITS = 1.2f

        /** Placements whose worst spacing error (in tolerances) is above this do not fit. */
        private const val MAX_SPACING_ERROR = 1f

        /** The chosen placement must lie within this share of the group spacing of its usual position on the guide ... */
        private const val MAX_POSITION_ERROR = 0.6f

        /** ... and be clearly nearer than the next placement (its error below this share of the next one's). */
        private const val CLEAR_POSITION_RATIO = 0.5f

        /** [keepLayout]: consecutive frames another layout must fit completely before it becomes current. */
        const val LAYOUT_SWITCH_FRAMES = 3

        /** A token farther than this share of the group spacing from every group is not placed. */
        private const val MAX_SLOT_DISTANCE = 0.5f

        /** The number row usually spans this part of the card width (embossed ID-1 cards). */
        private const val NUMBER_LEFT = 0.08f
        private const val NUMBER_RIGHT = 0.92f

        /**
         * Usual horizontal centre (0..1 of the card width) of each group of [layout]: digits are
         * evenly spaced across the number row, with a one-digit gap between groups.
         */
        fun slotCenters(layout: List<Int>): List<Float> {
            val units = layout.sum() + (layout.size - 1)
            var start = 0
            return layout.map { length ->
                val center = start + length / 2f
                start += length + 1
                NUMBER_LEFT + (NUMBER_RIGHT - NUMBER_LEFT) * center / units
            }
        }

        /** Known embossed / printed layouts. Single-token layouts cover unseparated numbers. */
        val LAYOUTS: List<List<Int>> = listOf(
            listOf(4, 4, 4, 4), // Visa, Mastercard, JCB, 16-digit Diners
            listOf(4, 6, 5), // American Express
            listOf(4, 6, 4), // Diners Club 14 digits
            listOf(4, 4, 4, 4, 3), // 19 digits
        ) + (13..19).map { listOf(it) }

        /** OCR-corrects one token; null if it is not a digit group. */
        fun correctToken(raw: String): String? {
            val token = raw.trim().trim('.', ',', ':', ';')
            if (token.isEmpty() || token.length > 19) return null
            val realDigits = token.count { it in '0'..'9' }
            if (realDigits * 2 < token.length) return null
            return buildString(token.length) {
                for (c in token) {
                    append(
                        when (c) {
                            in '0'..'9' -> c
                            'O', 'o', 'D', 'Q' -> '0'
                            'I', 'l', '|', 'i' -> '1'
                            'S', 's' -> '5'
                            'B' -> '8'
                            'Z', 'z' -> '2'
                            'G' -> '6'
                            else -> return null
                        },
                    )
                }
            }
        }

        /** Card-number sanity beyond Luhn: length must fit the brand. Unknown brands only need 13–19. */
        fun isPlausibleCardNumber(number: String): Boolean {
            if (number.length !in 13..19 || !LuhnValidator.isValid(number)) return false
            return when (CardBrandDetector.detect(number)) {
                CardBrand.AMEX -> number.length == 15
                CardBrand.MASTERCARD -> number.length == 16
                CardBrand.VISA -> number.length in setOf(13, 16, 19)
                CardBrand.JCB -> number.length in 16..19
                CardBrand.DINERS -> number.length in 14..19
                CardBrand.UNKNOWN -> true
            }
        }
    }
}

/**
 * Collects expiry date and cardholder name alongside the number. Never delays confirmation.
 * - Expiry: the most frequently read value (ties → the later date). [expiryConfirmed] once one value was read
 *   in [requiredFrames] frames and leads; it is then kept and no longer overwritten for this card.
 * - Name: the most frequently read value (ties → the latest read). [nameConfirmed] the same way.
 *   It may still be wrong; the user can fix it on the confirmation screen.
 * Values are never corrected here.
 */
class CardDetailsCollector(private val requiredFrames: Int = 2) {
    private val expiryCounts = LinkedHashMap<ExpiryDate, Int>()
    private val nameCounts = LinkedHashMap<String, Int>()
    private var latestName: String? = null
    private var confirmedExpiry: ExpiryDate? = null
    private var confirmedName: String? = null

    fun onFrame(expiry: ExpiryDate?, cardholderName: String?) {
        if (expiry != null && confirmedExpiry == null) {
            expiryCounts[expiry] = (expiryCounts[expiry] ?: 0) + 1
            confirmedExpiry = leader(expiryCounts)
        }
        if (!cardholderName.isNullOrBlank() && confirmedName == null) {
            nameCounts[cardholderName] = (nameCounts[cardholderName] ?: 0) + 1
            latestName = cardholderName
            confirmedName = leader(nameCounts)
        }
    }

    private fun <T> leader(counts: Map<T, Int>): T? {
        val ranked = counts.entries.sortedByDescending { it.value }
        val top = ranked.firstOrNull() ?: return null
        val second = ranked.getOrNull(1)?.value ?: 0
        return top.key.takeIf { top.value >= requiredFrames && top.value > second }
    }

    val expiry: ExpiryDate?
        get() = confirmedExpiry ?: expiryCounts.entries
            .maxWithOrNull(compareBy({ it.value }, { it.key.toYearMonth() }))
            ?.key

    val cardholderName: String?
        get() {
            confirmedName?.let { return it }
            val top = nameCounts.values.maxOrNull() ?: return null
            val latest = latestName
            return if (latest != null && nameCounts[latest] == top) latest else nameCounts.entries.last { it.value == top }.key
        }

    val expiryConfirmed: Boolean get() = confirmedExpiry != null
    val nameConfirmed: Boolean get() = confirmedName != null

    fun reset() {
        expiryCounts.clear()
        nameCounts.clear()
        latestName = null
        confirmedExpiry = null
        confirmedName = null
    }
}
