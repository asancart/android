package io.github.asancart.android.core.template

/**
 * Matches a whole text against a pattern in a time that grows with the length of both, whatever the pattern.
 *
 * `java.util.regex` can take hours for `^[\s\S]*\d+[\s\S]*\d+[\s\S]*\d+[\s\S]*\d+x$` on one SMS, and on Android,
 * where it is native ICU code, nothing can stop it: one such template would end the reading of all SMS. A pattern
 * in REQ-DEV-041's dialect has no back reference, so what the rest of the pattern does at a place in the text never
 * depends on the way there. This matcher tries the same ways in the same order as the others, so it finds the same
 * match with the same groups, but never tries one instruction twice at one place.
 *
 * That is right only while an instruction and a place say everything about what can follow:
 * - A counted repetition has no counter. It is written out, `a{2,4}` as `a a (a (a)?)?`, so each round is an
 *   instruction of its own; [MAX_SIZE] bounds that.
 * - The groups' texts aren't part of it, as nothing in the dialect reads one. Ways are tried in the order of the
 *   pattern, so the first that gets through has the groups that the other engines give; one that was tried before
 *   at this place failed, and would fail again with any other texts.
 * - What a lookahead tries is marked too. When it fails, all of that failed. When it matches, its marks are taken
 *   back, as some of them were on the way to the match and the next look from elsewhere may come by there.
 * - A match of a lookahead also drops the ways it had left, as a lookahead isn't gone back into, and with them the
 *   old texts of the groups inside it. No named group can be inside one (T2.23), and no other is ever read.
 *
 * Only a lookahead that keeps looking far ahead can take more. [MAX_STEPS] ends that, and [MAX_KEPT] a match that
 * would take too much memory, always at the same step for the same pattern and text, so the result doesn't depend
 * on the phone.
 */
internal class BoundedMatcher private constructor(private val code: List<Op>, private val slots: Int) {
    /** How many instructions the pattern has. A match takes at most this many steps for each place in the text. */
    val size: Int get() = code.size

    private sealed interface Op

    private class One(val set: CharSet) : Op

    /** [first], and [second] when that way fails. */
    private class Split(var first: Int, var second: Int) : Op

    private class Jump(val to: Int) : Op

    private class Save(val slot: Int) : Op

    /** What follows it, up to [LookEnd], has to match here, or not to; the pattern goes on at [next]. */
    private class Look(val negative: Boolean, var next: Int) : Op

    private data object LookEnd : Op

    private data object End : Op

    /** The match took more than [MAX_STEPS] or [MAX_KEPT]. */
    class GaveUp : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    /** The groups' texts, by number from 1 (0 is unused); null: no match. */
    fun match(text: String): Array<String?>? {
        val at = IntArray(slots) { -1 }
        if (!Run(text, at).from(0, 0, inLook = false)) return null
        return Array(slots / 2) { g -> if (at[2 * g] < 0 || at[2 * g + 1] < 0) null else text.substring(at[2 * g], at[2 * g + 1]) }
    }

    /** What of [MAX_STEPS] a match of [text] takes. */
    fun steps(text: String): Int = Run(text, IntArray(slots)).apply { from(0, 0, inLook = false) }.steps

