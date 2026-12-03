package com.alonotes.app

import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.text.style.UpdateAppearance

/**
 * Texto con formato por tramos (color, negrita, itálica y subrayado de una palabra o letra).
 *
 * Un [TextItem] sigue teniendo el estilo de SIEMPRE para todo el recuadro (color, B, I, U) y, además, una lista de [TextRun]: tramos
 * [start, end) del texto que lo modifican (otro color y/o más negrita, itálica o subrayado; esos tres SUMAN al estilo del recuadro).
 * Esa lista se guarda como un HTML sencillo: `<font color="#FF0000">Hola</font> <b>mundo</b>` (solo `font color`, `b`, `i`, `u`).
 *
 * No se usa Html.toHtml / Html.fromHtml de Android a propósito: ese par agrupa en párrafos, añade saltos de línea al final y junta los
 * espacios seguidos, y el texto de AloNotes tiene varias líneas (\n) y espacios que no pueden cambiar. Este formato es exacto: lo que se
 * guarda es lo que se lee.
 */
internal class TextRun(val start: Int, val end: Int, val color: Int?, val bold: Boolean, val italic: Boolean, val underline: Boolean) {
    fun sameStyle(o: TextRun) = color == o.color && bold == o.bold && italic == o.italic && underline == o.underline
}

/** El formato de un carácter (ya sumado el del recuadro y el del tramo). */
internal class CharStyle(val color: Int, val bold: Boolean, val italic: Boolean, val underline: Boolean) {
    fun same(o: CharStyle) = color == o.color && bold == o.bold && italic == o.italic && underline == o.underline
}

/**
 * Color de un tramo al dibujar un [TextItem]. Como ForegroundColorSpan, pero respeta la opacidad del texto: esa opacidad se pone en el
 * alfa de la pintura base y un color de tramo opaco la borraría.
 */
internal class RunColorSpan(private val color: Int) : CharacterStyle(), UpdateAppearance {
    override fun updateDrawState(ds: TextPaint) {
        val a = ds.alpha
        ds.color = color
        ds.alpha = a * Color.alpha(color) / 255
    }
}

internal object RichText {
    /** Lo que se lee de un HTML: el texto sin etiquetas y sus tramos. */
    class Parsed(val text: String, val runs: List<TextRun>)

    /** Formato por carácter de un texto de [n] caracteres. */
    class Eff(val color: IntArray, val bold: BooleanArray, val italic: BooleanArray, val underline: BooleanArray)

    /** El formato del recuadro entero más los tramos que lo modifican (lo que queda al terminar de escribir). */
    class Flat(val color: Int, val bold: Boolean, val italic: Boolean, val underline: Boolean, val runs: List<TextRun>)

    private const val OPAQUE = 0xFF000000.toInt()

    // ---------- HTML sencillo ----------

    private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

