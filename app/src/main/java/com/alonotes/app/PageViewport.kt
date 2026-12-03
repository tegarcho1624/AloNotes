package com.alonotes.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Área de hojas del editor, con dos vistas:
 *  - Una hoja (Single Page View / Fit to Screen): la hoja actual centrada y ajustada a la pantalla.
 *    Sin herramienta: un dedo desliza para cambiar de hoja (a la izquierda = siguiente, a la derecha
 *    = anterior). Pellizco = zoom (mínimo 25 % del ajuste), dos dedos = rotar (solo visual, no se
 *    guarda), con zoom un dedo mueve la hoja, doble toque = restablecer.
 *    Con herramienta (lápiz o borrador): un dedo o el stylus dibuja/borra; dos dedos siguen
 *    haciendo zoom, rotación y desplazamiento. Si se usa stylus, los dedos sueltos (la palma) se ignoran.
 *  - Continua (Continuous Scroll / Multi-page): todas las hojas en columna; solo lectura.
 * Los trazos se guardan en milímetros de la hoja, así que no dependen del zoom ni de la rotación.
 */
internal class PageViewport(ctx: Context) : FrameLayout(ctx) {
    class Spec(val wMm: Float, val hMm: Float, val bg: Int, val pattern: Int = 0)

    var continuous = false
        private set
    var index = 0
        private set
    var onPage: (() -> Unit)? = null

    /** 0 ninguna, 1 lápiz, 2 borrador, 3 marca texto, 4 seleccionar, 5 formas, 6 texto (solo en la vista de una hoja). */
    var tool = 0
        set(v) {
            if (v != field) {
                finishText() // si se estaba escribiendo un texto, se guarda antes de cambiar de herramienta
                stopEyedropper()
                cancelStroke()
                endManip()
                if (v != 4) {
                    cancelCrop()
                    selItem = null
                    multiSel.clear()
                }
            }
            field = v
            updateMore()
            invalidate()
        }
    var strokes: DocStrokes? = null
    var onChanged: ((Int) -> Unit)? = null

    /** Pide al editor mostrar el menú de enlace de la imagen o el trazo seleccionado. */
    var onEditLink: ((Linkable) -> Unit)? = null

    /** Se tocó una imagen o un trazo con enlace (herramienta lápiz, marcador o ninguna): el editor lo abre. */
    var onOpenLink: ((Linkable) -> Unit)? = null

    private var downTime = 0L
    private var linkCand: SelectableItem? = null // imagen o trazo con enlace bajo el dedo
    private var linkHint: SelectableItem? = null // ... ya mantenido un momento: se muestra el ícono de cadena
    private val linkHintRun = Runnable {
        linkHint = linkCand
        invalidate()
    }

    /** Se llama al completarse una acción, con la foto de la hoja de ANTES (para el historial de deshacer). */
    var onRecord: ((PageSnap) -> Unit)? = null

    private fun snapNow(): PageSnap? = strokes?.page(index)?.snapshot()

    /** Se llama al terminar de mover, redimensionar o girar un elemento (hay que guardar las capas). */
    var onItemsChanged: (() -> Unit)? = null

    /** Elemento seleccionado (herramienta Seleccionar). Con varios seleccionados es null y se usa [multiSel]. */
    private var selItem: SelectableItem? = null

    /** Selección múltiple (2 o más): su caja de grupo es [grpB] con el giro [grpRot]. */
    private val multiSel = ArrayList<SelectableItem>()
    private val grpB = RectF()
    private var grpRot = 0f
    private val gB0 = RectF()
    private var gRot0 = 0f
    private val gStart = ArrayList<FloatArray>() // por objeto: l, t, r, b, giro al empezar el gesto
    private val gMat = Matrix() // transformación del grupo (mm de la hoja): la usan los trazos del grupo mientras dura el gesto
    private var gHasStrokes = false

    /** ¿Hay algo seleccionado (imagen o trazo, uno o varios)? Con algo seleccionado la barra muestra los 7 íconos de selección. */
    val hasSelection: Boolean get() = selItem != null || multiSel.isNotEmpty()

    /** Avisa al editor cuando se pasa de "nada seleccionado" a "hay selección" o al revés (para mostrar u ocultar los íconos de selección). */
    var onSelectionChanged: ((Boolean) -> Unit)? = null
    private var lastHasSel = false

    private fun notifySelection() {
        val has = hasSelection
        if (has == lastHasSel) return
        lastHasSel = has
        onSelectionChanged?.invoke(has)
    }

    /** ¿Está activo un modo de recorte (rectangular o libre)? Las acciones de selección no deben aplicarse mientras tanto. */
    val inCropMode: Boolean get() = cropMode || lassoMode

    // Modo recorte: el recuadro pasa a ser la ventana de recorte; la imagen se mueve por debajo.
    private var cropMode = false
    private var cropImg: ImageItem? = null
    private val cropB = RectF() // ventana de recorte (mm de la hoja, con el giro de la imagen)
    private val cropOrig = RectF() // posición de la imagen al entrar (para cancelar)
    private var cropBar: View? = null

    // Modo recorte libre (lazo): el trazo vive en mm de la hoja, así no depende del zoom ni de la rotación de la vista.
    private var lassoMode = false
    private var lassoImg: ImageItem? = null
    private val lassoPts = ArrayList<Float>() // x, y, x, y...
    private var lassoClosed = false

    /** Botón flotante de 3 puntos, anclado al lado izquierdo del recuadro de selección. */
    private var more: View? = null

    /** Botón flotante de candado: ocupa el lugar del de 3 puntos cuando la imagen seleccionada está bloqueada. */
    private var lockBtn: View? = null

    private var specs: List<Spec> = emptyList()
    private var single: PageView? = null
    private var column: LinearLayout? = null

    // Transformación visual actual.
    private var z = 1f
    private var rot = 0f
    private var tx = 0f
    private var ty = 0f