    private inner class Run(private val text: String, private val at: IntArray) {
        private val places = text.length + 1

        /** One bit for each instruction at each place: it was tried there, and didn't lead to a match. */
        private val tried = LongArray(((code.size.toLong() * places + 63) / 64).toInt())

        /** The bits set inside lookaheads, to take back when one matches: what it tried did lead to a match. */
        private var set = IntArray(64)
        private var setSize = 0

        /** Ways to try later: an instruction and a place, or `-1 - slot` and the value to put back. */
        private var ways = IntArray(256)
        private var waysSize = 0
        var steps = 0
            private set

        private fun IntArray.larger(): IntArray = if (size >= MAX_KEPT) throw GaveUp() else copyOf(size * 2)

        private fun later(a: Int, b: Int) {
            if (waysSize + 2 > ways.size) ways = ways.larger()
            ways[waysSize++] = a
            ways[waysSize++] = b
        }

        private fun firstTime(pc: Int, pos: Int, inLook: Boolean): Boolean {
            val bit = pc * places + pos
            val mask = 1L shl (bit and 63)
            if (tried[bit ushr 6] and mask != 0L) return false
            tried[bit ushr 6] = tried[bit ushr 6] or mask
            if (inLook) {
                if (setSize == set.size) set = set.larger()
                set[setSize++] = bit
            }
            return true
        }

        fun from(start: Int, place: Int, inLook: Boolean): Boolean {
            val base = waysSize
            later(start, place)
            while (waysSize > base) {
                var pos = ways[--waysSize]
                var pc = ways[--waysSize]
                if (pc < 0) {
                    at[-1 - pc] = pos
                    continue
                }
                while (firstTime(pc, pos, inLook)) {
                    if (++steps > MAX_STEPS) throw GaveUp()
                    when (val op = code[pc]) {
                        is One -> {
                            if (pos == text.length) break
                            val c = text.codePointAt(pos)
                            if (c !in op.set) break
                            pos += Character.charCount(c)
                            pc++
                        }
                        is Split -> {
                            later(op.second, pos)
                            pc = op.first
                        }
                        is Jump -> pc = op.to
                        is Save -> {
                            later(-1 - op.slot, at[op.slot])
                            at[op.slot] = pos
                            pc++
                        }
                        is Look -> if (ahead(pc + 1, pos) != op.negative) pc = op.next else break
                        LookEnd -> return true.also { waysSize = base }
                        End -> if (pos == text.length) return true else break
                    }
                }
            }
            return false
        }

        private fun ahead(start: Int, pos: Int): Boolean {
            val mark = setSize
            val found = from(start, pos, inLook = true)
            if (found) {
                while (setSize > mark) set[--setSize].let { tried[it ushr 6] = tried[it ushr 6] and (1L shl (it and 63)).inv() }
            }
            setSize = mark
            return found
        }
    }

    /** Characters as ranges of code points, those of ASCII looked up at once. */
    private class CharSet(ranges: List<IntRange>, private val negated: Boolean) {
        private val starts: IntArray
        private val ends: IntArray

        init {
            val apart = ArrayList<IntRange>()
            for (r in ranges.sortedBy { it.first }) {
                val before = apart.lastOrNull()
                if (before != null && r.first <= before.last + 1) apart[apart.lastIndex] = before.first..maxOf(before.last, r.last) else apart += r
            }
            starts = IntArray(apart.size) { apart[it].first }
            ends = IntArray(apart.size) { apart[it].last }
        }

        private val low = BooleanArray(128, ::find)

        private fun find(c: Int): Boolean {
            val i = starts.binarySearch(c)
            return (i >= 0 || (i < -1 && c <= ends[-i - 2])) != negated
        }

        operator fun contains(c: Int): Boolean = if (c < 128) low[c] else find(c)
    }

    private sealed interface Node {
        class One(val set: CharSet) : Node

        class Sequence(val items: List<Node>) : Node

        class Either(val ways: List<Node>) : Node

        class Repeat(val item: Node, val min: Int, val max: Int?, val lazy: Boolean) : Node

        class Group(val number: Int, val item: Node) : Node

        class Ahead(val item: Node, val negative: Boolean) : Node
    }

    /** Writes the instructions of a pattern; a counted repetition is written out. */
    private class Writer {
        val code = ArrayList<Op>()

        fun add(op: Op) {
            if (code.size >= MAX_SIZE) throw TooLarge()
            code += op
        }

        fun write(n: Node) {
            when (n) {
                is Node.One -> add(BoundedMatcher.One(n.set))
                is Node.Sequence -> n.items.forEach(::write)
                is Node.Group -> {
                    add(Save(2 * n.number))
                    write(n.item)
                    add(Save(2 * n.number + 1))
                }
                is Node.Ahead -> {
                    val look = Look(n.negative, 0)
                    add(look)
                    write(n.item)
                    add(LookEnd)
                    look.next = code.size
                }
                is Node.Either -> either(n.ways)
                is Node.Repeat -> repeat(n)
            }
        }

        private fun either(ways: List<Node>) {
            val ends = ArrayList<Int>()
            ways.forEachIndexed { i, way ->
                if (i == ways.lastIndex) {
                    write(way)
                } else {
                    val split = Split(code.size + 1, 0)
                    add(split)
                    write(way)
                    ends += code.size
                    add(Jump(0))
                    split.second = code.size
                }
            }
            for (e in ends) code[e] = Jump(code.size)
        }

        private fun repeat(n: Node.Repeat) {
            fun split() = Split(0, 0).also(::add)
            fun Split.set(item: Int, after: Int) {
                first = if (n.lazy) after else item
                second = if (n.lazy) item else after
            }
            repeat(n.min) { write(n.item) }
            if (n.max == null) {
                val start = code.size
                val s = split()
                write(n.item)
                add(Jump(start))
                s.set(start + 1, code.size)
            } else {
                val splits = (n.min until n.max).map { (code.size to split()).also { write(n.item) } }
                for ((i, s) in splits) s.set(i + 1, code.size)
            }
        }
    }

