package com.alonotes.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.ColorUtils
import kotlin.math.max

/**
 * Patrones de fondo de hoja dibujados por código (sin imágenes): cuadrícula (cada 5 mm), puntos (cada 5 mm) y rayas (renglones cada
 * 7 mm). Se dibujan en vectores (drawLines y drawPoints) sobre el color de la hoja y en el mismo espacio en mm que todo lo demás, así que
 * se ven nítidos con cualquier zoom, no ocupan memoria de imagen ni archivos y no hay nada que guardar: la hoja solo recuerda cuál es
 * ("bp" en su JSON). El color de las marcas se adapta al fondo (azul grisáceo sobre claros, blanco tenue sobre oscuros).
 */
internal object PagePattern {
    const val NONE = 0
    const val GRID = 1
    const val DOTS = 2
    const val LINES = 3

    val names = arrayOf("Cuadrícula", "Puntos", "Rayas")

    private const val GRID_MM = 5f
    private const val DOT_MM = 5f
    private const val LINE_MM = 7f
    private const val LINE_FIRST_MM = 10f

    // Puntos (en mm) ya calculados por patrón y tamaño de hoja: se dibujan en cada cuadro, no se recalculan.
    private val cache = HashMap<String, FloatArray>()

    @Synchronized
    private fun points(pattern: Int, w: Float, h: Float): FloatArray {
        val key = "$pattern|$w|$h"
        cache[key]?.let { return it }
        if (cache.size > 8) cache.clear()
        val out = ArrayList<Float>()
        when (pattern) {
            GRID -> {
                var x = GRID_MM
                while (x < w - 0.01f) {
                    out.add(x); out.add(0f); out.add(x); out.add(h)
                    x += GRID_MM
                }
                var y = GRID_MM
                while (y < h - 0.01f) {
                    out.add(0f); out.add(y); out.add(w); out.add(y)
                    y += GRID_MM
                }
            }
            DOTS -> {
                var y = DOT_MM
                while (y < h - 0.01f) {
                    var x = DOT_MM
                    while (x < w - 0.01f) {
                        out.add(x); out.add(y)
                        x += DOT_MM
                    }
                    y += DOT_MM
                }
            }
            LINES -> {
                var y = LINE_FIRST_MM
                while (y < h - 0.01f) {
                    out.add(0f); out.add(y); out.add(w); out.add(y)
                    y += LINE_MM
                }
            }
        }
        val arr = out.toFloatArray()
        cache[key] = arr
        return arr
    }

    /** Color de las marcas según el fondo [bg]: oscuras y suaves sobre fondos claros, blancas y tenues sobre oscuros. */
    private fun ink(bg: Int): Int =
        if (ColorUtils.calculateLuminance(bg) > 0.5) Color.argb(110, 70, 100, 140) else Color.argb(100, 255, 255, 255)

    /**
     * Dibuja el patrón en [c] para una hoja de [wMm] x [hMm] mm que ocupa [pxPerMm] píxeles por mm (desde la esquina superior izquierda).
     * El grosor de las marcas nunca baja de ~1 px para que no desaparezcan con poco zoom.
     */
    fun draw(c: Canvas, wMm: Float, hMm: Float, pxPerMm: Float, pattern: Int, bg: Int) {
        if (pattern == NONE || pxPerMm <= 0f) return
        val pts = points(pattern, wMm, hMm)
        if (pts.isEmpty()) return
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = ink(bg)
        val n = c.save()
        c.scale(pxPerMm, pxPerMm)
        if (pattern == DOTS) {
            p.strokeCap = Paint.Cap.ROUND
            p.strokeWidth = max(0.7f, 1.6f / pxPerMm) // diámetro del punto
            c.drawPoints(pts, p)
        } else {
            p.strokeWidth = max(0.15f, 1.1f / pxPerMm)
            c.drawLines(pts, p)
        }
        c.restoreToCount(n)
    }
}
