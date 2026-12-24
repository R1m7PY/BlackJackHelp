package com.grand.blackjackhelper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** Плавающее окно: подсказка, карты, счёт, диагностика, тумблер «Туз». */
class OverlayHint(private val context: Context) {

    private var root: LinearLayout? = null
    private var adviceView: TextView? = null
    private var infoView: TextView? = null
    private var statsView: TextView? = null
    private var softView: TextView? = null
    private var dbgView: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var wm: WindowManager? = null

    private var last: FrameAnalyzer.TableState? = null
    private var softMode = 0 // 0 авто, 1 мягкая, 2 жёсткая

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (root != null) return
        wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xD90A2A21.toInt())
            setPadding(30, 20, 30, 20)

            val advice = TextView(context).apply {
                text = "…"
                setTextColor(Color.parseColor("#8AA39A"))
                textSize = 28f
                gravity = Gravity.CENTER
            }
            val info = TextView(context).apply {
                text = "Анализ запущен…"
                setTextColor(Color.parseColor("#9DC3B0"))
                textSize = 13f
                gravity = Gravity.CENTER
            }
            val stats = TextView(context).apply {
                text = FrameAnalyzer.statusLine()
                setTextColor(Color.parseColor("#6E8F82"))
                textSize = 11f
                gravity = Gravity.CENTER
                setPadding(0, 10, 0, 0)
            }
            val soft = TextView(context).apply {
                text = "Туз: авто"
                setTextColor(Color.parseColor("#F3D568"))
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, 10, 0, 0)
            }
            soft.setOnClickListener {
                softMode = (softMode + 1) % 3
                soft.text = when (softMode) {
                    0 -> "Туз: авто"; 1 -> "Туз: рука МЯГКАЯ"; else -> "Туз: рука ЖЁСТКАЯ"
                }
                render()
            }
            val dbg = TextView(context).apply {
                text = ""
                setTextColor(Color.parseColor("#57756A"))
                textSize = 10f
                gravity = Gravity.CENTER
                setPadding(0, 6, 0, 0)
            }
            dbgView = dbg
            adviceView = advice; infoView = info; statsView = stats; softView = soft
            addView(advice)
            addView(info)
            addView(stats)
            addView(soft)
            addView(dbg)
        }

        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = 40
        p.y = 60

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        box.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = p.x; startY = p.y
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (dragging || Math.abs(dx) > 10 || Math.abs(dy) > 10) {
                        dragging = true
                        p.x = startX + dx.toInt()
                        p.y = startY + dy.toInt()
                        try { wm?.updateViewLayout(v, p) } catch (_: Exception) {}
                    }
                    dragging
                }
                else -> dragging
            }
        }

        wm?.addView(box, p)
        root = box
        params = p
    }

    fun rect(): Rect? {
        val r = root ?: return null
        if (r.width <= 0 || r.height <= 0) return null
        // координаты берём у самой вьюхи с экрана — они всегда в системе
        // координат дисплея, как и буфер захвата, при любом повороте
        val loc = IntArray(2)
        r.getLocationOnScreen(loc)
        val m = 40 // запас на тень/скругления окна
        return Rect(loc[0] - m, loc[1] - m, loc[0] + r.width + m, loc[1] + r.height + m)
    }

    fun update(st: FrameAnalyzer.TableState) {
        last = st
        render()
    }

    fun render() {
        val advice = adviceView ?: return
        val info = infoView ?: return
        val stats = statsView ?: return
        stats.text = FrameAnalyzer.statusLine()
        dbgView?.text = FrameAnalyzer.debug

        val st = last
        if (st == null) {
            advice.setTextColor(Color.parseColor("#8AA39A"))
            advice.text = "…"
            info.text = when {
                FrameAnalyzer.noCapture ->
                    "Разрешение на запись экрана не сработало — останови и запусти анализ заново"
                FrameAnalyzer.frames == 0 && FrameAnalyzer.polls == 0 -> "Запуск анализа…"
                FrameAnalyzer.frames == 0 ->
                    "Поверхность захвата не отдаёт кадры — останови и запусти анализ заново"
                else -> "Обрабатываю кадры…"
            }
            return
        }
        if (st.waiting) {
            advice.setTextColor(Color.parseColor("#8AA39A"))
            advice.text = "…"
            info.text = "Ожидание ставок…"
            return
        }
        val cardsLine = if (st.myCardsLine.isNotEmpty())
            "Карты: ${st.myCardsLine} = ${st.myCardsSum ?: "?"}" else ""
        if (!st.myTurn) {
            advice.setTextColor(Color.parseColor("#8AA39A"))
            advice.text = "ЖДИ"
            info.text = if (cardsLine.isEmpty()) st.detail else cardsLine + "\n" + st.detail
            return
        }
        val ms = st.myScore
        val du = st.dealerUp
        val partial = st.partialLabel
        if (ms != null && du == null && partial != null) {
            // дилер не читается: показываем решение, если оно не зависит от его карты
            advice.setTextColor(
                when {
                    partial.startsWith("ВЗЯТЬ") -> Color.parseColor("#F0C33C")
                    partial.startsWith("ХВАТИТЬ") -> Color.parseColor("#4FD1C5")
                    else -> Color.parseColor("#8AA39A")
                }
            )
            advice.text = partial
            info.text = if (cardsLine.isEmpty()) st.detail else cardsLine + "\n" + st.detail
            return
        }
        if (ms == null || du == null) {
            advice.setTextColor(Color.parseColor("#8AA39A"))
            advice.text = "…"
            info.text = if (cardsLine.isEmpty()) st.detail else cardsLine + "\n" + st.detail
            return
        }
        val soft = when (softMode) { 0 -> st.soft; 1 -> true; else -> false }
        val d = StrategyEngine.decide(ms, soft, st.canDouble, du)
        val color = when (d.action) {
            StrategyEngine.Action.DOUBLE -> "#B07CF0"
            StrategyEngine.Action.STAND -> "#4FD1C5"
            StrategyEngine.Action.HIT -> "#F0C33C"
            else -> "#F3D568"
        }
        advice.setTextColor(Color.parseColor(color))
        advice.text = d.label
        info.text = buildString {
            if (cardsLine.isNotEmpty()) append(cardsLine + "\n")
            append(d.why)
            append("\n")
            append(st.detail)
        }
    }

    fun remove() {
        try { root?.let { wm?.removeView(it) } } catch (_: Exception) {}
        root = null
    }
}
