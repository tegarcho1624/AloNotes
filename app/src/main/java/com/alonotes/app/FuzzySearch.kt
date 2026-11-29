package com.alonotes.app

import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/**
 * Búsqueda difusa con puntuación para la biblioteca (estilo Alouncher). Sin dependencias de Android.
 *
 * Todo se compara "plegado": sin mayúsculas ni acentos, carácter a carácter (el texto plegado mide lo mismo que el original,
 * así los índices de las marcas sirven para resaltar el nombre tal como se ve). Prioridades (mayor puntuación = más arriba):
 *  1. El nombre es exactamente el texto ........................ 1100
 *  2. El nombre EMPIEZA con el texto ........................... 901..1000 (más corto = más arriba)
 *  3. Una PALABRA del nombre empieza con el texto .............. 601..700  (más cerca del inicio = más arriba)
 *  4. El nombre CONTIENE el texto en cualquier parte ........... 401..500  (más cerca del inicio = más arriba)
 *  5. Difusa: las letras aparecen en orden, juntas (mín. 3) .... 1..300    (más seguidas / en inicios de palabra = más arriba)
 * Con varias palabras ("mis not") primero se prueba la frase completa (1 a 4) y, si no, TODAS las palabras deben aparecer
 * (cada una con las mismas reglas); la puntuación es el promedio menos 30.
 */
internal object FuzzySearch {
    class Result(val score: Int, val marks: BooleanArray)

    private const val MIN_FUZZY = 3 // con menos letras la búsqueda difusa traería casi todo

    /** Pliega un texto: minúsculas y sin acentos, sin cambiar su longitud. */
    fun fold(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val lc = ch.lowercaseChar()
            val d = Normalizer.normalize(lc.toString(), Normalizer.Form.NFD)
            sb.append(if (d.isNotEmpty()) d[0] else lc)
        }
        return sb.toString()
    }

    /** Lo que se escribió, listo para [match]: plegado, sin espacios de más. */
    fun prepare(raw: String): String = fold(raw).trim().replace(Regex("\\s+"), " ")

    /**
     * [q] viene de [prepare]; [n] es el nombre ya plegado con [fold]. Devuelve null si no coincide; si coincide, la puntuación y
     * las posiciones del nombre que coincidieron (para resaltarlas).
     */
    fun match(q: String, n: String): Result? {
        if (q.isEmpty() || n.isEmpty()) return null
        single(q, n)?.let { return it }
        if (q.indexOf(' ') < 0) return null
        val toks = q.split(' ').filter { it.isNotEmpty() }.take(6)
        if (toks.size < 2) return null
        var sum = 0
        val marks = BooleanArray(n.length)
        for (t in toks) {
            val r = single(t, n) ?: return null
            sum += r.score
            for (i in marks.indices) if (r.marks[i]) marks[i] = true
        }
        return Result(max(1, sum / toks.size - 30), marks)
    }

    private fun marks(len: Int, from: Int, count: Int): BooleanArray {
        val m = BooleanArray(len)
        for (k in from until min(len, from + count)) m[k] = true
        return m
    }

    private fun single(q: String, n: String): Result? {
        val ql = q.length
        if (n == q) return Result(1100, marks(n.length, 0, ql))
        if (n.startsWith(q)) return Result(1000 - min(n.length - ql, 99), marks(n.length, 0, ql))
        // Una palabra del nombre empieza con el texto ("not" en "mis notas")
        var i = n.indexOf(q, 1)
        while (i >= 1) {
            if (!n[i - 1].isLetterOrDigit()) return Result(700 - min(i, 99), marks(n.length, i, ql))
            i = n.indexOf(q, i + 1)
        }
        // Lo contiene en cualquier parte
        val c = n.indexOf(q)
        if (c >= 0) return Result(500 - min(c, 99), marks(n.length, c, ql))
        if (ql >= MIN_FUZZY && q.indexOf(' ') < 0) return fuzzy(q, n)
        return null
    }

    /**
     * Las letras de [q] aparecen en [n] en orden ("mnt" en "mis notas"). Se prueba desde cada aparición de la primera letra y se
     * queda la mejor; el tramo cubierto no puede pasar de 3 veces el largo del texto (si no, coincidiría con casi cualquier cosa).
     */
    private fun fuzzy(q: String, n: String): Result? {
        var best: Result? = null
        var s = n.indexOf(q[0])
        while (s >= 0) {
            val m = BooleanArray(n.length)
            var qi = 0
            var last = -1
            var consec = 0
            var wordHits = 0
            var i = s
            while (i < n.length && qi < q.length) {
                if (n[i] == q[qi]) {
                    m[i] = true
                    if (last >= 0 && last == i - 1) consec++
                    if (i == 0 || !n[i - 1].isLetterOrDigit()) wordHits++
                    last = i
                    qi++
                }
                i++
            }
            if (qi == q.length) {
                val span = last - s + 1
                if (span <= q.length * 3) {
                    val sc = (100 + consec * 8 + wordHits * 10 - (span - q.length) * 3).coerceIn(1, 300)
                    val b = best
                    if (b == null || sc > b.score) best = Result(sc, m)
                }
            }
            s = n.indexOf(q[0], s + 1)
        }
        return best
    }
}
