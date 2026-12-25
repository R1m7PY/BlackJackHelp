package com.grand.blackjackhelper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v1.8.3. Каждый этап запуска помечается в FrameAnalyzer.stage — в плавающем окне
 * видно, на какой ступени что-то сломалось. Токен согласия дублируется через
 * буфер ProjectionGate, чтобы не терялся при передаче интентом.
 *
 * Кадры анализируются строго по одному: пока предыдущий кадр в OCR, новые
 * пропускаются. Это защищает общее состояние FrameAnalyzer/StrategyEngine
 * от гонок и не даёт очереди OCR расти при медленном распознавании.
 */
object ProjectionGate {
    @Volatile var code: Int = 0
    @Volatile var data: Intent? = null
}

class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val POLL_MS = 700L

        fun start(context: Context, resultCode: Int, data: Intent) {
            ProjectionGate.code = resultCode
            ProjectionGate.data = data
            val i = Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
            ContextCompat.startForegroundService(context, i)
        }
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: OverlayHint? = null
    private val handler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var startedAt = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val analysisBusy = AtomicBoolean(false)

    private val heartbeat = object : Runnable {
        override fun run() {
            try {
                if (projection == null && startedAt > 0) {
                    val waited = System.currentTimeMillis() - startedAt
                    if (waited > 12000 && FrameAnalyzer.lastError.isBlank() &&
                        FrameAnalyzer.stage.startsWith("сервис")
                    ) {
                        FrameAnalyzer.lastError =
                            "проекция не создана — вернись в приложение и нажми Старт"
                    }
                }
                if (wakeLock?.isHeld != true) {
                    try { wakeLock?.acquire(30 * 1000L) } catch (_: Exception) {}
                }
                overlay?.render()
            } catch (_: Exception) {}
            handler.postDelayed(this, 2000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Если процесс упадёт из-за неперехваченной ошибки — при перезапуске службы
        // причина появится в окне как «crash: …». Это главный диагностический пункт.
        try {
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                FrameAnalyzer.lastError = "crash: " +
                        (e.message ?: e.javaClass.simpleName) +
                        " @" + (t?.name ?: "main")
                FrameAnalyzer.intentState = "процесс перезапускается…"
            }
        } catch (_: Exception) {}
        startedAt = System.currentTimeMillis()
        FrameAnalyzer.svcStart = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        FrameAnalyzer.intentState = "интент: жду"
        try {
            startForegroundNotification()
            FrameAnalyzer.stage = "сервис активен"
        } catch (e: Exception) {
            FrameAnalyzer.lastError = "fg: " + (e.message ?: e.javaClass.simpleName)
        }
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "grandblackjack:cap")
            wakeLock?.acquire(10 * 60 * 1000L)
        } catch (_: Exception) {}
        overlay = OverlayHint(this)
        try { overlay?.show() } catch (e: Exception) {
            FrameAnalyzer.lastError = "overlay: " + (e.message ?: e.javaClass.simpleName)
        }
        handler.post(heartbeat)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null) return START_STICKY
        when {
            intent != null && intent.hasExtra(EXTRA_CODE) -> {
                FrameAnalyzer.intentState = "интент: есть"
                val code = intent.getIntExtra(EXTRA_CODE, -1)
                val data: Intent? = try {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(EXTRA_DATA)
                } catch (e: Exception) {
                    null
                } ?: ProjectionGate.data
                if (code != -1 && data != null) {
                    trySetup(code, data)
                    return START_STICKY
                }
                FrameAnalyzer.intentState = "интент: без данных"
            }
            intent == null -> FrameAnalyzer.intentState = "интент: перезапуск после сбоя"
            else -> FrameAnalyzer.intentState = "интент: пустой"
        }
        val g = ProjectionGate.data
        if (g != null && ProjectionGate.code != 0) {
            FrameAnalyzer.intentState = FrameAnalyzer.intentState + " → из буфера"
            trySetup(ProjectionGate.code, g)
            return START_STICKY
        }
        FrameAnalyzer.noCapture = true
        FrameAnalyzer.lastError = "проекция потеряна — открой приложение и нажми Старт заново"
        return START_STICKY
    }

    private fun trySetup(resultCode: Int, data: Intent) {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p: MediaProjection = mpm.getMediaProjection(resultCode, data)
            projection = p
            // callback ДО createVirtualDisplay (обязателен на Android 14+)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    try { stopSelf() } catch (_: Exception) {}
                }
            }, handler)
            FrameAnalyzer.stage = "projection ок"

            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            // игра всегда в горизонтальной ориентации — создаём буфер в ландшафте,
            // иначе кадр сжимается в портретный буфер и OCR почти не читает экран
            var w = maxOf(metrics.widthPixels, metrics.heightPixels)
            var h = minOf(metrics.widthPixels, metrics.heightPixels)
            FrameAnalyzer.capW = w
            FrameAnalyzer.capH = h

            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4)
            FrameAnalyzer.stage = "reader ок"

            display = p.createVirtualDisplay(
                "bjcap", w, h, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader!!.surface, null, handler
            )
            if (display == null) {
                FrameAnalyzer.noCapture = true
                FrameAnalyzer.lastError = "createVirtualDisplay вернул null"
                return
            }
            FrameAnalyzer.stage = "display ок"

            startPolling()
        } catch (e: Exception) {
            FrameAnalyzer.noCapture = true
            FrameAnalyzer.lastError = "setup: " + (e.message ?: e.javaClass.simpleName)
        }
    }

    private fun startPolling() {
        FrameAnalyzer.stage = "опрос идёт"
        val t = HandlerThread("bjcap-poll").also { it.start() }
        captureThread = t
        val h = Handler(t.looper)
        captureHandler = h
        val task = object : Runnable {
            override fun run() {
                try {
                    val rd = reader
                    if (rd != null) {
                        FrameAnalyzer.polls++
                        val img = try { rd.acquireLatestImage() } catch (e: Exception) {
                            FrameAnalyzer.lastError = "poll: " + (e.message ?: "")
                            null
                        }
                        if (img != null) {
                            val bmp: Bitmap? = try { img.toBitmap() } catch (e: Exception) {
                                FrameAnalyzer.errors++
                                FrameAnalyzer.lastError = "кадр: " + (e.message ?: "")
                                null
                            }
                            try { img.close() } catch (_: Exception) {}
                            if (bmp != null) {
                                if (!analysisBusy.compareAndSet(false, true)) {
                                    // Предыдущий кадр ещё в OCR. Не запускаем второй
                                    // анализ: FrameAnalyzer и StrategyEngine хранят
                                    // общее состояние и не рассчитаны на параллельную работу.
                                    bmp.recycle()
                                } else {
                                    scope.launch {
                                        try {
                                            // Виртуальный дисплей и View нельзя читать
                                            // из фонового потока — берём прямоугольник
                                            // оверлея на main-потоке.
                                            val ovr = withContext(Dispatchers.Main) {
                                                overlay?.rect()
                                            }
                                            val st = FrameAnalyzer.analyze(bmp, ovr)
                                            withContext(Dispatchers.Main) { overlay?.update(st) }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            FrameAnalyzer.errors++
                                            FrameAnalyzer.lastError =
                                                "analyze: " + (e.message ?: e.javaClass.simpleName)
                                        } finally {
                                            try {
                                                bmp.recycle()
                                            } finally {
                                                analysisBusy.set(false)
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            FrameAnalyzer.pollEmpty++
                            if (FrameAnalyzer.pollEmpty >= 8 &&
                                FrameAnalyzer.frames == 0 &&
                                FrameAnalyzer.lastError.isBlank()
                            ) {
                                FrameAnalyzer.lastError = "поверхность не отдаёт кадры"
                            }
                        }
                    }
                } catch (e: Exception) {
                    FrameAnalyzer.errors++
                    FrameAnalyzer.lastError = "poll: " + (e.message ?: "")
                }
                h.postDelayed(this, POLL_MS)
            }
        }
        h.post(task)
    }

    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val rowPadding = rowStride - pixelStride * width
        val tmp = Bitmap.createBitmap(
            width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888
        )
        tmp.copyPixelsFromBuffer(plane.buffer)
        if (rowPadding == 0) return tmp
        return Bitmap.createBitmap(tmp, 0, 0, width, height).also { tmp.recycle() }
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel("bj", "BJ Помощник", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "bj")
            .setContentTitle("BJ Помощник: анализ экрана")
            .setContentText("Смотри подсказку в плавающем окне поверх игры")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
        try { handler.removeCallbacks(heartbeat) } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        scope.cancel()
        try { captureHandler?.removeCallbacksAndMessages(null) } catch (_: Exception) {}
        try { captureThread?.quitSafely() } catch (_: Exception) {}
        try { display?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        overlay?.remove()
        projection = null
        super.onDestroy()
    }
}