    private fun esc(sb: StringBuilder, s: String, from: Int, to: Int) {
        for (i in from until to) {
            when (val ch = s[i]) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(ch)
            }
        }
    }

    /** El texto con sus tramos como HTML sencillo. "" si no hay tramos (el texto va solo, sin formato propio). */
    fun toHtml(text: String, runs: List<TextRun>): String {
        if (runs.isEmpty()) return ""
        val sb = StringBuilder()
        var pos = 0
        for (r in runs.sortedBy { it.start }) {
            val s = r.start.coerceIn(pos, text.length)
            val e = r.end.coerceIn(s, text.length)
            if (s > pos) esc(sb, text, pos, s)
            if (e > s) {
                if (r.color != null) sb.append("<font color=\"").append(hex(r.color)).append("\">")
                if (r.bold) sb.append("<b>")
                if (r.italic) sb.append("<i>")
                if (r.underline) sb.append("<u>")
                esc(sb, text, s, e)
                if (r.underline) sb.append("</u>")
                if (r.italic) sb.append("</i>")
                if (r.bold) sb.append("</b>")
                if (r.color != null) sb.append("</font>")
            }
            pos = e
        }
        if (pos < text.length) esc(sb, text, pos, text.length)
        return sb.toString()
    }

    private fun parseColor(attrs: String): Int? {
        val m = Regex("color\\s*=\\s*[\"']?([#A-Za-z0-9]+)[\"']?").find(attrs) ?: return null
        return try {
            Color.parseColor(m.groupValues[1]) or OPAQUE
        } catch (e: Exception) {
            null
        }
    }

    /** Lee el HTML sencillo de [toHtml]. null si está mal formado (el texto se queda sin formato en vez de fallar). */
    fun fromHtml(html: String): Parsed? {
        val text = StringBuilder()
        val runs = ArrayList<TextRun>()
        val colors = ArrayList<Int?>()
        var bold = 0
        var italic = 0
        var underline = 0
        var segStart = 0
        fun flush() {
            val e = text.length
            if (e > segStart) {
                val c = colors.lastOrNull { it != null }
                if (c != null || bold > 0 || italic > 0 || underline > 0) {
                    runs.add(TextRun(segStart, e, c, bold > 0, italic > 0, underline > 0))
                }
            }
            segStart = e
        }
        var i = 0
        val n = html.length
        while (i < n) {
            val ch = html[i]
            if (ch == '<') {
                val j = html.indexOf('>', i + 1)
                if (j < 0) return null
                val inner = html.substring(i + 1, j).trim()
                val closing = inner.startsWith("/")
                val body = if (closing) inner.substring(1).trim() else inner.removeSuffix("/").trim()
                val name = body.takeWhile { !it.isWhitespace() }.lowercase()
                flush()
                when (name) {
                    "font" -> if (closing) {
                        if (colors.isNotEmpty()) colors.removeAt(colors.size - 1)
                    } else colors.add(parseColor(body))
                    "b", "strong" -> bold = if (closing) maxOf(0, bold - 1) else bold + 1
                    "i", "em" -> italic = if (closing) maxOf(0, italic - 1) else italic + 1
                    "u" -> underline = if (closing) maxOf(0, underline - 1) else underline + 1
                    "br" -> if (!closing) {
                        text.append('\n')
                        segStart = text.length
                    }
                }
                i = j + 1
            } else if (ch == '&') {
                val j = html.indexOf(';', i + 1)
                val ent = if (j in (i + 2)..(i + 7)) html.substring(i + 1, j) else null
                val rep = when (ent) {
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos", "#39" -> "'"
                    "nbsp" -> " "
                    else -> null
                }
                if (rep != null) {
                    text.append(rep)
                    i = j + 1
                } else {
                    text.append(ch)
                    i++
                }
            } else {
                text.append(ch)
                i++
            }
        }
        flush()
        return Parsed(text.toString(), merge(runs))
    }

    /** Lee [html] solo si es el formato de [text] (mismo texto): si no, se ignora y el texto va sin formato propio. */
    fun parse(html: String, text: String): List<TextRun> {
        if (html.isEmpty()) return emptyList()
        val p = fromHtml(html) ?: return emptyList()
        return if (p.text == text) p.runs else emptyList()
    }

    /** Ordena, descarta los vacíos y junta los tramos seguidos con el mismo formato. */
    private fun merge(runs: List<TextRun>): List<TextRun> {
        val out = ArrayList<TextRun>()
        for (r in runs.sortedBy { it.start }) {
            if (r.end <= r.start) continue
            val last = out.lastOrNull()
            if (last != null && last.end == r.start && last.sameStyle(r)) {
                out[out.size - 1] = TextRun(last.start, r.end, last.color, last.bold, last.italic, last.underline)
            } else out.add(r)
        }
        return out
    }

    // ---------- Formato por carácter <-> recuadro + tramos ----------

    /** El formato de cada carácter: el del recuadro más lo que le suma su tramo. */
    fun effective(n: Int, baseColor: Int, baseBold: Boolean, baseItalic: Boolean, baseUnderline: Boolean, runs: List<TextRun>): Eff {
        val e = Eff(IntArray(n) { baseColor }, BooleanArray(n) { baseBold }, BooleanArray(n) { baseItalic }, BooleanArray(n) { baseUnderline })
        for (r in runs) {
            for (i in r.start.coerceIn(0, n) until r.end.coerceIn(0, n)) {
                if (r.color != null) e.color[i] = r.color
                if (r.bold) e.bold[i] = true
                if (r.italic) e.italic[i] = true
                if (r.underline) e.underline[i] = true
            }
        }
        return e
    }

    /**
     * Pasa el formato por carácter de [from, to) a recuadro + tramos. Lo que tiene TODO el texto va al recuadro (color más repetido, o
     * [preferred] si empata; negrita, itálica o subrayado solo si todas las letras lo tienen); lo demás, en tramos. Así, si se seleccionó
     * todo el texto y se cambió el color, el recuadro entero cambia de color, y un texto sin cambios vuelve a salir igual.
     */
    fun flatten(e: Eff, from: Int, to: Int, preferred: Int): Flat {
        val n = to - from
        if (n <= 0) return Flat(preferred, false, false, false, emptyList())
        val counts = LinkedHashMap<Int, Int>()
        for (i in from until to) counts[e.color[i]] = (counts[e.color[i]] ?: 0) + 1
        val max = counts.values.maxOrNull() ?: 0
        val baseColor = if (counts[preferred] == max) preferred else counts.entries.first { it.value == max }.key
        var allBold = true
        var allItalic = true
        var allUnder = true
        for (i in from until to) {
            if (!e.bold[i]) allBold = false
            if (!e.italic[i]) allItalic = false
            if (!e.underline[i]) allUnder = false
        }
        val runs = ArrayList<TextRun>()
        var i = from
        while (i < to) {
            val c = if (e.color[i] != baseColor) e.color[i] or OPAQUE else null
            val b = e.bold[i] && !allBold
            val ita = e.italic[i] && !allItalic
            val u = e.underline[i] && !allUnder
            var j = i + 1
            while (j < to) {
                val c2 = if (e.color[j] != baseColor) e.color[j] or OPAQUE else null
                if (c2 != c || (e.bold[j] && !allBold) != b || (e.italic[j] && !allItalic) != ita || (e.underline[j] && !allUnder) != u) break
                j++
            }
            if (c != null || b || ita || u) runs.add(TextRun(i - from, j - from, c, b, ita, u))
            i = j
        }
        return Flat(baseColor, allBold, allItalic, allUnder, merge(runs))
    }

    // ---------- Cuadro de escritura (EditText) ----------

    /**
     * El texto para el cuadro de escritura con TODO su formato explícito en tramos (color, negrita, itálica, subrayado de cada letra):
     * el cuadro va con la fuente normal y estos tramos lo visten. [flatten] hace el camino de vuelta.
     */
    fun toEditorText(
        text: String, baseColor: Int, baseBold: Boolean, baseItalic: Boolean, baseUnderline: Boolean, runs: List<TextRun>
    ): SpannableStringBuilder {
        val sb = SpannableStringBuilder(text)
        val n = text.length
        val e = effective(n, baseColor, baseBold, baseItalic, baseUnderline, runs)
        var i = 0
        while (i < n) {
            var j = i + 1
            while (j < n && e.color[j] == e.color[i]) j++
            sb.setSpan(ForegroundColorSpan(e.color[i]), i, j, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            i = j
        }
        fun flag(a: BooleanArray, make: () -> Any) {
            var k = 0
            while (k < n) {
                if (!a[k]) {
                    k++
                    continue
                }
                var m = k + 1
                while (m < n && a[m]) m++
                sb.setSpan(make(), k, m, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                k = m
            }
        }
        flag(e.bold) { StyleSpan(Typeface.BOLD) }
        flag(e.italic) { StyleSpan(Typeface.ITALIC) }
        flag(e.underline) { UnderlineSpan() }
        return sb
    }

    /** Formato por carácter de [ed] (de 0 a su largo). Lo que no tiene color propio usa [baseColor]. */
    fun readStyles(ed: Spanned, baseColor: Int): Eff {
        val n = ed.length
        val e = Eff(IntArray(n) { baseColor }, BooleanArray(n), BooleanArray(n), BooleanArray(n))
        for (sp in ed.getSpans(0, n, ForegroundColorSpan::class.java)) {
            for (i in ed.getSpanStart(sp).coerceAtLeast(0) until ed.getSpanEnd(sp).coerceAtMost(n)) e.color[i] = sp.foregroundColor or OPAQUE
        }
        for (sp in ed.getSpans(0, n, StyleSpan::class.java)) {
            val b = sp.style and Typeface.BOLD != 0
            val ita = sp.style and Typeface.ITALIC != 0
            for (i in ed.getSpanStart(sp).coerceAtLeast(0) until ed.getSpanEnd(sp).coerceAtMost(n)) {
                if (b) e.bold[i] = true
                if (ita) e.italic[i] = true
            }
        }
        for (sp in ed.getSpans(0, n, UnderlineSpan::class.java)) {
            for (i in ed.getSpanStart(sp).coerceAtLeast(0) until ed.getSpanEnd(sp).coerceAtMost(n)) e.underline[i] = true
        }
        return e
    }

    /** El formato del carácter [i] de [ed] (el último si [i] se pasa; [fallback] si no hay texto). */
    fun styleAt(ed: Spanned, i: Int, fallback: CharStyle): CharStyle {
        val n = ed.length
        if (n == 0) return fallback
        val k = i.coerceIn(0, n - 1)
        var color = fallback.color
        var bold = false
        var italic = false
        var underline = false
        for (sp in ed.getSpans(k, k + 1, ForegroundColorSpan::class.java)) color = sp.foregroundColor or OPAQUE
        for (sp in ed.getSpans(k, k + 1, StyleSpan::class.java)) {
            if (sp.style and Typeface.BOLD != 0) bold = true
            if (sp.style and Typeface.ITALIC != 0) italic = true
        }
        if (ed.getSpans(k, k + 1, UnderlineSpan::class.java).isNotEmpty()) underline = true
        return CharStyle(color, bold, italic, underline)
    }

    /** Quita de [s, e) los tramos que [match] elige, dejando lo que sobresale por los lados (los tramos del mismo tipo no se solapan). */
    private fun <T : Any> clear(ed: Editable, s: Int, e: Int, type: Class<T>, match: (T) -> Boolean, copy: (T) -> T) {
        for (sp in ed.getSpans(s, e, type)) {
            if (!match(sp)) continue
            val a = ed.getSpanStart(sp)
            val b = ed.getSpanEnd(sp)
            val fl = ed.getSpanFlags(sp)
            ed.removeSpan(sp)
            if (a < s) ed.setSpan(copy(sp), a, s, fl)
            if (b > e) ed.setSpan(copy(sp), e, b, fl)
        }
    }

    /** Pone [color] a las letras [s, e). */
    fun applyColor(ed: Editable, s: Int, e: Int, color: Int) {
        if (e <= s) return
        clear(ed, s, e, ForegroundColorSpan::class.java, { true }, { ForegroundColorSpan(it.foregroundColor) })
        ed.setSpan(ForegroundColorSpan(color or OPAQUE), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Pone o quita negrita ([kind] 0), itálica (1) o subrayado (2) a las letras [s, e). */
    fun applyFlag(ed: Editable, s: Int, e: Int, kind: Int, on: Boolean) {
        if (e <= s) return
        when (kind) {
            2 -> {
                clear(ed, s, e, UnderlineSpan::class.java, { true }, { UnderlineSpan() })
                if (on) ed.setSpan(UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            else -> {
                val bit = if (kind == 0) Typeface.BOLD else Typeface.ITALIC
                clear(ed, s, e, StyleSpan::class.java, { it.style and bit != 0 }, { StyleSpan(it.style) })
                if (on) ed.setSpan(StyleSpan(bit), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    /** Aplica el formato [st] a las letras [s, e) (lo que se acaba de escribir o pegar). */
    fun applyStyle(ed: Editable, s: Int, e: Int, st: CharStyle) {
        applyColor(ed, s, e, st.color)
        applyFlag(ed, s, e, 0, st.bold)
        applyFlag(ed, s, e, 1, st.italic)
        applyFlag(ed, s, e, 2, st.underline)
    }

    // ---------- Dibujo (TextItem) ----------

    /** El texto del [TextItem] para el StaticLayout: con los tramos puestos como spans (solo lo que suman al formato del recuadro). */
    fun layoutText(text: String, baseBold: Boolean, baseItalic: Boolean, baseUnderline: Boolean, runs: List<TextRun>): CharSequence {
        if (runs.isEmpty()) return text
        val sp = android.text.SpannableString(text)
        for (r in runs) {
            val s = r.start.coerceIn(0, text.length)
            val e = r.end.coerceIn(s, text.length)
            if (e <= s) continue
            if (r.color != null) sp.setSpan(RunColorSpan(r.color), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (r.bold && !baseBold) sp.setSpan(StyleSpan(Typeface.BOLD), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (r.italic && !baseItalic) sp.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (r.underline && !baseUnderline) sp.setSpan(UnderlineSpan(), s, e, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sp
    }
}