    /** [size] would be over [MAX_SIZE], or groups lie deeper in each other than [MAX_DEPTH]. */
    class TooLarge : RuntimeException()

    /** Reads what [DialectTranslator] writes for a pattern that `java.util.regex` has compiled. */
    private class Reader(private val src: String, private val dotAll: Boolean) {
        private var i = 0
        private var groups = 0
        private var depth = 0

        /** The groups' numbers go up to this. */
        val last: Int get() = groups

        fun either(): Node {
            val ways = arrayListOf(sequence())
            while (i < src.length && src[i] == '|') {
                i++
                ways += sequence()
            }
            return ways.singleOrNull() ?: Node.Either(ways)
        }

        private fun sequence(): Node {
            val items = ArrayList<Node>()
            while (i < src.length && src[i] != '|' && src[i] != ')') {
                // At the ends of the pattern only, and the whole text is matched.
                if (src[i] == '^' || src[i] == '$') i++ else items += quantified(item())
            }
            return items.singleOrNull() ?: Node.Sequence(items)
        }

        private fun item(): Node = when (src[i]) {
            '(' -> group()
            '[' -> Node.One(charClass())
            '.' -> Node.One(if (dotAll) CharSet(emptyList(), true) else CharSet(listOf('\n'.code..'\n'.code), true)).also { i++ }
            else -> character().let { Node.One(CharSet(listOf(it..it), false)) }
        }

        private fun group(): Node {
            i++
            val opener = listOf("?:", "?=", "?!").firstOrNull { src.startsWith(it, i) }
            i += opener?.length ?: 0
            val number = if (opener == null) ++groups else 0
            if (++depth > MAX_DEPTH) throw TooLarge()
            val inside = either()
            depth--
            i++
            return when (opener) {
                null -> Node.Group(number, inside)
                "?:" -> inside
                else -> Node.Ahead(inside, negative = opener == "?!")
            }
        }

        private fun character(): Int {
            if (src[i] != '\\') return src[i++].code
            val hex = if (src.startsWith("\\x{", i)) src.substring(i + 3, src.indexOf('}', i)).also { i += it.length + 4 } else src.substring(i + 2, i + 6).also { i += 6 }
            return hex.toInt(16)
        }

        private fun charClass(): CharSet {
            i++
            val negated = src[i] == '^'
            if (negated) i++
            val ranges = ArrayList<IntRange>()
            while (src[i] != ']') {
                val from = character()
                if (src[i] == '-') {
                    i++
                    ranges += from..character()
                } else {
                    ranges += from..from
                }
            }
            i++
            return CharSet(ranges, negated)
        }

        private fun quantified(item: Node): Node {
            val (min, max) = when (src.getOrNull(i)) {
                '*' -> 0 to null
                '+' -> 1 to null
                '?' -> 0 to 1
                '{' -> {
                    val bounds = src.substring(i + 1, src.indexOf('}', i)).split(',')
                    i = src.indexOf('}', i)
                    bounds[0].toInt() to if (bounds.size == 1) bounds[0].toInt() else bounds[1].ifEmpty { null }?.toInt()
                }
                else -> return item
            }
            i++
            val lazy = src.getOrNull(i) == '?'
            if (lazy) i++
            return Node.Repeat(item, min, max, lazy)
        }
    }

    companion object {
        /** Without a lookahead, the longest text any engine matches (REQ-DEV-058) takes less than [MAX_STEPS] with it. */
        const val MAX_SIZE = 3_000

        const val MAX_STEPS = 4_000_000

        /** Numbers kept for the ways still to try: 4 MB. */
        private const val MAX_KEPT = 1 shl 20

        /** Reading a pattern takes stack for each group in a group. */
        private const val MAX_DEPTH = 100

        /** [source]: as [DialectTranslator] writes it. Null: more than [MAX_SIZE] or [MAX_DEPTH]. */
        fun of(source: String, dotAll: Boolean): BoundedMatcher? {
            val reader = Reader(source, dotAll)
            val writer = Writer()
            return try {
                writer.write(reader.either())
                writer.add(End)
                BoundedMatcher(writer.code, 2 * (reader.last + 1))
            } catch (_: TooLarge) {
                null
            }
        }
    }
}