    private val d = resources.displayMetrics.density
    private val scroller = OverScroller(ctx)
    private var vel: VelocityTracker? = null
    private var mode = 0 // 0 nada, 1 un dedo, 2 dos dedos
    private var multi = false
    private var lx = 0f
    private var ly = 0f
    private var sx = 0f
    private var sy = 0f
    private var pDist = 0f
    private var pAng = 0f
    private var pMx = 0f
    private var pMy = 0f
    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            resetView()
            return true
        }
    })

    /** El editor rehace la barra: se abrió un texto existente y su estilo (tamaño, fuente...) ya está en TextStore. */
    var onTextStyle: (() -> Unit)? = null

    // Texto (herramienta 6): cuadro de edición flotante. editAx/editAy = punto izquierdo-centro del texto en la hoja (mm).
    private var editor: EditText? = null
    private var editItem: TextItem? = null // null = texto nuevo
    private var editAx = 0f
    private var editAy = 0f
    private var editRot = 0f
    private var editTopLeft = false // true: (editAx, editAy) es la esquina superior izquierda del recuadro (texto existente)
    private var editColor = 0 // color del recuadro: el de las letras que no tienen color propio

    // Formato de lo que se escribe a continuación (como en Word): el de la letra anterior al cursor, o el que se eligió en la barra.
    private var editStyle = CharStyle(0xFF000000.toInt(), false, false, false)

    // Dentro de un cambio de texto del cuadro: lo escrito aún no tiene su formato y la selección que se mueve no cuenta.
    private var editChanging = false
    private var swallowTouch = false

    /**
     * Modo "Mover capa" (lo activa el panel de capas): arrastrar un dedo por la hoja mueve todos los objetos de la capa seleccionada
     * (trazos, imágenes y textos) a la vez; mientras está activo no se dibuja ni se selecciona.
     */
    var layerMoveMode = false
        set(v) {
            if (field != v) {
                if (!v) endManip()
                field = v
            }
        }

    // Mover capa: punto de partida (mm), límites de sus trazos y los objetos que se mueven con su recuadro inicial.
    private var lmX0 = 0f
    private var lmY0 = 0f
    private var lmPre: PageSnap? = null
    private var lmHasStrokes = false
    private var lmMinX = 0f
    private var lmMinY = 0f
    private var lmMaxX = 0f
    private var lmMaxY = 0f
    private val lmItems = ArrayList<SelectableItem>()
    private val lmB0 = ArrayList<RectF>()

    /** Forma de la herramienta formas (5): [ShapeGen.LINE], [ShapeGen.RECT] o [ShapeGen.CIRCLE]. La elige el editor. */
    var shape = ShapeGen.LINE

    // Formas: punto de inicio del arrastre (mm de la hoja); shapeOn = el arrastre empezó dentro de la hoja.
    private var shapeOn = false
    private var shapeX0 = 0f
    private var shapeY0 = 0f

    // Dibujo.
    private var penDown = false
    private var live: FloatList? = null
    private var erasing = false
    private var erasedDirty = false
    private var erasePre: PageSnap? = null // la hoja antes de empezar a borrar (se registra si algo cambió)
    private var manipPre: PageSnap? = null // la hoja antes de mover/redimensionar/girar

    // Pellizco sobre la imagen seleccionada (herramienta Seleccionar): escala la imagen desde su centro en vez de hacer zoom a la hoja.
    private var pinchImg: ImageItem? = null
    private val pinchB0 = RectF() // recuadro de la imagen al empezar el pellizco
    private var pinchD0 = 0f // distancia entre los dedos al empezar
    private var pinchPre: PageSnap? = null // la hoja antes del pellizco (UN paso del historial al soltar)
    private var pinchMoved = false
    private var lastStylusT = -10000L
    private var penType = 0
    private var penColor = 0
    private var penW = 0.8f
    private var penK = 1f
    private var eraserR = 4f
    private var sxm = 0f // posición suavizada (mm)
    private var sym = 0f
    private var lastX = 0f // último punto crudo (mm)
    private var lastY = 0f
    private var lastT = 0L
    private var lastP = 0.7f
    private var eLX = 0f
    private var eLY = 0f

    private fun dp(v: Number) = (v.toFloat() * d).roundToInt()
    private fun minZ() = if (continuous) 1f else 0.25f
    private val maxZ = 5f

    // Selección y transformación.
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var manip = 0 // 0 nada, 1 mover, 2 redimensionar, 3 girar
    private var mHandle = -1
    private var mP0x = 0f
    private var mP0y = 0f
    private var mRot0 = 0f
    private var mAng0 = 0f
    private var mMoved = false
    private val mB0 = RectF()
    private val ovStroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ovFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ovText = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ovDash = DashPathEffect(floatArrayOf(10f * d, 6f * d), 0f)

    private companion object {
        const val M_MOVE = 1
        const val M_RESIZE = 2
        const val M_ROTATE = 3
        const val M_CROP_RESIZE = 4
        const val M_CROP_MOVE = 5
        const val M_LASSO = 6
        const val M_GMOVE = 7
        const val M_GRESIZE = 8
        const val M_GROT = 9
        const val M_LMOVE = 10 // mover toda la capa seleccionada

        // Tiradores: 0 sup-izq, 1 sup, 2 sup-der, 3 izq, 4 der, 5 inf-izq, 6 inf, 7 inf-der (8 = círculo de giro).
        val HX = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
        val HY = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
    }

    init {
        ovStroke.style = Paint.Style.STROKE
        ovStroke.strokeWidth = 2f * d
        ovFill.style = Paint.Style.FILL
        ovText.textSize = 16f * d
        ovText.textAlign = Paint.Align.CENTER
        ovText.setShadowLayer(3f * d, 0f, 0f, 0xFF000000.toInt())
    }

    // ---------- API ----------

    fun restore(cont: Boolean, idx: Int) {
        continuous = cont
        index = idx
    }

    fun setPages(list: List<Spec>) {
        finishText()
        cancelStroke()
        endManip()
        cancelCrop()
        selItem = null
        multiSel.clear()
        specs = list
        index = index.coerceIn(0, max(0, list.size - 1))
        resetTransform()
        rebuild()
    }

    fun setMode(cont: Boolean) {
        if (cont == continuous) return
        cancelStroke()
        if (continuous) index = visibleIndex()
        continuous = cont
        if (cont) tool = 0
        resetTransform()
        rebuild()
        onPage?.invoke()
    }

    fun resetView() {
        z = 1f
        rot = 0f
        tx = 0f
        ty = 0f
        scroller.forceFinished(true)
        if (continuous) scrollToIndex(index) else applyTransform()
    }

    /** Vuelve a dibujar la hoja actual (por ejemplo, tras cambiar o eliminar una capa). */
    fun refreshPage() {
        val s = selItem
        if (s != null && !itemExists(s)) {
            cancelCrop()
            selItem = null
            manip = 0
        }
        if (multiSel.isNotEmpty()) {
            val alive = aliveKeys() // una sola pasada por la hoja (con muchos trazos, buscar uno por uno sería lento)
            multiSel.retainAll { alive.contains(if (it is StrokeItem) it.src else it) }
            if (multiSel.size == 1) {
                selItem = multiSel[0]
                multiSel.clear()
            } else if (multiSel.isNotEmpty()) {
                computeGroup()
            }
        }
        single?.invalidate()
        updateMore()
        invalidate()
    }

    /** Objetos seleccionados (uno o varios). */
    fun currentSelection(): List<SelectableItem> {
        if (multiSel.isNotEmpty()) return ArrayList(multiSel)
        val one = selItem
        return if (one != null) listOf(one) else emptyList()
    }

    /** Selecciona [items] (de la hoja actual): ninguno, uno (selección normal) o varios (recuadro de grupo). */
    fun setSelection(items: List<SelectableItem>) {
        resetTextGestures()
        cancelCrop()
        clearGroupLift()
        manip = 0
        multiSel.clear()
        selItem = null
        if (items.size == 1) {
            selItem = items[0]
        } else if (items.size > 1) {
            multiSel.addAll(items)
            computeGroup()
        }
        updateMore()
        single?.invalidate()
        invalidate()
    }

    /** Selecciona todos los objetos (imágenes, textos y trazos, sin bloquear) de la capa actual. Devuelve cuántos son. */
    fun selectAll(): Int {
        val pl = strokes?.page(index) ?: return 0
        val ly = pl.layers[pl.selected]
        if (ly.isLocked) return 0 // en una capa bloqueada no se selecciona nada
        val items = ArrayList<SelectableItem>()
        for (im in ly.items) if (!im.isLocked) items.add(im)
        for (t in ly.texts) if (!t.isLocked) items.add(t)
        for (st in ly.canvas) if (!st.locked) items.add(StrokeItem(st))
        setSelection(items)
        return items.size
    }

    /** Los trazos e imágenes que existen ahora en la hoja actual (por identidad). */
    private fun aliveKeys(): HashSet<Any> {
        val out = HashSet<Any>()
        val pl = strokes?.page(index) ?: return out
        for (ly in pl.layers) {
            if (ly.isLocked) continue
            out.addAll(ly.canvas)
            out.addAll(ly.items)
            out.addAll(ly.texts)
        }
        return out
    }

    /** Ids de lo seleccionado (para volver a seleccionarlo después de deshacer o rehacer). */
    fun selectedIds(): List<String> = currentSelection().map { it.id }

    /** Tras restaurar la hoja los objetos son nuevos: vuelve a seleccionar los de esos ids (si siguen y la herramienta es Seleccionar). */
    fun reselect(ids: List<String>) {
        val found = ArrayList<SelectableItem>()
        val pl = strokes?.page(index)
        if (tool == 4 && pl != null && ids.isNotEmpty()) {
            val idSet = HashSet<String>(ids)
            for (ly in pl.layers) {
                for (im in ly.items) if (idSet.contains(im.id)) found.add(im)
                for (t in ly.texts) if (idSet.contains(t.id)) found.add(t)
                for (st in ly.canvas) if (idSet.contains("s" + st.uid)) found.add(StrokeItem(st))
            }
        }
        setSelection(found)
    }

    /** Caja que abarca a todos los objetos de la selección múltiple (sin giro al empezar). */
    private fun computeGroup() {
        var x0 = Float.MAX_VALUE
        var y0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE
        var y1 = -Float.MAX_VALUE
        for (im in multiSel) {
            val b = im.bounds
            for (k in 0 until 4) {
                val p = Xf.toPage(
                    b.centerX(), b.centerY(), im.rotation,
                    (if (k % 2 == 0) -1 else 1) * b.width() / 2f, (if (k < 2) -1 else 1) * b.height() / 2f
                )
                if (p[0] < x0) x0 = p[0]
                if (p[0] > x1) x1 = p[0]
                if (p[1] < y0) y0 = p[1]
                if (p[1] > y1) y1 = p[1]
            }
        }
        grpB.set(x0, y0, x1, y1)
        grpRot = 0f
    }

    /** Sale de los modos de recorte y suelta cualquier gesto, sin cambios (antes de deshacer o rehacer). */
    fun cancelModes() {
        finishText()
        resetTextGestures()
        cancelCrop()
        clearGroupLift()
        manip = 0
        mMoved = false
        manipPre = null
    }

    /** Tamaño de la hoja actual (mm), o null si no hay hojas. */
    fun pageSpec(): Spec? = specs.getOrNull(index)

    /** Selecciona un elemento de la hoja actual (null = quitar la selección). */
    fun selectItem(item: SelectableItem?) {
        resetTextGestures()
        cancelCrop()
        clearGroupLift()
        multiSel.clear()
        selItem = item
        manip = 0
        single?.invalidate()
        updateMore()
        invalidate()
    }

    fun prevPage() = goToPage(index - 1)
    fun nextPage() = goToPage(index + 1)

    fun goToPage(i: Int) {
        if (i < 0 || i >= specs.size || i == index) return
        finishText()
        if (continuous) {
            index = i
            scrollToIndex(i)
            onPage?.invoke()
        } else {
            goTo(i, i > index)
        }
    }

    // ---------- Construcción ----------

    private fun resetTransform() {
        z = 1f
        rot = 0f
        tx = 0f
        ty = 0f
        scroller.forceFinished(true)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        // Se reconstruye justo después del layout: añadir hojas en pleno layout las dejaba sin medir.
        if (w > 0 && h > 0) post { rebuild() }
    }

    private fun pageAt(i: Int): PageView {
        val sp = specs[i]
        return PageView(context, sp) { strokes?.page(i) }
    }

    private fun rebuild() {
        cancelStroke()
        val ed = editor // el cuadro de escritura sobrevive a la reconstrucción de la vista (por ejemplo, si cambia el tamaño)
        removeAllViews()
        single = null
        column = null
        if (specs.isEmpty() || width == 0 || height == 0) return
        if (!continuous) {
            val i = index.coerceIn(0, specs.size - 1)
            val sp = specs[i]
            val k = min(width / sp.wMm, height / sp.hMm)
            val v = pageAt(i)
            addView(v, LayoutParams((sp.wMm * k).roundToInt(), (sp.hMm * k).roundToInt(), Gravity.CENTER))
            single = v
            attachMore()
            attachCropBar()
        } else {
            val col = LinearLayout(context)
            col.orientation = LinearLayout.VERTICAL
            col.gravity = Gravity.CENTER_HORIZONTAL
            col.setPadding(0, dp(24), 0, dp(24))
            val base = min(width - dp(64), dp(720)).toFloat()
            var totalH = dp(24) * 2
            for ((i, sp) in specs.withIndex()) {
                val k = base / max(sp.wMm, sp.hMm)
                val v = pageAt(i)
                val ph = (sp.hMm * k).roundToInt()
                val lp = LinearLayout.LayoutParams((sp.wMm * k).roundToInt(), ph)
                lp.bottomMargin = dp(20)
                col.addView(v, lp)
                totalH += ph + dp(20)
            }
            // Altura exacta (hoja 1 arriba, última abajo) para poder desplazarse.
            addView(col, LayoutParams(width, totalH))
            column = col
            col.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or2: Int, ob: Int
                ) {
                    col.removeOnLayoutChangeListener(this)
                    scrollToIndex(index)
                }
            })
        }
        applyTransform()
        if (ed != null && editor === ed && !continuous) {
            single?.hiddenText = editItem
            addView(ed, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            post {
                layoutEditor()
                ed.requestFocus()
            }
        }
    }

    // ---------- Geometría ----------

    private fun visibleIndex(): Int {
        val col = column ?: return index
        val cy = (height / 2f - ty) / z
        var best = 0
        for (i in 0 until col.childCount) {
            best = i
            if (col.getChildAt(i).bottom >= cy) break
        }
        return best
    }

    private fun scrollToIndex(i: Int) {
        val col = column ?: return
        if (i < 0 || i >= col.childCount) return
        val c = col.getChildAt(i)
        ty = height / 2f - (c.top + c.height / 2f) * z
        clamp()
        applyTransform()
    }

    /** Límites de desplazamiento de la vista continua: [minX, maxX, minY, maxY]. */
    private fun contBounds(): FloatArray {
        val col = column ?: return floatArrayOf(0f, 0f, 0f, 0f)
        val cw = col.width * z
        val ch = col.height * z
        val minX = if (cw > width) width - cw else 0f
        val minY = if (ch > height) height - ch else 0f
        return floatArrayOf(minX, 0f, minY, 0f)
    }

    private fun clamp() {
        if (continuous) {
            val b = contBounds()
            tx = tx.coerceIn(b[0], b[1])
            ty = ty.coerceIn(b[2], b[3])
        } else {
            val v = single ?: return
            val a = Math.toRadians(rot.toDouble())
            val c = abs(cos(a)).toFloat()
            val s = abs(sin(a)).toFloat()
            val rw = (c * v.width + s * v.height) * z
            val rh = (s * v.width + c * v.height) * z
            val mx = max(0f, (rw - width) / 2f)
            val my = max(0f, (rh - height) / 2f)
            tx = tx.coerceIn(-mx, mx)
            ty = ty.coerceIn(-my, my)
        }
    }

    private fun applyTransform() {
        single?.let {
            it.scaleX = z
            it.scaleY = z
            it.rotation = rot
            it.translationX = tx
            it.translationY = ty
        }
        column?.let {
            it.pivotX = 0f
            it.pivotY = 0f
            it.scaleX = z
            it.scaleY = z
            it.translationX = tx
            it.translationY = ty
        }
        updateMore() // zoom, giro o desplazamiento de la vista: el botón acompaña al recuadro
        // El recuadro de selección se dibuja en dispatchDraw de ESTE contenedor, no en la hoja: cambiar zoom, giro o desplazamiento de la hoja
        // no lo vuelve a dibujar solo (se quedaba donde estaba, desalineado de la imagen). Se calcula siempre con la matriz actual de la hoja.
        invalidate()
    }

    private fun notifyPage() {
        if (continuous) index = visibleIndex()
        onPage?.invoke()
    }

    /** Punto de pantalla (de este contenedor) -> milímetros de la hoja actual, deshaciendo zoom y rotación. */
    private fun toPage(px: Float, py: Float): FloatArray? {
        val v = single ?: return null
        val pts = floatArrayOf(px - v.left, py - v.top)
        val inv = Matrix()
        if (!v.matrix.invert(inv)) return null
        inv.mapPoints(pts)
        val sc = v.width / v.spec.wMm
        if (sc <= 0f) return null
        return floatArrayOf(pts[0] / sc, pts[1] / sc)
    }

    // ---------- Gotero (selector de color) ----------

    private var eyeColor: ((Int) -> Unit)? = null
    private var eyeCancel: (() -> Unit)? = null

    /** Activa el modo gotero: el próximo toque sobre la hoja entrega el color de ese píxel a [onColor]. [onCancel] si se cancela. */
    fun startEyedropper(onColor: (Int) -> Unit, onCancel: () -> Unit) {
        stopEyedropper()
        eyeColor = onColor
        eyeCancel = onCancel
    }

    /** Sale del modo gotero sin elegir color (por ejemplo, al cambiar de herramienta u hoja). */
    fun stopEyedropper() {
        if (eyeColor == null) return
        eyeColor = null
        val c = eyeCancel
        eyeCancel = null
        c?.invoke()
    }

    private fun handleEyedropper(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val col = pixelAt(e.x, e.y)
            if (col != null) {
                val cb = eyeColor
                eyeColor = null
                eyeCancel = null
                cb?.invoke(col)
            }
        }
        return true
    }

    /**
     * Color del píxel de la hoja bajo (x, y) del visor: se dibuja la hoja (fondo, imágenes y trazos de las capas visibles, sin
     * recuadros ni menús) en un bitmap de 1 × 1 desplazado a ese punto y se lee con Bitmap.getPixel. Null si el toque cae fuera de la hoja.
     */
    private fun pixelAt(x: Float, y: Float): Int? {
        val v = single ?: return null
        val p = toPage(x, y) ?: return null
        if (p[0] < 0f || p[1] < 0f || p[0] > v.spec.wMm || p[1] > v.spec.hMm) return null
        val k = v.width / v.spec.wMm
        val px = (p[0] * k).toInt().coerceIn(0, max(0, v.width - 1))
        val py = (p[1] * k).toInt().coerceIn(0, max(0, v.height - 1))
        return try {
            val bm = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val c = Canvas(bm)
            c.translate(-px.toFloat(), -py.toFloat())
            v.draw(c)
            val col = bm.getPixel(0, 0)
            bm.recycle()
            col or 0xFF000000.toInt()
        } catch (e: Throwable) {
            null
        }
    }

    // ---------- Dibujo y borrado ----------

    private fun beginStroke(e: MotionEvent, stylus: Boolean) {
        // Palma: si hay stylus en uso, los dedos sueltos no dibujan.
        if (!stylus && e.eventTime - lastStylusT < 1500) return
        val v = single ?: return
        val pt = toPage(e.x, e.y) ?: return
        // No se dibuja ni se borra en una capa oculta (no se vería lo que pasa).
        val pl = strokes?.page(index)
        if (pl != null && !pl.layers[pl.selected].isVisible) {
            Toast.makeText(context, "La capa está oculta", Toast.LENGTH_SHORT).show()
            return
        }
        // Tampoco en una capa bloqueada
        if (pl != null && pl.layers[pl.selected].isLocked) {
            Toast.makeText(context, "La capa está bloqueada", Toast.LENGTH_SHORT).show()
            return
        }
        penDown = true
        lastX = pt[0]
        lastY = pt[1]
        lastT = e.eventTime
        lastP = if (stylus) e.pressure.coerceIn(0.05f, 1f) else 0.7f
        if (tool == 2) {
            erasing = true
            erasedDirty = false
            erasePre = snapNow()
            eraserR = PenStore.eraserMm(PenStore.eraser(context))
            eLX = pt[0]
            eLY = pt[1]
            eraseTo(pt)
        } else {
            if (tool == 3) {
                penType = 3
                penColor = PenStore.hlColors(context)[PenStore.hlColorIdx(context)]
                penW = PenStore.hlWidthMm(PenStore.hlWidth(context))
            } else {
                // Las formas se guardan como trazos de lápiz (grosor parejo) con el color y el grosor del lápiz.
                penType = if (tool == 5) 0 else PenStore.type(context)
                penColor = PenStore.colors(context)[PenStore.colorIdx(context)]
                penW = PenStore.widthMm(PenStore.width(context))
            }
            penK = 1f - (PenStore.smoothing(context) / 100f) * 0.9f
            live = null
            val sp = v.spec
            if (tool == 5) {
                // Forma: se guarda el punto de inicio; la vista previa aparece al arrastrar.
                shapeOn = pt[0] in 0f..sp.wMm && pt[1] in 0f..sp.hMm
                shapeX0 = pt[0]
                shapeY0 = pt[1]
            } else if (pt[0] in 0f..sp.wMm && pt[1] in 0f..sp.hMm) {
                startLive(pt[0], pt[1], lastP)
            }
            refreshLive()
        }
    }

    private fun startLive(x: Float, y: Float, p: Float) {
        val l = FloatList()
        l.add(x)
        l.add(y)
        l.add(p)
        live = l
        sxm = x
        sym = y
    }

    private fun feed(px: Float, py: Float, pr: Float, t: Long, stylus: Boolean) {
        val v = single ?: return
        val pt = toPage(px, py) ?: return
        if (erasing) {
            eraseTo(pt)
            return
        }
        val p: Float
        if (stylus) {
            p = pr.coerceIn(0.05f, 1f)
        } else {
            val dt = max(1L, t - lastT).toFloat()
            val speed = hypot(pt[0] - lastX, pt[1] - lastY) / dt // mm por ms
            val target = (0.9f - speed * 0.9f).coerceIn(0.25f, 0.9f)
            p = lastP + (target - lastP) * 0.3f
        }
        lastX = pt[0]
        lastY = pt[1]
        lastT = t
        lastP = p
        val sp = v.spec
        if (pt[0] !in 0f..sp.wMm || pt[1] !in 0f..sp.hMm) {
            commitLive() // salió de la hoja: termina el trazo; si vuelve a entrar empieza otro
            return
        }
        if (live == null) {
            startLive(pt[0], pt[1], p)
            return
        }
        sxm += (pt[0] - sxm) * penK // suavizado
        sym += (pt[1] - sym) * penK
        addDense(sxm, sym, p)
    }

    /** Añade un punto asegurando ≤ 0,6 mm entre puntos (el borrador y el trazo lo necesitan). */
    private fun addDense(x: Float, y: Float, p: Float) {
        val l = live ?: return
        if (l.isEmpty()) {
            l.add(x)
            l.add(y)
            l.add(p)
            return
        }
        val px = l[l.size - 3]
        val py = l[l.size - 2]
        val pp = l[l.size - 1]
        val dist = hypot(x - px, y - py)
        if (dist < 0.15f) return
        val steps = ceil(dist / 0.6f).toInt().coerceAtLeast(1)
        for (k in 1..steps) {
            val t = k / steps.toFloat()
            l.add(px + (x - px) * t)
            l.add(py + (y - py) * t)
            l.add(pp + (p - pp) * t)
        }
    }

    private fun refreshLive() {
        val v = single ?: return
        val l = live
        v.live = if (l != null && !l.isEmpty()) Stroke(penType, penColor, penW, l.toArray()) else null
        v.invalidate()
    }

    private fun commitLive() {
        val l = live ?: return
        live = null
        val v = single
        v?.live = null
        if (l.size >= 3) {
            val pre = snapNow()
            strokes?.page(index)?.active?.add(Stroke(penType, penColor, penW, l.toArray()))
            onChanged?.invoke(index)
            if (pre != null) onRecord?.invoke(pre)
        }
        v?.invalidate()
    }

    private fun eraseTo(pt: FloatArray) {
        val list = strokes?.page(index)?.active ?: return
        val dx = pt[0] - eLX
        val dy = pt[1] - eLY
        val steps = max(1, ceil(hypot(dx, dy) / (eraserR * 0.5f)).toInt())
        for (k in 1..steps) {
            val f = k / steps.toFloat()
            if (StrokeOps.eraseAt(list, eLX + dx * f, eLY + dy * f, eraserR)) erasedDirty = true
        }
        eLX = pt[0]
        eLY = pt[1]
        single?.setCursor(pt[0], pt[1], eraserR)
        if (erasedDirty) single?.invalidate()
    }

    /**
     * Forma desde el punto de inicio hasta (x, y): genera sus puntos y los deja como el trazo "en curso" (es la vista previa; al
     * soltar se guarda tal cual, como un trazo normal). El otro extremo no se sale de la hoja. Si es demasiado chica, no hay forma.
     */
    private fun shapeTo(x: Float, y: Float) {
        if (!shapeOn) return
        val sp = single?.spec ?: return
        val l = FloatList()
        ShapeGen.fill(l, shape, shapeX0, shapeY0, x.coerceIn(0f, sp.wMm), y.coerceIn(0f, sp.hMm), sp.wMm, sp.hMm)
        live = if (l.isEmpty()) null else l
    }

    private fun drawMove(e: MotionEvent, stylus: Boolean) {
        if (tool == 5) {
            // Solo importa dónde está ahora el dedo: no se recorre el historial de puntos del movimiento.
            val pt = toPage(e.x, e.y)
            if (pt != null) shapeTo(pt[0], pt[1])
            refreshLive()
            return
        }
        for (h in 0 until e.historySize) {
            feed(e.getHistoricalX(h), e.getHistoricalY(h), e.getHistoricalPressure(h), e.getHistoricalEventTime(h), stylus)
        }
        feed(e.x, e.y, e.pressure, e.eventTime, stylus)
        if (!erasing) refreshLive()
    }

    private fun endStroke(e: MotionEvent) {
        if (erasing) {
            erasing = false
            single?.clearCursor()
            if (erasedDirty) {
                onChanged?.invoke(index)
                recordErase()
            }
            erasedDirty = false
        } else {
            if (tool == 5) {
                // La forma llega hasta donde se levantó la punta y se guarda como un trazo (un paso del historial, en commitLive).
                val pt = toPage(e.x, e.y)
                if (pt != null) shapeTo(pt[0], pt[1])
                shapeOn = false
            } else {
                // Último punto sin suavizar para que el trazo llegue hasta donde se levantó la punta.
                val pt = toPage(e.x, e.y)
                val sp = single?.spec
                if (pt != null && sp != null && live != null && pt[0] in 0f..sp.wMm && pt[1] in 0f..sp.hMm) {
                    addDense(pt[0], pt[1], lastP)
                }
            }
            commitLive()
        }
        penDown = false
    }

    /** Tira el trazo en curso sin guardarlo (cuando el toque era para abrir un enlace). */
    private fun discardStroke() {
        live = null
        single?.live = null
        single?.invalidate()
        penDown = false
    }

    // ---------- Enlaces de imagen y de trazo ----------

    /**
     * Imagen o trazo con enlace bajo el punto tocado (capas visibles, de arriba abajo; en cada capa los trazos van encima de las
     * imágenes), o null. Lo que no tiene enlace no cuenta. Para un trazo se usa una tolerancia menor que al seleccionar (2 mm),
     * así un punto escrito cerca de un trazo con enlace no lo abre.
     */
    private fun linkAt(e: MotionEvent): SelectableItem? {
        val p = toPage(e.x, e.y) ?: return null
        val pl = strokes?.page(index) ?: return null
        for (li in pl.layers.indices.reversed()) {
            val ly = pl.layers[li]
            if (!ly.isVisible) continue
            for (k in ly.canvas.indices.reversed()) {
                val st = ly.canvas[k]
                if (st.linkType != ImageItem.LINK_NONE && StrokeOps.hit(st, p[0], p[1], 2f)) return StrokeItem(st)
            }
            for (k in ly.texts.indices.reversed()) {
                val t = ly.texts[k]
                if (t.linkType != ImageItem.LINK_NONE && t.hit(p[0], p[1])) return t
            }
            for (k in ly.items.indices.reversed()) {
                val im = ly.items[k]
                if (im.linkType != ImageItem.LINK_NONE && im.hit(p[0], p[1])) return im
            }
        }
        return null
    }

    private fun startLinkHint(e: MotionEvent) {
        stopLinkHint()
        if (continuous || e.pointerCount != 1 || !(tool == 0 || tool == 1 || tool == 3)) return
        val im = linkAt(e) ?: return
        linkCand = im
        postDelayed(linkHintRun, 220) // solo si se mantiene presionada: al dibujar encima no parpadea
    }

    private fun stopLinkHint() {
        removeCallbacks(linkHintRun)
        linkCand = null
        if (linkHint != null) {
            linkHint = null
            invalidate()
        }
    }

    /** Ícono de cadena en la esquina superior derecha de la imagen con enlace que se mantiene presionada. */
    private fun drawLinkHint(c: Canvas) {
        val im = linkHint ?: return
        val pts = handlePts(im) ?: return // tirador 2 = esquina superior derecha
        val x = pts[4]
        val y = pts[5]
        val acc = ThemeUtils.accentHi(context)
        ovFill.color = context.getColor(R.color.sf3)
        c.drawCircle(x, y, 16f * d, ovFill)
        ovStroke.color = acc
        c.drawCircle(x, y, 16f * d, ovStroke)
        val ic = Icons(Icons.LINK, acc, false)
        ic.setBounds((x - 10f * d).toInt(), (y - 10f * d).toInt(), (x + 10f * d).toInt(), (y + 10f * d).toInt())
        ic.draw(c)
    }

    /** Registra en el historial el borrado que acaba de terminar (una sola vez por gesto). */
    private fun recordErase() {
        val pre = erasePre
        erasePre = null
        if (pre != null) onRecord?.invoke(pre)
    }

    private fun cancelStroke() {
        if (erasing) {
            erasing = false
            single?.clearCursor()
            if (erasedDirty) {
                onChanged?.invoke(index)
                recordErase()
            }
            erasedDirty = false
        }
        shapeOn = false
        if (live != null) {
            live = null
            single?.live = null
            single?.invalidate()
        }
        penDown = false
    }

    // ---------- Texto ----------

    /** Toque con la herramienta texto: si hay un texto debajo se abre para editarlo; si no, se abre uno nuevo en ese punto. */
    private fun textTap(e: MotionEvent) {
        val p = toPage(e.x, e.y) ?: return
        val sp = single?.spec ?: return
        if (p[0] !in 0f..sp.wMm || p[1] !in 0f..sp.hMm) return
        val pl = strokes?.page(index) ?: return
        for (li in pl.layers.indices.reversed()) {
            val ly = pl.layers[li]
            if (!ly.isVisible || ly.isLocked) continue // una capa bloqueada no se selecciona ni se edita
            for (k in ly.texts.indices.reversed()) {
                if (ly.texts[k].hit(p[0], p[1])) {
                    startTextEdit(ly.texts[k], p[0], p[1])
                    return
                }
            }
        }
        if (!pl.layers[pl.selected].isVisible) {
            Toast.makeText(context, "La capa está oculta", Toast.LENGTH_SHORT).show()
            return
        }
        if (pl.layers[pl.selected].isLocked) {
            Toast.makeText(context, "La capa está bloqueada", Toast.LENGTH_SHORT).show()
            return
        }
        startTextEdit(null, p[0], p[1])
    }

    /**
     * Abre el cuadro de escritura: transparente, en el punto tocado (el texto nuevo empieza ahí, con su primera línea centrada en vertical)
     * o sobre el texto que se edita (que se oculta mientras tanto), y con el teclado. Se ve con el estilo de la barra (TextStore y el color
     * del lápiz). Admite varias líneas: Enter inserta un salto de línea y el cuadro crece hacia abajo; el texto se guarda al tocar fuera
     * del cuadro (onTouchEvent), al cambiar de herramienta u hoja y al salir del editor (finishText).
     */
    private fun startTextEdit(item: TextItem?, x: Float, y: Float) {
        finishText()
        val c = context
        if (item != null) {
            // Se edita con su propio estilo: la barra lo muestra (tamaño y fuente aquí; negrita, itálica y subrayado, abajo, según donde
            // quede el cursor) y lo que se cambie en ella se aplica a lo seleccionado o a lo que se escriba a continuación.
            TextStore.setAll(c, item.fontSize, item.fontFamily, item.isItalic, item.isBold, item.isUnderline)
            editColor = item.color
            // Texto existente: el cuadro empieza en la esquina superior izquierda de su recuadro (puede tener varias líneas)
            val b = item.bounds
            val an = Xf.toPage(b.centerX(), b.centerY(), item.rotation, -b.width() / 2f, -b.height() / 2f)
            editAx = an[0]
            editAy = an[1]
            editRot = item.rotation
            editTopLeft = true
        } else {
            editColor = PenStore.colors(c)[PenStore.colorIdx(c)]
            editAx = x
            editAy = y
            editRot = 0f
            editTopLeft = false
        }
        editItem = item
        single?.hiddenText = item
        // EditText con dos ajustes: sigue la selección (el cursor da el formato de lo que se escribe) y pega SIEMPRE como texto plano (si no,
        // lo pegado traería los estilos de otra app y el texto guardado no coincidiría con lo que se ve).
        val et = object : EditText(c) {
            override fun onSelectionChanged(selStart: Int, selEnd: Int) {
                super.onSelectionChanged(selStart, selEnd)
                onEditSelection(this, selStart, selEnd)
            }

            override fun onTextContextMenuItem(id: Int): Boolean =
                super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)
        }
        // El cuadro va con la fuente normal; negrita, itálica, subrayado y color de cada letra son spans (RichText.toEditorText).
        if (item != null) {
            et.setText(RichText.toEditorText(item.text, item.color, item.isBold, item.isItalic, item.isUnderline, item.runs))
        } else {
            et.setText("")
        }
        et.setSelection(et.text.length)
        editStyle =
            if (item != null) RichText.styleAt(et.text, et.text.length - 1, CharStyle(item.color or 0xFF000000.toInt(), item.isBold, item.isItalic, item.isUnderline))
            else CharStyle(editColor or 0xFF000000.toInt(), TextStore.bold(c), TextStore.italic(c), TextStore.underline(c))
        if (item != null) {
            TextStore.setBold(c, editStyle.bold)
            TextStore.setItalic(c, editStyle.italic)
            TextStore.setUnderline(c, editStyle.underline)
        }
        et.addTextChangedListener(object : TextWatcher {
            private var from = 0
            private var to = 0

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                editChanging = true
            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                from = start
                to = start + count
            }

            override fun afterTextChanged(s: Editable) {
                // Lo recién escrito (o reemplazado) toma el formato actual; si solo se borró, el cursor da el formato.
                if (editor === et && to > from) RichText.applyStyle(s, from, min(to, s.length), editStyle)
                editChanging = false
                if (editor === et && to <= from) onEditSelection(et, et.selectionStart, et.selectionEnd)
                from = 0
                to = 0
            }
        })
        et.background = null
        et.setPadding(0, 0, 0, 0)
        et.includeFontPadding = false
        // La hoja (PageView) tiene elevación 4 dp y Android dibuja encima lo que tiene más elevación sin importar el orden: sin esto
        // el cuadro quedaba debajo de la hoja y las letras no se veían mientras se escribía. No tiene fondo, así que no hay sombra.
        et.elevation = dp(10).toFloat()
        et.alpha = 1f
        et.visibility = View.VISIBLE
        // Varias líneas: Enter (teclado en pantalla o físico) inserta un salto de línea (\n) y NO termina la escritura (no hay
        // OnEditorActionListener). El cuadro mide lo que su texto: crece hacia abajo con cada línea.
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        et.setSingleLine(false)
        et.maxLines = Int.MAX_VALUE
        // Esto va DESPUÉS de lo anterior (setSingleLine(false) lo vuelve a poner en false). Ancho fijo: el cuadro tiene el ancho del
        // recuadro y salta de línea como el texto final. Ancho libre: las líneas solo se cortan donde se pulsó Enter (como el TextItem).
        et.setHorizontallyScrolling(!(item != null && item.isFixedWidth))
        et.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        editor = et
        addView(et, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        layoutEditor()
        // El teclado no debe encoger la vista (la hoja se movería): se desplaza la ventana para que se vea el cuadro.
        (c as? android.app.Activity)?.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        et.requestFocus()
        et.post {
            val imm = c.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
        }
        single?.invalidate()
        invalidate()
        if (item != null) onTextStyle?.invoke()
    }

    /** Coloca y da estilo al cuadro de escritura según la hoja (zoom y giro de la vista) y el estilo actual. */
    private fun layoutEditor() {
        val et = editor ?: return
        val c = context
        val p0 = pageToScreen(editAx, editAy) ?: return
        val p1 = pageToScreen(editAx + 1f, editAy) ?: return
        val pxMm = hypot(p1[0] - p0[0], p1[1] - p0[1])
        val ang = Math.toDegrees(Math.atan2((p1[1] - p0[1]).toDouble(), (p1[0] - p0[0]).toDouble())).toFloat()
        val sizePx = max(TextStore.size(c) * TextItem.MM_PER_UNIT * pxMm, 4f)
        // Fuente normal: la negrita y la itálica de cada letra van en sus spans (el tamaño y la fuente sí son de todo el texto).
        val tf = TextItem.typeface(TextStore.family(c), false, false)
        val paint = Paint()
        paint.typeface = tf
        paint.textSize = sizePx
        val fm = paint.fontMetrics
        val h = fm.descent - fm.ascent
        et.typeface = tf
        et.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        et.setTextColor(editColor or 0xFF000000.toInt()) // el de las letras sin color propio; las demás llevan su span
        et.paintFlags = et.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv() // el subrayado es por letra (span)
        // Espaciado, altura de línea y alineado del texto que se edita (uno nuevo lleva los de siempre)
        val ed = editItem
        et.letterSpacing = (ed?.letterSpacing ?: 0f).coerceIn(TextItem.MIN_SPACING, TextItem.MAX_SPACING)
        et.setLineSpacing(0f, (ed?.lineHeight ?: 1f).coerceIn(TextItem.MIN_LINE, TextItem.MAX_LINE))
        et.gravity = Gravity.TOP or when (ed?.textAlign ?: 0) {
            1 -> Gravity.CENTER_HORIZONTAL
            2 -> Gravity.END
            else -> Gravity.START
        }
        et.minWidth = dp(4)
        val lp = et.layoutParams as FrameLayout.LayoutParams
        // Ancho fijo: el del recuadro; si no, el del texto que se escribe
        lp.width = if (ed != null && ed.isFixedWidth) (ed.bounds.width() * pxMm).roundToInt().coerceAtLeast(dp(8))
        else FrameLayout.LayoutParams.WRAP_CONTENT
        lp.leftMargin = p0[0].roundToInt()
        lp.topMargin = (if (editTopLeft) p0[1] else p0[1] - h / 2f).roundToInt()
        et.layoutParams = lp
        et.pivotX = 0f
        et.pivotY = if (editTopLeft) 0f else h / 2f
        et.rotation = ang + editRot
    }

    /**
     * El editor cambió algo en la barra de texto: si hay un cuadro abierto, se ve al instante. [colorChanged]: se eligió otro color.
     * Color, negrita, itálica y subrayado se aplican SOLO a las letras seleccionadas; sin selección, a lo que se escriba a continuación
     * (como en Word). Tamaño y fuente son de todo el texto.
     */
    fun textStyleChanged(colorChanged: Boolean) {
        val et = editor ?: return
        val c = context
        val ed = et.text
        val s = min(et.selectionStart, et.selectionEnd).coerceAtLeast(0)
        val e = max(et.selectionStart, et.selectionEnd).coerceAtLeast(0)
        var color = editStyle.color
        var bold = editStyle.bold
        var italic = editStyle.italic
        var under = editStyle.underline
        if (colorChanged) {
            color = PenStore.colors(c)[PenStore.colorIdx(c)] or 0xFF000000.toInt()
            if (e > s) RichText.applyColor(ed, s, e, color)
        }
        val nb = TextStore.bold(c)
        if (nb != bold) {
            bold = nb
            if (e > s) RichText.applyFlag(ed, s, e, 0, nb)
        }
        val ni = TextStore.italic(c)
        if (ni != italic) {
            italic = ni
            if (e > s) RichText.applyFlag(ed, s, e, 1, ni)
        }
        val nu = TextStore.underline(c)
        if (nu != under) {
            under = nu
            if (e > s) RichText.applyFlag(ed, s, e, 2, nu)
        }
        editStyle = CharStyle(color, bold, italic, under)
        layoutEditor()
    }

    /** El cursor o la selección se movió: lo que se escriba a continuación toma el formato de la letra anterior (o de la primera seleccionada). */
    private fun onEditSelection(et: EditText, selStart: Int, selEnd: Int) {
        if (editor !== et || editChanging) return
        val ed = et.text
        if (ed.isEmpty()) return
        val i = if (selStart != selEnd) min(selStart, selEnd) else selStart - 1
        val st = RichText.styleAt(ed, max(i, 0), editStyle)
        if (st.same(editStyle)) return
        val c = context
        val barChanged = st.bold != editStyle.bold || st.italic != editStyle.italic || st.underline != editStyle.underline
        editStyle = st
        // La barra muestra el formato de donde está el cursor (B, I y U activos o no). El color no toca la paleta del lápiz.
        TextStore.setBold(c, st.bold)
        TextStore.setItalic(c, st.italic)
        TextStore.setUnderline(c, st.underline)
        if (barChanged) onTextStyle?.invoke()
    }

    /**
     * Termina la escritura: cierra el teclado y el cuadro, y deja el texto en la hoja (un paso del historial). Texto nuevo y vacío:
     * no se crea nada. Texto existente: si cambió algo se actualiza (el recuadro conserva su esquina superior izquierda y su giro);
     * si se dejó vacío, se borra. Si no cambió nada, no hay paso en el historial. El texto puede tener varias líneas (\n): el recuadro
     * se recalcula para abarcarlas todas (TextItem.placeLeftCenter / placeTopLeft).
     */
    fun finishText() {
        val et = editor ?: return
        editor = null
        val item = editItem
        editItem = null
        // Se quitan los espacios y saltos de línea de los extremos (trim) y el formato de cada letra pasa a recuadro + tramos (RichText.flatten).
        val ed = et.text
        val raw = ed.toString()
        var a = 0
        var z = raw.length
        while (a < z && raw[a].isWhitespace()) a++
        while (z > a && raw[z - 1].isWhitespace()) z--
        val txt = raw.substring(a, z)
        val baseColor = editColor or 0xFF000000.toInt()
        val flat = RichText.flatten(RichText.readStyles(ed, baseColor), a, z, baseColor)
        val c = context
        (c.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(et.windowToken, 0)
        removeView(et)
        (c as? android.app.Activity)?.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        single?.hiddenText = null
        val pl = strokes?.page(index)
        if (pl != null) {
            val size = TextStore.size(c)
            val family = TextStore.family(c)
            var changed = false
            if (item == null) {
                if (txt.isNotEmpty()) {
                    val pre = pl.snapshot()
                    val t = TextItem.create(
                        UUID.randomUUID().toString(), txt, size, family, flat.italic, flat.bold,
                        flat.underline, flat.color, editAx, editAy, flat.runs
                    )
                    pl.layers[pl.selected].texts.add(t)
                    onRecord?.invoke(pre)
                    changed = true
                }
            } else if (txt.isEmpty()) {
                val pre = pl.snapshot()
                for (ly in pl.layers) if (ly.texts.remove(item)) break
                onRecord?.invoke(pre)
                changed = true
            } else if (txt != item.text || abs(size - item.fontSize) > 0.01f || family != item.fontFamily ||
                flat.italic != item.isItalic || flat.bold != item.isBold ||
                flat.underline != item.isUnderline || flat.color != item.color ||
                RichText.toHtml(txt, flat.runs) != item.richHtml()
            ) {
                val pre = pl.snapshot() // el texto aún no se tocó: es el estado de antes
                item.text = txt
                item.fontSize = size
                item.fontFamily = family
                item.isItalic = flat.italic
                item.isBold = flat.bold
                item.isUnderline = flat.underline
                item.color = flat.color
                item.setRuns(flat.runs) // después de poner el texto al que se refieren
                item.placeTopLeft(editAx, editAy) // conserva la esquina superior izquierda; el recuadro abarca todas las líneas
                onRecord?.invoke(pre)
                changed = true
            }
            if (changed) onItemsChanged?.invoke() // se guarda con las capas
        }
        single?.invalidate()
        invalidate()
    }

    // ---------- Selección y transformación ----------

    private fun itemExists(item: SelectableItem): Boolean {
        val pl = strokes?.page(index) ?: return false
        if (item is StrokeItem) {
            for (ly in pl.layers) if (!ly.isLocked && ly.canvas.any { it === item.src }) return true
            return false
        }
        if (item is TextItem) {
            for (ly in pl.layers) if (!ly.isLocked) for (it in ly.texts) if (it === item) return true
            return false
        }
        for (ly in pl.layers) if (!ly.isLocked) for (it in ly.items) if (it === item) return true
        return false
    }

    /** Punto de la hoja (mm) -> punto de pantalla de este contenedor, aplicando zoom y rotación de la vista. */
    private fun pageToScreen(xMm: Float, yMm: Float): FloatArray? {
        val v = single ?: return null
        val sc = v.width / v.spec.wMm
        if (sc <= 0f) return null
        val pts = floatArrayOf(xMm * sc, yMm * sc)
        v.matrix.mapPoints(pts)
        return floatArrayOf(pts[0] + v.left.toFloat(), pts[1] + v.top.toFloat())
    }

    /**
     * Posición en pantalla de los 9 tiradores (x, y por cada uno): los 8 del recuadro (ver HX/HY) y el círculo de giro,
     * que está sobre el borde superior, a 32 dp hacia "arriba" del elemento.
     */
    private fun handlePts(item: SelectableItem): FloatArray? = handlePtsFor(item.bounds, item.rotation)

    private fun handlePtsFor(b: RectF, rot: Float): FloatArray? {
        val w = b.width()
        val h = b.height()
        val out = FloatArray(18)
        for (i in 0 until 8) {
            val p = Xf.toPage(b.centerX(), b.centerY(), rot, HX[i] * w / 2f, HY[i] * h / 2f)
            val s = pageToScreen(p[0], p[1]) ?: return null
            out[i * 2] = s[0]
            out[i * 2 + 1] = s[1]
        }
        val c = pageToScreen(b.centerX(), b.centerY()) ?: return null
        var ux = out[2] - c[0]
        var uy = out[3] - c[1]
        val n = hypot(ux, uy)
        if (n < 1e-3f) {
            ux = 0f
            uy = -1f
        } else {
            ux /= n
            uy /= n
        }
        out[16] = out[2] + ux * 32f * d
        out[17] = out[3] + uy * 32f * d
        return out
    }

    /** Índice del tirador tocado (0..7, 8 = giro) o -1. El círculo de giro tiene prioridad. */
    private fun hitHandle(pts: FloatArray, x: Float, y: Float, rotate: Boolean = true): Int {
        if (rotate && hypot(x - pts[16], y - pts[17]) <= 26f * d) return 8
        var best = -1
        var bd = 22f * d
        for (i in 0 until 8) {
            val dd = hypot(x - pts[i * 2], y - pts[i * 2 + 1])
            if (dd <= bd) {
                bd = dd
                best = i
            }
        }
        return best
    }

    /**
     * Objeto más arriba bajo el punto (capas visibles, de la de arriba a la de abajo). En cada capa primero los trazos (de
     * el más reciente al más viejo) y luego las imágenes, que se dibujan debajo de los trazos de su capa.
     */
    private fun hitItem(xMm: Float, yMm: Float): SelectableItem? {
        val pl = strokes?.page(index) ?: return null
        for (li in pl.layers.indices.reversed()) {
            val ly = pl.layers[li]
            if (!ly.isVisible || ly.isLocked) continue // una capa bloqueada no se selecciona ni se edita
            for (k in ly.canvas.indices.reversed()) {
                val st = ly.canvas[k]
                if (StrokeOps.hit(st, xMm, yMm, 2.5f)) return StrokeItem(st)
            }
            // Los textos van entre los trazos (encima) y las imágenes (debajo)
            for (k in ly.texts.indices.reversed()) if (ly.texts[k].hit(xMm, yMm)) return ly.texts[k]
            for (k in ly.items.indices.reversed()) if (ly.items[k].hit(xMm, yMm)) return ly.items[k]
        }
        return null
    }

    private fun beginSelect(e: MotionEvent, stylus: Boolean) {
        if (!stylus && e.eventTime - lastStylusT < 1500) return // palma
        val p = toPage(e.x, e.y) ?: return
        if (lassoMode) {
            startLasso(p)
            return
        }
        if (cropMode) {
            beginCrop(e, p)
            return
        }
        if (multiSel.isNotEmpty()) {
            // Selección múltiple: el recuadro de grupo se mueve, se redimensiona y gira como el de un solo objeto.
            val gpts = handlePtsFor(grpB, grpRot)
            val gh = if (gpts != null) hitHandle(gpts, e.x, e.y) else -1
            if (gh >= 0) {
                startGroupManip(if (gh == 8) M_GROT else M_GRESIZE, gh, p)
                return
            }
            val gl = Xf.toLocal(grpB.centerX(), grpB.centerY(), grpRot, p[0], p[1])
            if (kotlin.math.abs(gl[0]) <= grpB.width() / 2f && kotlin.math.abs(gl[1]) <= grpB.height() / 2f) {
                startGroupManip(M_GMOVE, -1, p)
                return
            }
            multiSel.clear() // un toque fuera: se sigue como una selección normal (otra imagen o ninguna)
        }
        val sel = selItem
        if (sel != null) {
            if (sel.isLocked) {
                // Bloqueada: no hay tiradores ni se mueve. Un toque encima la deja seleccionada (para poder desbloquearla).
                if (sel.hit(p[0], p[1])) return
            } else {
                val pts = handlePts(sel)
                val h = if (pts != null) hitHandle(pts, e.x, e.y) else -1
                if (h >= 0) {
                    startManip(sel, if (h == 8) M_ROTATE else M_RESIZE, h, p)
                    return
                }
                if (sel.hit(p[0], p[1])) {
                    startManip(sel, M_MOVE, -1, p)
                    return
                }
            }
        }
        val hit = hitItem(p[0], p[1])
        multiSel.clear()
        selItem = hit
        // Se selecciona y ya se puede arrastrar (salvo que esté bloqueada).
        if (hit != null && !hit.isLocked) startManip(hit, M_MOVE, -1, p)
        updateMore()
        invalidate()
    }

    private fun startManip(item: SelectableItem, kind: Int, handle: Int, p: FloatArray) {
        manipPre = snapNow()
        (item as? StrokeItem)?.beginGesture()
        // Texto: las esquinas escalan la letra, los lados izquierdo y derecho cambian el ancho y los de arriba y abajo el alto.
        (item as? TextItem)?.beginGesture(
            if (kind != M_RESIZE) TextItem.G_NONE
            else if (HX[handle] != 0 && HY[handle] != 0) TextItem.G_CORNER
            else if (HY[handle] == 0) TextItem.G_SIDE
            else TextItem.G_VERT
        )
        manip = kind
        mHandle = handle
        mP0x = p[0]
        mP0y = p[1]
        mB0.set(item.bounds)
        mRot0 = item.rotation
        mAng0 = Xf.angleDeg(p[0] - mB0.centerX(), p[1] - mB0.centerY())
        mMoved = false
        invalidate()
    }

    private fun selMove(e: MotionEvent) {
        if (manip == M_LMOVE) {
            layerMove(e)
            return
        }
        if (manip == M_GMOVE || manip == M_GRESIZE || manip == M_GROT) {
            groupMove(e)
            return
        }
        val item = selItem ?: return
        // El lazo registra desde el primer movimiento; lo demás espera a superar el umbral (un toque no mueve nada).
        if (manip != M_LASSO && !mMoved && hypot(e.x - sx, e.y - sy) < touchSlop) return
        val p = toPage(e.x, e.y) ?: return
        mMoved = true
        if (manip == M_LASSO) {
            addLassoPoint(p)
            invalidate()
            return
        }
        when (manip) {
            M_MOVE -> {
                item.bounds.set(mB0)
                item.bounds.offset(p[0] - mP0x, p[1] - mP0y)
            }
            M_RESIZE -> Xf.resize(mB0, mRot0, HX[mHandle], HY[mHandle], p[0], p[1], item.lockAspect, item.bounds)
            M_ROTATE -> {
                // Ángulo del puntero respecto al centro (Math.atan2); se suma lo que giró desde que se agarró el círculo.
                val ang = Xf.angleDeg(p[0] - mB0.centerX(), p[1] - mB0.centerY())
                item.rotation = Xf.normalize(mRot0 + (ang - mAng0))
            }
            M_CROP_RESIZE -> {
                // Se redimensiona la ventana, no la imagen. La ventana no puede salirse de la imagen.
                Xf.resize(mB0, mRot0, HX[mHandle], HY[mHandle], p[0], p[1], false, cropB)
                cropImg?.let { clampWindowToImage(it) }
            }
            M_CROP_MOVE -> {
                // La ventana queda quieta y la imagen se desliza por debajo (sin dejar la ventana fuera de la imagen).
                item.bounds.set(mB0)
                item.bounds.offset(p[0] - mP0x, p[1] - mP0y)
                cropImg?.let { clampImageOverWindow(it) }
            }
        }
        // Los trazos se guardan con coordenadas de 0 a 655 mm: no se dejan salir de la hoja.
        (item as? StrokeItem)?.let { keepStrokeInPage(it) }
        single?.invalidate()
        updateMore() // el botón de 3 puntos sigue al recuadro
        invalidate()
    }

    private fun endManip() {
        if (manip == 0) return
        if (manip == M_LMOVE) {
            endLayerMove()
            return
        }
        val kind = manip
        if (kind == M_LASSO) closeLasso() // al levantar el dedo el trazo se cierra solo
        manip = 0
        if (mMoved) {
            mMoved = false
            // En los modos de recorte no se guarda nada hasta confirmar.
            if (!cropMode && !lassoMode) {
                val one = kind == M_MOVE || kind == M_RESIZE || kind == M_ROTATE
                val grp = kind == M_GMOVE || kind == M_GRESIZE || kind == M_GROT
                if (one || grp) {
                    val pre = manipPre
                    if (pre != null) onRecord?.invoke(pre)
                }
                manipPre = null
                // lo arrastrado pasa a los datos del texto (tamaño de letra, ancho fijo o alto), suelto o en un grupo
                if (one) (selItem as? TextItem)?.endGesture()
                if (grp) for (m in multiSel) if (m is TextItem) m.endGesture()
                val st = selItem as? StrokeItem
                if (st != null && one) {
                    commitStroke(st) // los puntos quedan transformados y se guardan con el archivo de trazos
                    onChanged?.invoke(index)
                } else if (grp && bakeGroupStrokes()) {
                    onChanged?.invoke(index) // trazos e imágenes del grupo: se guardan los trazos y las capas
                } else {
                    onItemsChanged?.invoke()
                }
            }
        }
        if (kind == M_GMOVE || kind == M_GRESIZE || kind == M_GROT) clearGroupLift()
        resetTextGestures() // si no hubo movimiento, el arrastre del texto se abandona sin cambiar nada
    }

    // ---------- Mover capa ----------

    /**
     * Empieza a mover la capa seleccionada con un dedo: guarda de dónde se parte, los límites de sus trazos (no pueden salirse de la hoja) y
     * el recuadro inicial de sus imágenes y textos. Los trazos se dibujan con una matriz (como en un grupo) y se fijan al soltar.
     */
    private fun beginLayerMove(e: MotionEvent) {
        val pl = strokes?.page(index) ?: return
        val ly = pl.layers[pl.selected]
        if (!ly.isVisible) {
            Toast.makeText(context, "La capa está oculta", Toast.LENGTH_SHORT).show()
            return
        }
        if (ly.isLocked) {
            Toast.makeText(context, "La capa está bloqueada", Toast.LENGTH_SHORT).show()
            return
        }
        if (ly.canvas.isEmpty() && ly.items.isEmpty() && ly.texts.isEmpty()) return
        val p = toPage(e.x, e.y) ?: return
        selectItem(null) // no hay nada seleccionado mientras se mueve la capa
        lmPre = snapNow()
        lmX0 = p[0]
        lmY0 = p[1]
        lmItems.clear()
        lmB0.clear()
        for (im in ly.items) {
            lmItems.add(im)
            lmB0.add(RectF(im.bounds))
        }
        for (t in ly.texts) {
            lmItems.add(t)
            lmB0.add(RectF(t.bounds))
        }
        lmHasStrokes = ly.canvas.isNotEmpty()
        if (lmHasStrokes) {
            var x0 = Float.MAX_VALUE
            var y0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE
            var y1 = -Float.MAX_VALUE
            for (s in ly.canvas) {
                val b = s.bbox()
                if (b[0] < x0) x0 = b[0]
                if (b[1] < y0) y0 = b[1]
                if (b[2] > x1) x1 = b[2]
                if (b[3] > y1) y1 = b[3]
            }
            lmMinX = x0
            lmMinY = y0
            lmMaxX = x1
            lmMaxY = y1
            gMat.reset()
            single?.liftedSet = HashSet<Stroke>(ly.canvas)
            single?.liftMatrix = gMat
        }
        mMoved = false
        manip = M_LMOVE
    }

    private fun layerMove(e: MotionEvent) {
        if (!mMoved && hypot(e.x - sx, e.y - sy) < touchSlop) return
        val p = toPage(e.x, e.y) ?: return
        mMoved = true
        var dx = p[0] - lmX0
        var dy = p[1] - lmY0
        val sp = single?.spec
        if (sp != null && lmHasStrokes) {
            // Los trazos se guardan con coordenadas de 0 a 655 mm: la capa no se saca de la hoja (los trazos son los que mandan).
            val loX = -lmMinX
            val hiX = sp.wMm - lmMaxX
            val loY = -lmMinY
            val hiY = sp.hMm - lmMaxY
            dx = if (loX <= hiX) dx.coerceIn(loX, hiX) else dx.coerceIn(hiX, loX)
            dy = if (loY <= hiY) dy.coerceIn(loY, hiY) else dy.coerceIn(hiY, loY)
        }
        if (lmHasStrokes) gMat.setTranslate(dx, dy)
        for (i in lmItems.indices) {
            lmItems[i].bounds.set(lmB0[i])
            lmItems[i].bounds.offset(dx, dy)
        }
        single?.invalidate()
        invalidate()
    }

    /** Suelta la capa: los trazos se fijan en su nuevo lugar (mismo orden e identificador), todo se guarda y es UN paso del historial. */
    private fun endLayerMove() {
        manip = 0
        val moved = mMoved
        mMoved = false
        val pl = strokes?.page(index)
        if (moved && pl != null) {
            val ly = pl.layers[pl.selected]
            if (lmHasStrokes) {
                val v = FloatArray(9)
                gMat.getValues(v)
                val tx = v[Matrix.MTRANS_X]
                val ty = v[Matrix.MTRANS_Y]
                for (i in ly.canvas.indices) {
                    val s0 = ly.canvas[i]
                    val p = s0.pts
                    val out = FloatArray(p.size)
                    var j = 0
                    while (j < p.size) {
                        out[j] = p[j] + tx
                        out[j + 1] = p[j + 1] + ty
                        out[j + 2] = p[j + 2]
                        j += 3
                    }
                    ly.canvas[i] = Stroke(s0.type, s0.color, s0.widthMm, out, s0.opacity, s0.locked, s0.uid, s0.linkType, s0.linkData)
                }
            }
            val pre = lmPre
            if (pre != null) onRecord?.invoke(pre)
            onChanged?.invoke(index) // se guardan los trazos y las capas (imágenes y textos)
        }
        clearGroupLift()
        lmItems.clear()
        lmB0.clear()
        lmPre = null
        single?.invalidate()
        invalidate()
    }

    /** Abandona cualquier arrastre de tiradores de texto sin terminar (no cambia el estado del texto). */
    private fun resetTextGestures() {
        (selItem as? TextItem)?.cancelGesture()
        for (m in multiSel) if (m is TextItem) m.cancelGesture()
    }

    /** Cambia el trazo [st] por [out] en el mismo lugar de su capa y hace de [out] el trazo del elemento. */
    private fun replaceStroke(st: StrokeItem, out: Stroke) {
        val pl = strokes?.page(index) ?: return
        for (ly in pl.layers) {
            val i = ly.canvas.indexOfFirst { it === st.src }
            if (i >= 0) {
                ly.canvas[i] = out
                break
            }
        }
        st.adopt(out)
    }

    /**
     * Guarda el cambio de un elemento (opacidad o bloqueo): un trazo se fija en su capa y se guarda con el archivo de trazos;
     * una imagen solo cambia los datos de las capas.
     */
    private fun itemChanged(item: SelectableItem) {
        if (item is StrokeItem) {
            commitStroke(item)
            onChanged?.invoke(index)
        } else {
            onItemsChanged?.invoke()
        }
    }

    /** Pone el trazo ya transformado en el mismo lugar de su capa (así no cambia el orden de dibujo). */
    private fun commitStroke(st: StrokeItem) {
        val pl = strokes?.page(index) ?: return
        for (ly in pl.layers) {
            val i = ly.canvas.indexOfFirst { it === st.src }
            if (i >= 0) {
                ly.canvas[i] = st.bake()
                break
            }
        }
        single?.invalidate()
        invalidate()
    }

    /** Mantiene la caja del trazo dentro de la hoja (mueve todo el trazo lo justo). */
    private fun keepStrokeInPage(st: StrokeItem) {
        val sp = single?.spec ?: return
        val b = st.bounds
        var x0 = Float.MAX_VALUE
        var y0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE
        var y1 = -Float.MAX_VALUE
        for (k in 0 until 4) {
            val q = Xf.toPage(
                b.centerX(), b.centerY(), st.rotation,
                (if (k % 2 == 0) -1 else 1) * b.width() / 2f, (if (k < 2) -1 else 1) * b.height() / 2f
            )
            if (q[0] < x0) x0 = q[0]
            if (q[0] > x1) x1 = q[0]
            if (q[1] < y0) y0 = q[1]
            if (q[1] > y1) y1 = q[1]
        }
        var dx = 0f
        var dy = 0f
        if (x0 < 0f || x1 - x0 > sp.wMm) dx = -x0 else if (x1 > sp.wMm) dx = sp.wMm - x1
        if (y0 < 0f || y1 - y0 > sp.hMm) dy = -y0 else if (y1 > sp.hMm) dy = sp.hMm - y1
        if (dx != 0f || dy != 0f) b.offset(dx, dy)
    }

    // ---------- Selección múltiple: mover, redimensionar y girar el grupo ----------

    private fun startGroupManip(kind: Int, handle: Int, p: FloatArray) {
        manipPre = snapNow()
        manip = kind
        mHandle = handle
        mP0x = p[0]
        mP0y = p[1]
        gB0.set(grpB)
        gRot0 = grpRot
        gStart.clear()
        for (im in multiSel) gStart.add(floatArrayOf(im.bounds.left, im.bounds.top, im.bounds.right, im.bounds.bottom, im.rotation))
        mAng0 = Xf.angleDeg(p[0] - gB0.centerX(), p[1] - gB0.centerY())
        mMoved = false
        // Los textos de un grupo se escalan con él (al soltar, el cambio de escala pasa al tamaño de su letra)
        for (m in multiSel) if (m is TextItem) m.beginGesture(TextItem.G_CORNER)
        // Los trazos del grupo no recalculan sus puntos en cada movimiento: la hoja los dibuja con una sola matriz (gMat);
        // al soltar se fijan (bakeGroupStrokes). Las imágenes siguen como antes.
        val set = HashSet<Stroke>()
        for (im in multiSel) if (im is StrokeItem) set.add(im.src)
        gHasStrokes = set.isNotEmpty()
        gMat.reset()
        if (gHasStrokes) {
            single?.liftedSet = set
            single?.liftMatrix = gMat
        }
        invalidate()
    }

    /** Deja de dibujar los trazos del grupo con la matriz del gesto. */
    private fun clearGroupLift() {
        val v = single ?: return
        if (v.liftedSet == null && v.liftMatrix == null) return
        v.liftedSet = null
        v.liftMatrix = null
        v.invalidate()
    }

    /**
     * Fija los trazos del grupo: aplica la matriz del gesto a sus puntos (y el grosor, por el factor de escala) y pone cada trazo
     * nuevo en el mismo lugar de su capa (no cambia el orden de dibujo). Conservan su identificador, así que deshacer y rehacer
     * vuelven a seleccionarlos. Devuelve true si hubo trazos.
     */
    private fun bakeGroupStrokes(): Boolean {
        if (!gHasStrokes) return false
        val pl = strokes?.page(index) ?: return false
        val v = FloatArray(9)
        gMat.getValues(v)
        val a = v[Matrix.MSCALE_X]
        val b = v[Matrix.MSKEW_X]
        val tx = v[Matrix.MTRANS_X]
        val c = v[Matrix.MSKEW_Y]
        val dd = v[Matrix.MSCALE_Y]
        val ty = v[Matrix.MTRANS_Y]
        val k = hypot(a, c).coerceIn(0.05f, 20f)
        val repl = IdentityHashMap<Stroke, Stroke>()
        for (i in multiSel.indices) {
            val item = multiSel[i]
            if (item !is StrokeItem) continue
            val s0 = item.src
            val p = s0.pts
            val out = FloatArray(p.size)
            var j = 0
            while (j < p.size) {
                val x = p[j]
                val y = p[j + 1]
                out[j] = a * x + b * y + tx
                out[j + 1] = c * x + dd * y + ty
                out[j + 2] = p[j + 2]
                j += 3
            }
            val ns = Stroke(s0.type, s0.color, s0.widthMm * k, out, s0.opacity, s0.locked, s0.uid, s0.linkType, s0.linkData)
            repl[s0] = ns
            multiSel[i] = StrokeItem(ns)
        }
        for (ly in pl.layers) {
            for (i in ly.canvas.indices) {
                val r = repl[ly.canvas[i]]
                if (r != null) ly.canvas[i] = r
            }
        }
        return repl.isNotEmpty()
    }

    /** Si el grupo lleva trazos, no se deja salir de la hoja (los trazos se guardan con coordenadas de 0 a 655 mm). */
    private fun keepGroupInPage() {
        val sp = single?.spec ?: return
        val b = grpB
        var x0 = Float.MAX_VALUE
        var y0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE
        var y1 = -Float.MAX_VALUE
        for (k in 0 until 4) {
            val q = Xf.toPage(
                b.centerX(), b.centerY(), grpRot,
                (if (k % 2 == 0) -1 else 1) * b.width() / 2f, (if (k < 2) -1 else 1) * b.height() / 2f
            )
            if (q[0] < x0) x0 = q[0]
            if (q[0] > x1) x1 = q[0]
            if (q[1] < y0) y0 = q[1]
            if (q[1] > y1) y1 = q[1]
        }
        var dx = 0f
        var dy = 0f
        if (x0 < 0f || x1 - x0 > sp.wMm) dx = -x0 else if (x1 > sp.wMm) dx = sp.wMm - x1
        if (y0 < 0f || y1 - y0 > sp.hMm) dy = -y0 else if (y1 > sp.hMm) dy = sp.hMm - y1
        if (dx != 0f || dy != 0f) {
            grpB.offset(dx, dy)
            gMat.postTranslate(dx, dy)
            for (im in multiSel) if (im !is StrokeItem) im.bounds.offset(dx, dy)
        }
    }

    /**
     * Cada objeto se calcula SIEMPRE desde su estado al empezar el gesto (no se acumula error):
     *  - Mover: todos y la caja se desplazan lo mismo.
     *  - Redimensionar: escala UNIFORME f respecto al punto opuesto al tirador (el ancla A): centro' = A + f·(centro − A),
     *    ancho' = f·ancho, alto' = f·alto. f sale de la proyección del puntero sobre la diagonal (esquinas) o del eje (bordes).
     *    Así los objetos girados no se deforman.
     *  - Girar: todos giran φ alrededor del centro de la caja: centro' = C + R(φ)·(centro − C), giro' = giro + φ.
     */
    private fun groupMove(e: MotionEvent) {
        if (!mMoved && hypot(e.x - sx, e.y - sy) < touchSlop) return
        val p = toPage(e.x, e.y) ?: return
        mMoved = true
        when (manip) {
            M_GMOVE -> {
                val dx = p[0] - mP0x
                val dy = p[1] - mP0y
                for ((i, im) in multiSel.withIndex()) {
                    if (im is StrokeItem) continue // los trazos siguen la matriz del grupo
                    val s0 = gStart[i]
                    im.bounds.set(s0[0] + dx, s0[1] + dy, s0[2] + dx, s0[3] + dy)
                }
                grpB.set(gB0)
                grpB.offset(dx, dy)
                gMat.setTranslate(dx, dy)
            }
            M_GRESIZE -> {
                val hx = HX[mHandle]
                val hy = HY[mHandle]
                val gw = gB0.width()
                val gh = gB0.height()
                val a = Xf.toPage(gB0.centerX(), gB0.centerY(), gRot0, -hx * gw / 2f, -hy * gh / 2f)
                val v = Xf.rotate(p[0] - a[0], p[1] - a[1], -gRot0)
                var f = if (hx != 0 && hy != 0) {
                    val dx = hx * gw
                    val dy = hy * gh
                    (v[0] * dx + v[1] * dy) / (dx * dx + dy * dy)
                } else if (hx != 0) {
                    hx * v[0] / gw
                } else {
                    hy * v[1] / gh
                }
                f = f.coerceIn(Xf.MIN_MM / minOf(gw, gh), 20f)
                gMat.setScale(f, f, a[0], a[1])
                for ((i, im) in multiSel.withIndex()) {
                    if (im is StrokeItem) continue
                    val s0 = gStart[i]
                    val cx = (s0[0] + s0[2]) / 2f
                    val cy = (s0[1] + s0[3]) / 2f
                    val nx = a[0] + f * (cx - a[0])
                    val ny = a[1] + f * (cy - a[1])
                    val hw = f * (s0[2] - s0[0]) / 2f
                    val hh = f * (s0[3] - s0[1]) / 2f
                    im.bounds.set(nx - hw, ny - hh, nx + hw, ny + hh)
                }
                val gx = a[0] + f * (gB0.centerX() - a[0])
                val gy = a[1] + f * (gB0.centerY() - a[1])
                grpB.set(gx - f * gw / 2f, gy - f * gh / 2f, gx + f * gw / 2f, gy + f * gh / 2f)
            }
            M_GROT -> {
                val cx = gB0.centerX()
                val cy = gB0.centerY()
                val phi = Xf.angleDeg(p[0] - cx, p[1] - cy) - mAng0
                gMat.setRotate(phi, cx, cy)
                for ((i, im) in multiSel.withIndex()) {
                    if (im is StrokeItem) continue
                    val s0 = gStart[i]
                    val r = Xf.rotate((s0[0] + s0[2]) / 2f - cx, (s0[1] + s0[3]) / 2f - cy, phi)
                    val nx = cx + r[0]
                    val ny = cy + r[1]
                    val hw = (s0[2] - s0[0]) / 2f
                    val hh = (s0[3] - s0[1]) / 2f
                    im.bounds.set(nx - hw, ny - hh, nx + hw, ny + hh)
                    im.rotation = Xf.normalize(s0[4] + phi)
                }
                grpRot = Xf.normalize(gRot0 + phi)
            }
        }
        if (gHasStrokes) keepGroupInPage()
        single?.invalidate()
        invalidate()
    }

    // ---------- Modo recorte ----------

    private fun beginCrop(e: MotionEvent, p: FloatArray) {
        val img = cropImg ?: return
        val pts = handlePtsFor(cropB, img.rotation)
        val h = if (pts != null) hitHandle(pts, e.x, e.y, false) else -1
        if (h >= 0) {
            startCropManip(M_CROP_RESIZE, h, p, cropB)
            return
        }
        val l = Xf.toLocal(cropB.centerX(), cropB.centerY(), img.rotation, p[0], p[1])
        if (kotlin.math.abs(l[0]) <= cropB.width() / 2f && kotlin.math.abs(l[1]) <= cropB.height() / 2f) {
            startCropManip(M_CROP_MOVE, -1, p, img.bounds)
        }
    }

    private fun startCropManip(kind: Int, handle: Int, p: FloatArray, from: RectF) {
        val img = cropImg ?: return
        manip = kind
        mHandle = handle
        mP0x = p[0]
        mP0y = p[1]
        mB0.set(from)
        mRot0 = img.rotation
        mMoved = false
        invalidate()
    }

    /** Mantiene la ventana dentro del rectángulo de la imagen (en los ejes de la imagen). */
    private fun clampWindowToImage(img: ImageItem) {
        val b = img.bounds
        val th = img.rotation
        val bw = b.width()
        val bh = b.height()
        val l = Xf.toLocal(b.centerX(), b.centerY(), th, cropB.centerX(), cropB.centerY())
        var left = l[0] - cropB.width() / 2f
        var right = l[0] + cropB.width() / 2f
        var top = l[1] - cropB.height() / 2f
        var bottom = l[1] + cropB.height() / 2f
        left = max(left, -bw / 2f)
        right = min(right, bw / 2f)
        top = max(top, -bh / 2f)
        bottom = min(bottom, bh / 2f)
        if (right - left < Xf.MIN_MM) right = min(bw / 2f, left + Xf.MIN_MM)
        if (bottom - top < Xf.MIN_MM) bottom = min(bh / 2f, top + Xf.MIN_MM)
        val c = Xf.toPage(b.centerX(), b.centerY(), th, (left + right) / 2f, (top + bottom) / 2f)
        val hw = (right - left) / 2f
        val hh = (bottom - top) / 2f
        cropB.set(c[0] - hw, c[1] - hh, c[0] + hw, c[1] + hh)
    }

    /** Después de mover la imagen: la imagen debe seguir cubriendo toda la ventana. */
    private fun clampImageOverWindow(img: ImageItem) {
        val b = img.bounds
        val bw = b.width()
        val bh = b.height()
        val th = img.rotation
        val l = Xf.toLocal(b.centerX(), b.centerY(), th, cropB.centerX(), cropB.centerY())
        val mx = max(0f, bw / 2f - cropB.width() / 2f)
        val my = max(0f, bh / 2f - cropB.height() / 2f)
        val lx = l[0].coerceIn(-mx, mx)
        val ly = l[1].coerceIn(-my, my)
        // centro de la imagen = centro de la ventana − R(θ)·(lx, ly)
        val r = Xf.rotate(lx, ly, th)
        val cx = cropB.centerX() - r[0]
        val cy = cropB.centerY() - r[1]
        b.set(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f)
    }

    private fun enterCrop() {
        val img = selItem as? ImageItem ?: return
        if (img.bitmap == null) {
            Toast.makeText(context, "La imagen aún se está cargando", Toast.LENGTH_SHORT).show()
            return
        }
        cropMode = true
        cropImg = img
        cropOrig.set(img.bounds)
        cropB.set(img.bounds)
        manip = 0
        updateCropBar()
        updateMore()
        invalidate()
    }

    private fun leaveCrop() {
        cropMode = false
        cropImg = null
        manip = 0
        mMoved = false
        updateCropBar()
        updateMore()
        single?.invalidate()
        invalidate()
    }

    /** Sale del modo recorte SIN cambios: la imagen vuelve a donde estaba. */
    private fun cancelCrop() {
        if (lassoMode) leaveLasso() // la X sirve para los dos modos: se borra el trazo y la imagen no cambia
        if (!cropMode) return
        cropImg?.bounds?.set(cropOrig)
        leaveCrop()
    }

    /**
     * Confirma: extrae del bitmap exactamente lo que hay dentro de la ventana. Matemática:
     *  1. La ventana se pasa al sistema LOCAL de la imagen (relativo a su centro, deshaciendo la rotación): toLocal(θ).
     *  2. Con el tamaño de la imagen (W×H mm) eso da fracciones u0..u1, v0..v1 de 0 a 1 sobre lo que se ve.
     *  3. Si está volteada, las fracciones se reflejan (u → 1−u) para apuntar a los píxeles del archivo.
     *  4. Se redondea a píxeles y se corta con Bitmap.createBitmap(src, x, y, w, h).
     *  5. El recuadro nuevo se calcula desde esos píxeles (no desde la ventana), para que coincida exacto con la imagen cortada.
     */
    private fun confirmCrop() {
        val img = cropImg ?: return
        val bm = img.bitmap ?: return
        val b = img.bounds
        val bw = b.width()
        val bh = b.height()
        val th = img.rotation
        val l = Xf.toLocal(b.centerX(), b.centerY(), th, cropB.centerX(), cropB.centerY())
        val hw = cropB.width() / 2f
        val hh = cropB.height() / 2f
        var u0 = ((l[0] - hw + bw / 2f) / bw).coerceIn(0f, 1f)
        var u1 = ((l[0] + hw + bw / 2f) / bw).coerceIn(0f, 1f)
        var v0 = ((l[1] - hh + bh / 2f) / bh).coerceIn(0f, 1f)
        var v1 = ((l[1] + hh + bh / 2f) / bh).coerceIn(0f, 1f)
        if (img.isFlippedH) {
            val a = 1f - u1
            u1 = 1f - u0
            u0 = a
        }
        if (img.isFlippedV) {
            val a = 1f - v1
            v1 = 1f - v0
            v0 = a
        }
        val x0 = (u0 * bm.width).roundToInt().coerceIn(0, bm.width - 1)
        val x1 = (u1 * bm.width).roundToInt().coerceIn(x0 + 1, bm.width)
        val y0 = (v0 * bm.height).roundToInt().coerceIn(0, bm.height - 1)
        val y1 = (v1 * bm.height).roundToInt().coerceIn(y0 + 1, bm.height)
        if (x0 == 0 && y0 == 0 && x1 == bm.width && y1 == bm.height) {
            cancelCrop() // la ventana abarca toda la imagen: no hay nada que recortar
            return
        }
        val out = try {
            Bitmap.createBitmap(bm, x0, y0, x1 - x0, y1 - y0)
        } catch (e: Throwable) {
            null
        }
        if (out == null) {
            Toast.makeText(context, "No se pudo recortar la imagen", Toast.LENGTH_SHORT).show()
            return
        }
        val pre = snapNow()
        if (commitCrop(img, bm, out, x0, y0, x1, y1) == null) return
        leaveCrop()
        onItemsChanged?.invoke() // guarda el archivo nuevo y el recuadro en las capas
        if (pre != null) onRecord?.invoke(pre)
    }

    /**
     * Parte común de los dos recortes (rectangular y libre): guarda [out] como archivo NUEVO y deja la imagen con ese bitmap
     * y un recuadro que cubre exactamente la región (x0,y0)-(x1,y1) del bitmap original [bm], con su giro y su espejo.
     * Devuelve el archivo anterior o null si no se pudo guardar (en ese caso la imagen no cambia). El archivo anterior NO se
     * borra: el historial lo necesita para deshacer; los archivos sin uso se limpian al abrir la nota (EditorActivity).
     */
    private fun commitCrop(img: ImageItem, bm: Bitmap, out: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): java.io.File? {
        val dir = img.file.parentFile
        val saved = if (dir != null) ImageFiles.write(out, dir, java.util.UUID.randomUUID().toString()) else null
        if (saved == null) {
            Toast.makeText(context, "No se pudo guardar la imagen recortada", Toast.LENGTH_SHORT).show()
            return null
        }
        val b = img.bounds
        val bw = b.width()
        val bh = b.height()
        // Región recortada, vista otra vez en pantalla (con el espejo): fracciones -> mm locales -> hoja.
        var du0 = x0.toFloat() / bm.width
        var du1 = x1.toFloat() / bm.width
        var dv0 = y0.toFloat() / bm.height
        var dv1 = y1.toFloat() / bm.height
        if (img.isFlippedH) {
            val a = 1f - du1
            du1 = 1f - du0
            du0 = a
        }
        if (img.isFlippedV) {
            val a = 1f - dv1
            dv1 = 1f - dv0
            dv0 = a
        }
        val lx0 = du0 * bw - bw / 2f
        val lx1 = du1 * bw - bw / 2f
        val ly0 = dv0 * bh - bh / 2f
        val ly1 = dv1 * bh - bh / 2f
        val c = Xf.toPage(b.centerX(), b.centerY(), img.rotation, (lx0 + lx1) / 2f, (ly0 + ly1) / 2f)
        val nw = lx1 - lx0
        val nh = ly1 - ly0
        val old = img.file
        b.set(c[0] - nw / 2f, c[1] - nh / 2f, c[0] + nw / 2f, c[1] + nh / 2f)
        img.bitmap = out
        img.file = saved
        img.baseW = nw
        return old
    }

    // ---------- Recorte libre (lazo) ----------

    private fun enterLasso() {
        val img = selItem as? ImageItem ?: return
        if (img.bitmap == null) {
            Toast.makeText(context, "La imagen aún se está cargando", Toast.LENGTH_SHORT).show()
            return
        }
        lassoMode = true
        lassoImg = img
        lassoPts.clear()
        lassoClosed = false
        manip = 0
        updateCropBar()
        updateMore()
        invalidate()
    }

    private fun leaveLasso() {
        lassoMode = false
        lassoImg = null
        lassoPts.clear()
        lassoClosed = false
        manip = 0
        mMoved = false
        updateCropBar()
        updateMore()
        invalidate()
    }

    private fun startLasso(p: FloatArray) {
        lassoPts.clear()
        lassoClosed = false
        lassoPts.add(p[0])
        lassoPts.add(p[1])
        manip = M_LASSO
        mMoved = false
        invalidate()
    }

    private fun addLassoPoint(p: FloatArray) {
        val n = lassoPts.size
        if (n < 2) return
        if (hypot(p[0] - lassoPts[n - 2], p[1] - lassoPts[n - 1]) < 0.4f) return // ~0,4 mm: sin puntos de más
        lassoPts.add(p[0])
        lassoPts.add(p[1])
    }

    /** Al levantar el dedo el trazo se cierra (el último punto se une con el primero al dibujarlo y al recortar). */
    private fun closeLasso() {
        if (lassoPts.size < 6) {
            lassoPts.clear()
            lassoClosed = false
        } else {
            lassoClosed = true
        }
        invalidate()
    }

    /** El trazo en pantalla (aplica zoom, giro y desplazamiento de la vista). Cerrado si ya se levantó el dedo. */
    private fun lassoScreenPath(): Path? {
        val v = single ?: return null
        if (lassoPts.size < 4) return null
        val sc = v.width / v.spec.wMm
        if (sc <= 0f) return null
        val arr = FloatArray(lassoPts.size)
        for (i in arr.indices) arr[i] = lassoPts[i] * sc
        v.matrix.mapPoints(arr)
        val path = Path()
        path.moveTo(arr[0] + v.left, arr[1] + v.top)
        var i = 2
        while (i < arr.size) {
            path.lineTo(arr[i] + v.left, arr[i + 1] + v.top)
            i += 2
        }
        if (lassoClosed) path.close()
        return path
    }

    /** Capa oscura sobre la hoja (más fuerte fuera del lazo cuando ya está cerrado), línea dorada punteada y la instrucción. */
    private fun drawLasso(c: Canvas) {
        val v = single ?: return
        val page = Path()
        val pg = floatArrayOf(0f, 0f, v.spec.wMm, 0f, v.spec.wMm, v.spec.hMm, 0f, v.spec.hMm)
        for (i in 0 until 4) {
            val s = pageToScreen(pg[i * 2], pg[i * 2 + 1]) ?: return
            if (i == 0) page.moveTo(s[0], s[1]) else page.lineTo(s[0], s[1])
        }
        page.close()
        val lasso = lassoScreenPath()
        val n = c.save()
        c.clipPath(page)
        if (lassoClosed && lasso != null) {
            val mask = Path()
            mask.fillType = Path.FillType.EVEN_ODD
            mask.addPath(page)
            mask.addPath(lasso)
            ovFill.color = 0x99000000.toInt()
            c.drawPath(mask, ovFill)
        } else {
            ovFill.color = 0x55000000
            c.drawPath(page, ovFill)
        }
        c.restoreToCount(n)
        if (lasso != null) {
            ovStroke.color = ThemeUtils.accentHi(context)
            ovStroke.pathEffect = ovDash
            c.drawPath(lasso, ovStroke)
            ovStroke.pathEffect = null
        }
        if (!lassoClosed) {
            ovText.color = context.getColor(R.color.ink)
            c.drawText("Dibuja el contorno a recortar", width / 2f, 96f * d, ovText)
        }
    }

    /**
     * Confirma el recorte libre. En vez de dibujar con la Matrix de la imagen, se hace el camino inverso (equivalente y sin
     * volver a muestrear píxeles): cada punto del lazo (hoja, mm) se lleva al sistema de la imagen deshaciendo su giro
     * (toLocal con θ), se convierte en fracción 0..1, se refleja si está volteada y se multiplica por el ancho/alto del archivo.
     * Con el lazo ya en píxeles del archivo: computeBounds da el rectángulo mínimo; se crea un Bitmap de ese tamaño y se
     * dibuja la imagen con clipPath(lazo). Lo que queda fuera del lazo es transparente (PNG).
     */
    private fun confirmLasso() {
        val img = lassoImg ?: return
        val bm = img.bitmap ?: return
        if (!lassoClosed || lassoPts.size < 6) {
            Toast.makeText(context, "Dibuja el contorno a recortar", Toast.LENGTH_SHORT).show()
            return
        }
        val b = img.bounds
        val w = b.width()
        val h = b.height()
        val th = img.rotation
        val path = Path()
        var i = 0
        while (i < lassoPts.size) {
            val l = Xf.toLocal(b.centerX(), b.centerY(), th, lassoPts[i], lassoPts[i + 1])
            var u = (l[0] + w / 2f) / w
            var vv = (l[1] + h / 2f) / h
            if (img.isFlippedH) u = 1f - u
            if (img.isFlippedV) vv = 1f - vv
            val px = u * bm.width
            val py = vv * bm.height
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            i += 2
        }
        path.close() // el último punto se une con el primero
        val rf = RectF()
        path.computeBounds(rf, true)
        if (rf.right <= 0f || rf.bottom <= 0f || rf.left >= bm.width || rf.top >= bm.height) {
            Toast.makeText(context, "El trazo quedó fuera de la imagen", Toast.LENGTH_SHORT).show()
            return
        }
        val x0 = floor(rf.left).toInt().coerceIn(0, bm.width - 1)
        val y0 = floor(rf.top).toInt().coerceIn(0, bm.height - 1)
        val x1 = ceil(rf.right).toInt().coerceIn(x0 + 1, bm.width)
        val y1 = ceil(rf.bottom).toInt().coerceIn(y0 + 1, bm.height)
        val out = try {
            Bitmap.createBitmap(x1 - x0, y1 - y0, Bitmap.Config.ARGB_8888)
        } catch (e: Throwable) {
            null
        }
        if (out == null) {
            Toast.makeText(context, "No se pudo recortar la imagen", Toast.LENGTH_SHORT).show()
            return
        }
        val cv = Canvas(out)
        cv.translate(-x0.toFloat(), -y0.toFloat())
        cv.clipPath(path)
        cv.drawBitmap(bm, 0f, 0f, null)
        val pre = snapNow()
        if (commitCrop(img, bm, out, x0, y0, x1, y1) == null) return
        leaveLasso()
        single?.invalidate()
        onItemsChanged?.invoke()
        if (pre != null) onRecord?.invoke(pre)
    }

    private fun createCropBar(): View {
        val ctx = context
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER
        row.setPadding(dp(6), dp(6), dp(6), dp(6))
        row.background = UiKit.rect(ctx, ctx.getColor(R.color.sf2), 28, ctx.getColor(R.color.ln2))
        row.elevation = 6f * d
        row.addView(
            UiKit.iconBtn(ctx, Icons.CLOSE, ctx.getColor(R.color.ink), 48, 24) { cancelCrop() },
            LinearLayout.LayoutParams(dp(48), dp(48))
        )
        row.addView(
            UiKit.iconBtn(ctx, Icons.CHECK, ThemeUtils.accentHi(ctx), 48, 24) { if (lassoMode) confirmLasso() else confirmCrop() },
            LinearLayout.LayoutParams(dp(48), dp(48))
        )
        row.visibility = INVISIBLE
        return row
    }

    private fun attachCropBar() {
        val bar = cropBar ?: createCropBar().also { cropBar = it }
        if (bar.parent == null) {
            val lp = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            lp.topMargin = dp(12)
            addView(bar, lp)
        }
        updateCropBar()
    }

    private fun updateCropBar() {
        val bar = cropBar ?: return
        val v = if ((cropMode || lassoMode) && bar.parent === this) VISIBLE else INVISIBLE
        if (bar.visibility != v) bar.visibility = v
    }

    // ---------- Botón flotante de 3 puntos ----------

    private fun createMore(): View {
        val b = UiKit.iconBtn(context, Icons.DOTS_V, ThemeUtils.accentHi(context), 44, 22) { toggleMenu() }
        UiKit.ripple(context, b, 22, context.getColor(R.color.sf3))
        b.elevation = 6f * d
        b.visibility = INVISIBLE
        return b
    }

    private fun createLock(): View {
        val b = UiKit.iconBtn(context, Icons.LOCK, ThemeUtils.accentHi(context), 44, 22) { setLocked(false) }
        UiKit.ripple(context, b, 22, context.getColor(R.color.sf3))
        b.elevation = 6f * d
        b.visibility = INVISIBLE
        return b
    }

    /** Pone los botones flotantes sobre la hoja (rebuild() quita todas las vistas del contenedor). */
    private fun attachMore() {
        val b = more ?: createMore().also { more = it }
        if (b.parent == null) addView(b, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START))
        val k = lockBtn ?: createLock().also { lockBtn = it }
        if (k.parent == null) addView(k, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START))
    }

    /** Bloquea o desbloquea el elemento seleccionado (imagen o trazo; un paso del historial) y guarda. */
    private fun setLocked(value: Boolean) {
        val item = selItem ?: return
        if (item.isLocked == value) return
        val pre = snapNow()
        item.isLocked = value
        manip = 0
        mMoved = false
        itemChanged(item)
        if (pre != null) onRecord?.invoke(pre)
        updateMore()
        single?.invalidate()
        invalidate()
    }

    private fun hideMore(b: View) {
        lockBtn?.let { if (it.visibility != INVISIBLE) it.visibility = INVISIBLE }
        if (b.visibility != INVISIBLE) b.visibility = INVISIBLE
        dismissMenu() // sin selección no hay menú: desaparecen juntos
    }

    // ---------- Menú flotante de la imagen (PopupWindow) ----------

    /** El popup abierto (el menú o el panel de opacidad); solo hay uno a la vez. */
    private var menu: PopupWindow? = null
    private var menuClosedAt = 0L

    private class MenuAct(val icon: Int, val name: String, val rot: Float, val run: () -> Unit)

    private fun dismissMenu() {
        menu?.dismiss()
    }

    /** Abre el menú o, si ya hay un popup abierto, lo cierra. */
    private fun toggleMenu() {
        val b = more ?: return
        val open = menu
        if (open != null) {
            open.dismiss()
            return
        }
        // Tocar el botón con el popup abierto: el toque "fuera" ya lo cerró un instante antes; no se vuelve a abrir.
        if (SystemClock.uptimeMillis() - menuClosedAt < 300) return
        showMenu(b)
    }

    private fun soonAct(name: String): () -> Unit = {
        Toast.makeText(context, "$name: Próximamente", Toast.LENGTH_SHORT).show()
    }

    /** Voltea el elemento seleccionado (espejo) y guarda. El recuadro es simétrico: no cambia. */
    private fun flipSelected(horizontal: Boolean) {
        val item = selItem ?: return
        val pre = snapNow()
        if (item is StrokeItem) {
            // Un trazo no guarda "espejo": se reflejan sus puntos y el trazo nuevo ocupa su lugar en la capa (se guarda con los trazos).
            replaceStroke(item, item.flipped(horizontal))
            single?.invalidate()
            invalidate()
            onChanged?.invoke(index)
            if (pre != null) onRecord?.invoke(pre)
            return
        }
        if (horizontal) item.isFlippedH = !item.isFlippedH else item.isFlippedV = !item.isFlippedV
        single?.invalidate()
        invalidate()
        onItemsChanged?.invoke()
        if (pre != null) onRecord?.invoke(pre)
    }

    /** Muestra el popup [pw] al lado del botón (a su izquierda, o a su derecha si no cabe), centrado con él en vertical. */
    private fun placeBeside(pw: PopupWindow, anchor: View, w: Int, h: Int) {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        val gap = dp(8)
        val bx = loc[0] + anchor.x
        val by = loc[1] + anchor.y
        var x = bx - gap - w
        if (x < loc[0]) x = bx + dp(44) + gap
        val y = (by + dp(22) - h / 2f).coerceIn(loc[1].toFloat(), max(loc[1].toFloat(), (loc[1] + height - h).toFloat()))
        pw.showAtLocation(this, Gravity.TOP or Gravity.START, x.roundToInt(), y.roundToInt())
        menu = pw
    }

    /** Ventana flotante sin foco: un toque fuera la cierra y además llega a la hoja. [onGone] se llama al cerrarse. */
    private fun makePopup(content: View, onGone: () -> Unit): PopupWindow {
        content.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val pw = PopupWindow(content, content.measuredWidth, content.measuredHeight, false)
        pw.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        pw.isFocusable = false
        pw.isOutsideTouchable = true
        pw.setOnDismissListener {
            if (menu === pw) menu = null
            menuClosedAt = SystemClock.uptimeMillis()
            onGone()
        }
        return pw
    }

    /**
     * Menú vertical de los 3 puntos. Con una imagen, siete botones (enlace, recortar, recorte libre, voltear horizontal, voltear
     * vertical -el mismo ícono girado 90°-, opacidad y bloquear). Con un trazo, siete botones distintos: enlace, voltear
     * horizontal, voltear vertical, opacidad, color (círculo cromático), grosor (chico, mediano, grueso) y bloquear; sin recortes.
     */
    private fun showMenu(anchor: View) {
        val ctx = context
        val ink = ctx.getColor(R.color.ink)
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(4), dp(4), dp(4), dp(4))
        col.background = UiKit.rect(ctx, ctx.getColor(R.color.sf2), 16, ctx.getColor(R.color.ln2))
        val acts = if (selItem is TextItem) {
            // Texto: enlace, voltear, opacidad, maquetación (ancho fijo, espaciado, alineado, altura de línea) y bloquear.
            // Sin recortes: son de imágenes.
            val fixed = (selItem as? TextItem)?.isFixedWidth == true
            listOf(
                MenuAct(Icons.LINK, "Enlace", 0f) { (selItem as? Linkable)?.let { onEditLink?.invoke(it) } },
                MenuAct(Icons.FLIP, "Voltear horizontal", 0f) { flipSelected(true) },
                MenuAct(Icons.FLIP, "Voltear vertical", 90f) { flipSelected(false) },
                MenuAct(Icons.OPACITY, "Opacidad", 0f) { showOpacity(anchor) },
                MenuAct(if (fixed) Icons.FIX_ON else Icons.FIX_OFF, if (fixed) "Unfix width" else "Fix width", 0f) { toggleFixedWidth() },
                MenuAct(Icons.SPACING, "Espaciado", 0f) {
                    showTextSlider(anchor, "Espaciado", TextItem.MIN_SPACING, TextItem.MAX_SPACING, { it.letterSpacing }) { t, v ->
                        t.letterSpacing = v
                    }
                },
                MenuAct(Icons.ALIGN_L, "Alineado", 0f) { showTextAlign(anchor) },
                MenuAct(Icons.LINE_H, "Altura", 0f) {
                    showTextSlider(anchor, "Altura", TextItem.MIN_LINE, TextItem.MAX_LINE, { it.lineHeight }) { t, v ->
                        t.lineHeight = v
                    }
                },
                MenuAct(Icons.LOCK, "Bloquear objeto", 0f) { setLocked(true) }
            )
        } else if (selItem is StrokeItem) {
            listOf(
                MenuAct(Icons.LINK, "Enlace", 0f) { (selItem as? Linkable)?.let { onEditLink?.invoke(it) } },
                MenuAct(Icons.FLIP, "Voltear horizontal", 0f) { flipSelected(true) },
                MenuAct(Icons.FLIP, "Voltear vertical", 90f) { flipSelected(false) },
                MenuAct(Icons.OPACITY, "Opacidad", 0f) { showOpacity(anchor) },
                MenuAct(Icons.COLOR_WHEEL, "Color", 0f) { showStrokeColor(anchor) },
                MenuAct(Icons.THICKNESS, "Grosor", 0f) { showStrokeWidth(anchor) },
                MenuAct(Icons.LOCK, "Bloquear objeto", 0f) { setLocked(true) }
            )
        } else {
            listOf(
                MenuAct(Icons.LINK, "Enlace", 0f) { (selItem as? ImageItem)?.let { onEditLink?.invoke(it) } },
                MenuAct(Icons.CROP, "Recortar", 0f) { enterCrop() },
                MenuAct(Icons.CUT, "Recorte libre", 0f) { enterLasso() },
                MenuAct(Icons.FLIP, "Voltear horizontal", 0f) { flipSelected(true) },
                MenuAct(Icons.FLIP, "Voltear vertical", 90f) { flipSelected(false) },
                MenuAct(Icons.OPACITY, "Opacidad", 0f) { showOpacity(anchor) },
                MenuAct(Icons.LOCK, "Bloquear objeto", 0f) { setLocked(true) }
            )
        }
        for (a in acts) {
            val btn = UiKit.iconBtn(ctx, a.icon, ink, 44, 22) {
                dismissMenu()
                a.run()
            }
            btn.rotation = a.rot
            col.addView(btn, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        val pw = makePopup(col) {}
        placeBeside(pw, anchor, col.measuredWidth, col.measuredHeight)
    }

    /**
     * Color del trazo seleccionado: el MISMO selector de color que se usa para dibujar (círculo cromático, HEX, guardados, gotero).
     * Cada color que se elige reemplaza el trazo de la capa al instante; al cerrar el selector se guarda y cuenta como un solo
     * paso del historial (si el color cambió).
     */
    private fun showStrokeColor(anchor: View) {
        val item = selItem as? StrokeItem ?: return
        val act = context as? android.app.Activity ?: return
        val pre = snapNow() // la hoja antes de tocar el color
        val startColor = item.src.color
        ColorPicker.show(act, anchor, startColor, { c ->
            replaceStroke(item, item.src.copyWith(color = c or 0xFF000000.toInt()))
            single?.invalidate()
            invalidate()
        }, {
            if (item.src.color != startColor) {
                onChanged?.invoke(index)
                if (pre != null) onRecord?.invoke(pre)
            }
        })
    }

    /**
     * Grosor del trazo seleccionado: submenú con Chico, Mediano y Grueso. Son los mismos tres grosores de la barra de dibujo
     * (marcador: 2,5 / 5 / 9 mm; lápiz, pluma y pincel: 0,35 / 0,8 / 1,8 mm). El actual se marca si coincide con uno.
     */
    private fun showStrokeWidth(anchor: View) {
        val item = selItem as? StrokeItem ?: return
        val ctx = context
        val ink = ctx.getColor(R.color.ink)
        val marker = item.src.type == 3
        val presets = FloatArray(3) { i -> if (marker) PenStore.hlWidthMm(i) else PenStore.widthMm(i) }
        val names = arrayOf("Chico", "Mediano", "Grueso")
        val thick = intArrayOf(2, 5, 9)
        val base = item.src.color
        val lineCol = if (androidx.core.graphics.ColorUtils.calculateLuminance(base) < 0.12) 0xFFBDBDBD.toInt() else base
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(4), dp(4), dp(4), dp(4))
        col.background = UiKit.rect(ctx, ctx.getColor(R.color.sf2), 16, ctx.getColor(R.color.ln2))
        for (i in 0..2) {
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(dp(12), 0, dp(12), 0)
            val line = View(ctx)
            line.background = UiKit.rect(ctx, lineCol, 6)
            val lp = LinearLayout.LayoutParams(dp(26), dp(thick[i]))
            lp.rightMargin = dp(12)
            row.addView(line, lp)
            row.addView(UiKit.text(ctx, names[i], 15, ink))
            UiKit.ripple(ctx, row, 12, if (abs(item.src.widthMm - presets[i]) < 0.05f) ThemeUtils.accentBg(ctx) else 0)
            row.setOnClickListener {
                dismissMenu()
                applyStrokeWidth(item, presets[i])
            }
            col.addView(row, LinearLayout.LayoutParams(dp(150), dp(44)))
        }
        val pw = makePopup(col) {}
        placeBeside(pw, anchor, col.measuredWidth, col.measuredHeight)
    }

    /** Cambia el grosor del trazo (un paso del historial) y lo guarda con el archivo de trazos. */
    private fun applyStrokeWidth(item: StrokeItem, mm: Float) {
        if (abs(item.src.widthMm - mm) < 0.001f) return
        val pre = snapNow()
        replaceStroke(item, item.src.copyWith(widthMm = mm))
        single?.invalidate()
        invalidate()
        onChanged?.invoke(index)
        if (pre != null) onRecord?.invoke(pre)
    }

    /**
     * Cambia el enlace de un trazo: el trazo con el enlace nuevo ocupa su lugar en la capa. El editor registra el paso del historial
     * y guarda (igual que con las imágenes).
     */
    fun setStrokeLink(item: StrokeItem, type: Int, data: String) {
        replaceStroke(item, item.src.copyWith(linkType = type, linkData = data))
        single?.invalidate()
        invalidate()
    }

    /**
     * Fix width / Unfix width: alterna el ancho fijo del texto seleccionado (un paso del historial). Con ancho fijo el recuadro
     * conserva su ancho actual y el texto salta de línea al llegar a su borde derecho; sin él vuelve a una línea y el recuadro se
     * adapta al texto. La esquina superior izquierda no se mueve.
     */
    private fun toggleFixedWidth() {
        val t = selItem as? TextItem ?: return
        val pre = snapNow()
        t.isFixedWidth = !t.isFixedWidth
        t.refit()
        single?.invalidate()
        updateMore()
        invalidate()
        onItemsChanged?.invoke()
        if (pre != null) onRecord?.invoke(pre)
    }

    /**
     * Mini panel con un SeekBar para un número del texto seleccionado (espaciado de letras o altura de línea; dos decimales). El
     * texto cambia en tiempo real (y su recuadro: [apply] cambia el dato y aquí se reajusta); se guarda al soltar o al cerrar el
     * panel y cada vez que se abre cuenta como UN paso del historial.
     */
    private fun showTextSlider(anchor: View, title: String, min: Float, max: Float, current: (TextItem) -> Float, apply: (TextItem, Float) -> Unit) {
        val item = selItem as? TextItem ?: return
        val ctx = context
        val ink = ctx.getColor(R.color.ink)
        val acc = ThemeUtils.accent(ctx)
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(12), dp(16), dp(12))
        col.background = UiKit.rect(ctx, ctx.getColor(R.color.sf2), 16, ctx.getColor(R.color.ln2))
        val start = ((current(item) - min) * 100f).roundToInt().coerceIn(0, ((max - min) * 100f).roundToInt())
        fun fmt(p: Int) = title + ": " + String.format("%.2f", min + p / 100f)
        val label = UiKit.text(ctx, fmt(start), 15, ink)
        col.addView(label)
        val seek = SeekBar(ctx)
        seek.max = ((max - min) * 100f).roundToInt()
        seek.progress = start
        seek.progressTintList = ColorStateList.valueOf(acc)
        seek.thumbTintList = ColorStateList.valueOf(acc)
        seek.progressBackgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.ln2))
        val sp = LinearLayout.LayoutParams(dp(220), -2)
        sp.topMargin = dp(6)
        col.addView(seek, sp)
        var dirty = false
        val pre = snapNow() // la hoja antes de tocar el valor
        var recorded = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                label.text = fmt(p)
                if (fromUser) {
                    if (!recorded && pre != null) {
                        recorded = true
                        onRecord?.invoke(pre) // una sola entrada en el historial por cada vez que se abre el panel
                    }
                    apply(item, min + p / 100f)
                    item.refit()
                    dirty = true
                    single?.invalidate() // se ve al instante
                    updateMore()
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}

            override fun onStopTrackingTouch(sb: SeekBar) {
                if (dirty) {
                    dirty = false
                    onItemsChanged?.invoke()
                }
            }
        })
        val pw = makePopup(col) {
            if (dirty) {
                dirty = false
                onItemsChanged?.invoke()
            }
        }
        placeBeside(pw, anchor, col.measuredWidth, col.measuredHeight)
    }

    /**
     * Alineado del texto seleccionado: tres íconos (izquierda, centro, derecha; el actual resaltado). Elegir uno lo aplica, lo guarda
     * y es un paso del historial. Se nota cuando el texto tiene varias líneas (ancho fijo).
     */
    private fun showTextAlign(anchor: View) {
        val t = selItem as? TextItem ?: return
        val ctx = context
        val ink = ctx.getColor(R.color.ink)
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(dp(4), dp(4), dp(4), dp(4))
        row.background = UiKit.rect(ctx, ctx.getColor(R.color.sf2), 16, ctx.getColor(R.color.ln2))
        val icons = intArrayOf(Icons.ALIGN_L, Icons.ALIGN_C, Icons.ALIGN_R)
        for (i in 0..2) {
            val b = UiKit.iconBtn(ctx, icons[i], ink, 44, 22) {
                dismissMenu()
                if (t.textAlign != i) {
                    val pre = snapNow()
                    t.textAlign = i
                    single?.invalidate()
                    invalidate()
                    onItemsChanged?.invoke()
                    if (pre != null) onRecord?.invoke(pre)
                }
            }
            if (t.textAlign == i) UiKit.ripple(ctx, b, 12, ThemeUtils.accentBg(ctx))
            row.addView(b, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        val pw = makePopup(row) {}
        placeBeside(pw, anchor, row.measuredWidth, row.measuredHeight)
    }

    /**
     * Panel de opacidad: porcentaje y un SeekBar de 0 a 100. Cambia la opacidad del elemento en tiempo real (el alpha con el
     * que se dibuja) y la guarda al soltar el control o al cerrar el panel.
     */
    private fun showOpacity(anchor: View) {
        val item = selItem ?: return
        val ctx = context
        val ink = ctx.getColor(R.color.ink)
        val acc = ThemeUtils.accent(ctx)
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(16), dp(12), dp(16), dp(12))
        col.background = UiKit.rect(ctx, ctx.getColor(R.color.sf2), 16, ctx.getColor(R.color.ln2))
        val start = (item.opacity.coerceIn(0f, 1f) * 100f).roundToInt()
        val label = UiKit.text(ctx, "Opacidad: $start%", 15, ink)
        col.addView(label)
        val seek = SeekBar(ctx)
        seek.max = 100
        seek.progress = start
        seek.progressTintList = ColorStateList.valueOf(acc)
        seek.thumbTintList = ColorStateList.valueOf(acc)
        seek.progressBackgroundTintList = ColorStateList.valueOf(ctx.getColor(R.color.ln2))
        val sp = LinearLayout.LayoutParams(dp(220), -2)
        sp.topMargin = dp(6)
        col.addView(seek, sp)
        var dirty = false
        val pre = snapNow() // la hoja antes de tocar la opacidad
        var recorded = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                label.text = "Opacidad: $p%"
                if (fromUser) {
                    if (!recorded && pre != null) {
                        recorded = true
                        onRecord?.invoke(pre) // una sola entrada en el historial por cada vez que se abre el panel
                    }
                    item.opacity = p / 100f
                    dirty = true
                    single?.invalidate() // se ve al instante
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {}

            override fun onStopTrackingTouch(sb: SeekBar) {
                if (dirty) {
                    dirty = false
                    itemChanged(item)
                }
            }
        })
        val pw = makePopup(col) {
            if (dirty) {
                dirty = false
                itemChanged(item)
            }
        }
        placeBeside(pw, anchor, col.measuredWidth, col.measuredHeight)
    }

    override fun onDetachedFromWindow() {
        dismissMenu()
        super.onDetachedFromWindow()
    }

    /**
     * Visible solo con un elemento seleccionado. Se coloca a la izquierda del recuadro, centrado en su borde izquierdo
     * (el tirador de la mitad izquierda), a 36 dp de él en la dirección "hacia afuera" del elemento, así que acompaña
     * el giro, el tamaño, el zoom y el desplazamiento. Se mantiene dentro del contenedor.
     */
    private fun updateMore() {
        notifySelection() // updateMore se llama cada vez que cambia la selección
        // Un trazo seleccionado se dibuja transformado en su lugar de la capa (el original no se dibuja mientras tanto).
        val wantLift = selItem as? StrokeItem
        val pv = single
        if (pv != null && pv.lifted !== wantLift) {
            pv.lifted = wantLift
            pv.invalidate()
        }
        val b = more ?: return
        val item = selItem
        if (item == null || tool != 4 || continuous || cropMode || lassoMode || b.parent !== this) {
            hideMore(b)
            return
        }
        val pts = handlePts(item)
        val c = pageToScreen(item.bounds.centerX(), item.bounds.centerY())
        if (pts == null || c == null || width == 0 || height == 0) {
            hideMore(b)
            return
        }
        var ux = pts[6] - c[0] // del centro hacia el borde izquierdo (tirador 3)
        var uy = pts[7] - c[1]
        val n = hypot(ux, uy)
        if (n < 1e-3f) {
            ux = -1f
            uy = 0f
        } else {
            ux /= n
            uy /= n
        }
        val half = 22f * d
        val gap = half + 14f * d
        val bx = (pts[6] + ux * gap).coerceIn(half, max(half, width - half))
        val by = (pts[7] + uy * gap).coerceIn(half, max(half, height - half))
        // Bloqueada: el candado ocupa el lugar del botón de 3 puntos (y el menú, si estaba abierto, se cierra).
        val lb = lockBtn
        val shown = if (item.isLocked && lb != null) lb else b
        val other = if (shown === b) lb else b
        if (other != null && other.visibility != INVISIBLE) {
            other.visibility = INVISIBLE
            if (other === b) dismissMenu()
        }
        shown.x = bx - half
        shown.y = by - half
        if (shown.visibility != VISIBLE) shown.visibility = VISIBLE
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, bt: Int) {
        super.onLayout(changed, l, t, r, bt)
        if (changed) dismissMenu() // cambió el tamaño (por ejemplo, al girar la tablet): el menú quedaría mal colocado
        updateMore()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        drawSelection(canvas)
        drawLinkHint(canvas)
    }

    /** Recuadro, 8 tiradores y círculo de giro del elemento seleccionado (se dibuja encima de la hoja, sin recorte). */
    private fun drawSelection(c: Canvas) {
        if (tool != 4 || continuous) return
        if (multiSel.isNotEmpty() && !cropMode && !lassoMode) {
            drawMulti(c)
            return
        }
        val item = selItem ?: return
        if (lassoMode) {
            drawLasso(c)
            return
        }
        if (cropMode) {
            drawCrop(c, item)
            return
        }
        val pts = handlePts(item) ?: return
        val acc = ThemeUtils.accentHi(context)
        val ink = context.getColor(R.color.ink)
        val locked = item.isLocked
        ovStroke.color = if (locked) context.getColor(R.color.mut) else acc
        val path = Path()
        path.moveTo(pts[0], pts[1])
        path.lineTo(pts[4], pts[5])
        path.lineTo(pts[14], pts[15])
        path.lineTo(pts[10], pts[11])
        path.close()
        c.drawPath(path, ovStroke)
        if (locked) {
            // Bloqueada: contorno gris y tiradores pequeños y apagados (no se usan); sin círculo de giro.
            for (i in 0 until 8) {
                ovFill.color = context.getColor(R.color.ln2)
                c.drawCircle(pts[i * 2], pts[i * 2 + 1], 4f * d, ovFill)
                c.drawCircle(pts[i * 2], pts[i * 2 + 1], 4f * d, ovStroke)
            }
            return
        }
        c.drawLine(pts[2], pts[3], pts[16], pts[17], ovStroke)
        for (i in 0 until 8) {
            ovFill.color = ink
            c.drawCircle(pts[i * 2], pts[i * 2 + 1], 6f * d, ovFill)
            c.drawCircle(pts[i * 2], pts[i * 2 + 1], 6f * d, ovStroke)
        }
        ovFill.color = acc
        c.drawCircle(pts[16], pts[17], 9f * d, ovFill)
        ovStroke.color = ink
        c.drawCircle(pts[16], pts[17], 9f * d, ovStroke)
    }

    /** Selección múltiple: un contorno fino por objeto y la caja del grupo con sus 8 tiradores y el círculo de giro. */
    private fun drawMulti(c: Canvas) {
        val pts = handlePtsFor(grpB, grpRot) ?: return
        val acc = ThemeUtils.accentHi(context)
        val ink = context.getColor(R.color.ink)
        ovStroke.color = acc
        val w0 = ovStroke.strokeWidth
        ovStroke.strokeWidth = 1f * d
        ovStroke.alpha = 0x99
        // Un contorno por objeto; con muchos trazos seleccionados solo se dibuja el del grupo (para no frenar la hoja).
        val boxes = multiSel.size <= 40
        val gm = if (manip == M_GMOVE || manip == M_GRESIZE || manip == M_GROT) gMat else null
        for (im in multiSel) {
            if (im is StrokeItem && !boxes) continue
            val q = pageToScreenQuad(im.bounds, im.rotation, if (im is StrokeItem) gm else null) ?: continue
            c.drawPath(q, ovStroke)
        }
        ovStroke.strokeWidth = w0
        ovStroke.color = acc
        val path = Path()
        path.moveTo(pts[0], pts[1])
        path.lineTo(pts[4], pts[5])
        path.lineTo(pts[14], pts[15])
        path.lineTo(pts[10], pts[11])
        path.close()
        c.drawPath(path, ovStroke)
        c.drawLine(pts[2], pts[3], pts[16], pts[17], ovStroke)
        for (i in 0 until 8) {
            ovFill.color = ink
            c.drawCircle(pts[i * 2], pts[i * 2 + 1], 6f * d, ovFill)
            c.drawCircle(pts[i * 2], pts[i * 2 + 1], 6f * d, ovStroke)
        }
        ovFill.color = acc
        c.drawCircle(pts[16], pts[17], 9f * d, ovFill)
        ovStroke.color = ink
        c.drawCircle(pts[16], pts[17], 9f * d, ovStroke)
    }

    /** Modo recorte: capa negra al 50 % sobre la imagen (menos la ventana), contorno de la ventana y sus 8 tiradores. */
    private fun drawCrop(c: Canvas, item: SelectableItem) {
        val img = pageToScreenQuad(item.bounds, item.rotation) ?: return
        val win = pageToScreenQuad(cropB, item.rotation) ?: return
        val v = single ?: return
        val pg = floatArrayOf(0f, 0f, v.spec.wMm, 0f, v.spec.wMm, v.spec.hMm, 0f, v.spec.hMm)
        val page = Path()
        for (i in 0 until 4) {
            val s = pageToScreen(pg[i * 2], pg[i * 2 + 1]) ?: return
            if (i == 0) page.moveTo(s[0], s[1]) else page.lineTo(s[0], s[1])
        }
        page.close()
        val mask = Path()
        mask.fillType = Path.FillType.EVEN_ODD
        mask.addPath(img)
        mask.addPath(win)
        val n = c.save()
        c.clipPath(page) // lo que se sale de la hoja no se ve, tampoco su sombra
        ovFill.color = 0x80000000.toInt()
        c.drawPath(mask, ovFill)
        c.restoreToCount(n)
        val acc = ThemeUtils.accentHi(context)
        val ink = context.getColor(R.color.ink)
        ovStroke.color = acc
        c.drawPath(win, ovStroke)
        val pts = handlePtsFor(cropB, item.rotation) ?: return
        for (i in 0 until 8) {
            ovFill.color = ink
            c.drawCircle(pts[i * 2], pts[i * 2 + 1], 6f * d, ovFill)
            c.drawCircle(pts[i * 2], pts[i * 2 + 1], 6f * d, ovStroke)
        }
    }

    /** Cuadrilátero (en pantalla) de un rectángulo de la hoja con su giro; [m] (mm de la hoja) se aplica a sus esquinas si no es null. */
    private fun pageToScreenQuad(b: RectF, rot: Float, m: Matrix? = null): Path? {
        val path = Path()
        val xs = intArrayOf(-1, 1, 1, -1)
        val ys = intArrayOf(-1, -1, 1, 1)
        for (i in 0 until 4) {
            val p = Xf.toPage(b.centerX(), b.centerY(), rot, xs[i] * b.width() / 2f, ys[i] * b.height() / 2f)
            if (m != null) m.mapPoints(p)
            val s = pageToScreen(p[0], p[1]) ?: return null
            if (i == 0) path.moveTo(s[0], s[1]) else path.lineTo(s[0], s[1])
        }
        path.close()
        return path
    }

    // ---------- Pellizco sobre la imagen seleccionada ----------

    /**
     * Con la herramienta Seleccionar y UNA imagen seleccionada (sin bloquear, en una capa sin bloquear), un pellizco cuyo punto medio cae
     * sobre la imagen la escala desde su centro. En cualquier otro caso (sin selección, el pellizco fuera de la imagen, texto, trazo, grupo,
     * modos de recorte) no se hace nada aquí y el pellizco sigue siendo el zoom de la hoja de siempre.
     */
    private fun beginPinchScale(e: MotionEvent) {
        pinchImg = null
        pinchPre = null
        pinchMoved = false
        if (continuous || tool != 4 || cropMode || lassoMode || multiSel.isNotEmpty()) return
        val img = selItem as? ImageItem ?: return
        if (img.isLocked || !itemExists(img)) return
        val d0 = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
        if (d0 < 1f) return
        val p = toPage((e.getX(0) + e.getX(1)) / 2f, (e.getY(0) + e.getY(1)) / 2f) ?: return
        if (!img.hit(p[0], p[1])) return
        pinchImg = img
        pinchB0.set(img.bounds)
        pinchD0 = d0
        pinchPre = snapNow()
    }

    /** Mientras los dedos se mueven: el recuadro de la imagen es el inicial por el cociente de distancias entre los dedos (desde su centro). */
    private fun pinchScale(e: MotionEvent) {
        val img = pinchImg ?: return
        val d = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
        if (d < 1f || pinchD0 < 1f) return
        val k = d / pinchD0
        // Apoyar dos dedos y apenas moverlos no cambia nada ni cuenta como un paso del historial.
        if (!pinchMoved && abs(k - 1f) < 0.02f) return
        pinchMoved = true
        img.scaleFrom(pinchB0, k)
        single?.invalidate()
        updateMore() // el botón de 3 puntos sigue al recuadro
        invalidate() // y el recuadro con sus 8 tiradores se vuelve a calcular con la matriz actual de la hoja
    }

    /** Al soltar los dedos: si la imagen cambió de tamaño, UN paso del historial (la hoja de antes) y se guardan las capas. */
    private fun endPinchScale() {
        if (pinchImg == null) return
        val pre = pinchPre
        val moved = pinchMoved
        pinchImg = null
        pinchPre = null
        pinchMoved = false
        if (moved) {
            if (pre != null) onRecord?.invoke(pre)
            onItemsChanged?.invoke()
        }
        single?.invalidate()
        updateMore()
        invalidate()
    }

    // ---------- Gestos de vista ----------

    private fun initTwo(e: MotionEvent) {
        val x0 = e.getX(0)
        val y0 = e.getY(0)
        val x1 = e.getX(1)
        val y1 = e.getY(1)
        pMx = (x0 + x1) / 2f
        pMy = (y0 + y1) / 2f
        pDist = hypot(x1 - x0, y1 - y0)
        pAng = Math.toDegrees(atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())).toFloat()
    }

    private fun twoFinger(e: MotionEvent) {
        if (pinchImg != null) {
            pinchScale(e) // el pellizco es de la imagen: la hoja no se mueve
            return
        }
        val x0 = e.getX(0)
        val y0 = e.getY(0)
        val x1 = e.getX(1)
        val y1 = e.getY(1)
        val mx = (x0 + x1) / 2f
        val my = (y0 + y1) / 2f
        val dist = hypot(x1 - x0, y1 - y0)
        val ang = Math.toDegrees(atan2((y1 - y0).toDouble(), (x1 - x0).toDouble())).toFloat()
        if (pDist > 0f && dist > 0f) {
            val nz = (z * dist / pDist).coerceIn(minZ(), maxZ)
            val f = nz / z
            if (continuous) {
                tx = mx - f * (pMx - tx)
                ty = my - f * (pMy - ty)
            } else {
                var da = ang - pAng
                if (da > 180f) da -= 360f
                if (da < -180f) da += 360f
                val cx = width / 2f
                val cy = height / 2f
                val vx = pMx - cx - tx
                val vy = pMy - cy - ty
                val rad = Math.toRadians(da.toDouble())
                val cs = cos(rad).toFloat()
                val sn = sin(rad).toFloat()
                tx = mx - cx - f * (vx * cs - vy * sn)
                ty = my - cy - f * (vx * sn + vy * cs)
                rot += da
            }
            z = nz
            clamp()
            applyTransform()
            notifyPage()
        }
        pMx = mx
        pMy = my
        pDist = dist
        pAng = ang
    }

    private fun oneFinger(e: MotionEvent) {
        val dx = e.x - lx
        val dy = e.y - ly
        lx = e.x
        ly = e.y
        if (continuous || ((tool == 0 || tool == 4) && z > 1.05f)) {
            tx += dx
            ty += dy
            clamp()
            applyTransform()
            notifyPage()
        }
    }

    private fun goTo(n: Int, forward: Boolean) {
        if (n < 0 || n >= specs.size || n == index) return
        finishText() // antes de cambiar de hoja: el texto se guarda en la hoja donde se escribió
        index = n
        endManip()
        cancelCrop()
        selItem = null
        multiSel.clear()
        resetTransform()
        rebuild()
        single?.let {
            it.alpha = 0.4f
            it.translationX = (if (forward) 0.2f else -0.2f) * width
            it.animate().alpha(1f).translationX(0f).setDuration(160).start()
        }
        onPage?.invoke()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (specs.isEmpty()) return false
        if (eyeColor != null) return handleEyedropper(e) // modo gotero: los toques solo sirven para elegir un color
        if (editor != null) {
            // Se está escribiendo un texto: un toque fuera del cuadro lo guarda (y ese gesto no hace nada más).
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                finishText()
                swallowTouch = true
            }
            if (swallowTouch) {
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallowTouch = false
                return true
            }
        }
        val stylus = e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
        val moveMode = layerMoveMode && !continuous && single != null
        val toolActive = (tool != 0 || moveMode) && !continuous && single != null
        val textTool = toolActive && !moveMode && tool == 6
        val drawTool = toolActive && !moveMode && tool != 4 && tool != 6
        val selTool = toolActive && !moveMode && tool == 4
        if (stylus) lastStylusT = e.eventTime
        // Sin herramienta el stylus no mueve la vista (queda reservado para dibujar).
        if (e.pointerCount == 1 && stylus && !toolActive) return false
        if (!toolActive) gd.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                mode = 1
                multi = false
                sx = e.x
                sy = e.y
                lx = e.x
                ly = e.y
                vel?.recycle()
                vel = VelocityTracker.obtain()
                vel?.addMovement(e)
                downTime = e.eventTime
                startLinkHint(e)
                if (moveMode) beginLayerMove(e) else if (drawTool) beginStroke(e, stylus) else if (selTool) beginSelect(e, stylus)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.pointerCount == 2) {
                    cancelStroke() // un segundo dedo = gesto de vista, no trazo
                    stopLinkHint()
                    endManip()
                    mode = 2
                    multi = true
                    initTwo(e)
                    if (selTool) beginPinchScale(e) // sobre la imagen seleccionada: el pellizco la escala; si no, zoom de la hoja
                }
            }
            MotionEvent.ACTION_MOVE -> {
                vel?.addMovement(e)
                if ((linkCand != null || linkHint != null) && hypot(e.x - sx, e.y - sy) > touchSlop) stopLinkHint()
                if (mode == 2 && e.pointerCount >= 2) twoFinger(e)
                else if (mode == 1) {
                    if (penDown) drawMove(e, stylus) else if (manip != 0) selMove(e) else oneFinger(e)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (e.pointerCount == 2) {
                    endPinchScale() // al soltar los dedos: un solo paso del historial
                    val rest = if (e.actionIndex == 0) 1 else 0
                    mode = 1
                    lx = e.getX(rest)
                    ly = e.getY(rest)
                    pDist = 0f
                }
            }
            MotionEvent.ACTION_UP -> {
                endPinchScale()
                vel?.addMovement(e)
                vel?.computeCurrentVelocity(1000)
                // Un toque corto y quieto sobre una imagen con enlace lo abre en vez de dibujar o mover la vista.
                val tapLink = if (!multi && !continuous && !moveMode && (tool == 0 || tool == 1 || tool == 3) &&
                    e.eventTime - downTime < 450 && hypot(e.x - sx, e.y - sy) < touchSlop
                ) linkAt(e) else null
                if (penDown && tapLink != null) discardStroke() else if (penDown) endStroke(e)
                endManip()
                stopLinkHint()
                if (tapLink is Linkable) onOpenLink?.invoke(tapLink)
                // Herramienta texto: un toque corto y quieto abre un texto nuevo (espacio vacío) o el que se tocó.
                if (textTool && !multi && e.eventTime - downTime < 500 && hypot(e.x - sx, e.y - sy) < touchSlop) textTap(e)
                if (!multi && !toolActive) {
                    if (continuous) {
                        val b = contBounds()
                        scroller.fling(
                            tx.toInt(), ty.toInt(), (vel?.xVelocity ?: 0f).toInt(), (vel?.yVelocity ?: 0f).toInt(),
                            b[0].toInt(), b[1].toInt(), b[2].toInt(), b[3].toInt()
                        )
                        postInvalidateOnAnimation()
                    } else if (z <= 1.05f) {
                        val dx = e.x - sx
                        val dy = e.y - sy
                        if (abs(dx) > max(dp(64), (width * 0.12f).toInt()) && abs(dx) > 2 * abs(dy)) {
                            // Las hojas van de izquierda a derecha: deslizar a la izquierda avanza.
                            if (dx < 0) goTo(index + 1, true) else goTo(index - 1, false)
                        }
                    }
                }
                vel?.recycle()
                vel = null
                mode = 0
            }
            MotionEvent.ACTION_CANCEL -> {
                if (penDown) cancelStroke()
                endPinchScale()
                endManip()
                stopLinkHint()
                vel?.recycle()
                vel = null
                mode = 0
            }
        }
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            tx = scroller.currX.toFloat()
            ty = scroller.currY.toFloat()
            clamp()
            applyTransform()
            notifyPage()
            postInvalidateOnAnimation()
        }
    }
}
