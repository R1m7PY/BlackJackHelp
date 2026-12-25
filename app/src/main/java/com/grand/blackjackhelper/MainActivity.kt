package com.grand.blackjackhelper

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var bankEdit: EditText
    private lateinit var decksEdit: EditText

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            try {
                ScreenCaptureService.start(this, res.resultCode, res.data!!)
                status.text = "Анализ запущен — вернись в игру.\n" +
                        "Если окно замерло на «Запуск анализа…»: вернись в приложение " +
                        "и нажми «Старт» ещё раз. Диагностика — в нижних строках окна."
            } catch (e: Exception) {
                status.text = "Ошибка запуска: " + (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        bankEdit = findViewById(R.id.bank)
        decksEdit = findViewById(R.id.decks)

        if (StrategyEngine.bank > 0) bankEdit.setText(StrategyEngine.bank.toInt().toString())
        decksEdit.setText(StrategyEngine.decks.toString())

        findViewById<Button>(R.id.btnOverlayPerm).setOnClickListener {
            startActivity(
                android.content.Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        }

        findViewById<Button>(R.id.btnBattery).setOnClickListener {
            try {
                startActivity(
                    android.content.Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                Toast.makeText(this, "Настройки не открылись: " + (e.message ?: ""),
                    Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            val bank = bankEdit.text.toString().toFloatOrNull() ?: 0f
            val decks = decksEdit.text.toString().toIntOrNull()?.coerceIn(1, 8) ?: 6
            StrategyEngine.configure(bank, decks)
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Сначала дай разрешение «Поверх других окон»", Toast.LENGTH_LONG).show()
                startActivity(
                    android.content.Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }

        findViewById<Button>(R.id.btnStop).setOnClickListener {
            stopService(android.content.Intent(this, ScreenCaptureService::class.java))
            status.text = "Остановлен"
        }

        findViewById<Button>(R.id.btnResetShoe).setOnClickListener {
            FrameAnalyzer.resetShoeAndTracker()
            Toast.makeText(this, "Счёт сброшен", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnDumpLog).setOnClickListener {
            val data = synchronized(FrameAnalyzer.dumpLog) {
                FrameAnalyzer.dumpLog.joinToString("\n")
            }
            if (data.isBlank()) {
                Toast.makeText(this, "Лог пуст — сначала запусти анализ", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val cv = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "ocr_log.txt")
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    }
                    val uri = contentResolver.insert(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv
                    )
                    if (uri == null) throw IllegalStateException("не удалось создать файл")
                    contentResolver.openOutputStream(uri)?.use {
                        it.write(data.toByteArray())
                    }
                } else {
                    val dir = getExternalFilesDir(null)
                    java.io.File(dir, "ocr_log.txt").writeText(data)
                }
                Toast.makeText(
                    this,
                    "Лог сохранён: файл ocr_log.txt в «Загрузках» (новые копии могут идти с номером: ocr_log (1).txt)",
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this, "Не получилось: " + (e.message ?: e.javaClass.simpleName),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
