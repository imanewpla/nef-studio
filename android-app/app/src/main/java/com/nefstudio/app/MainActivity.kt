package com.nefstudio.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val selectedUris = mutableListOf<Uri>()
    private var quality = 92
    private var beautyLevel = 0
    private var slimFace = 0
    private var bigEyes = 0
    private var chinReshape = 0
    private var slimNose = 0

    private lateinit var btnPickFiles: MaterialButton
    private lateinit var tvSelectedSummary: TextView
    private lateinit var tvQualityValue: TextView
    private lateinit var seekQuality: SeekBar
    private lateinit var btnQ98: MaterialButton
    private lateinit var btnQ92: MaterialButton
    private lateinit var btnQ82: MaterialButton
    private lateinit var rgResize: RadioGroup
    private lateinit var tvBeautyValue: TextView
    private lateinit var seekBeauty: SeekBar
    private lateinit var btnB0: MaterialButton
    private lateinit var btnB30: MaterialButton
    private lateinit var btnB60: MaterialButton
    private lateinit var btnB90: MaterialButton
    private lateinit var tvReshapeSummary: TextView
    private lateinit var btnROff: MaterialButton
    private lateinit var btnRNatural: MaterialButton
    private lateinit var btnRStudio: MaterialButton
    private lateinit var tvSlimFaceValue: TextView
    private lateinit var seekSlimFace: SeekBar
    private lateinit var tvBigEyesValue: TextView
    private lateinit var seekBigEyes: SeekBar
    private lateinit var tvChinReshapeValue: TextView
    private lateinit var seekChinReshape: SeekBar
    private lateinit var tvSlimNoseValue: TextView
    private lateinit var seekSlimNose: SeekBar
    private lateinit var swKeepExif: SwitchMaterial
    private lateinit var swStripGps: SwitchMaterial
    private lateinit var btnConvert: MaterialButton
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var resultsContainer: LinearLayout

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        selectedUris.clear()
        var skipped = 0
        for (uri in uris) {
            val name = NefConverter.queryDisplayName(this, uri).lowercase()
            if (name.endsWith(".nef") || name.endsWith(".nrw")) {
                selectedUris.add(uri)
            } else {
                skipped++
            }
        }
        if (skipped > 0) {
            Toast.makeText(this, "已跳过 $skipped 个非尼康 RAW 文件", Toast.LENGTH_SHORT).show()
        }
        updateSelectionUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPickFiles = findViewById(R.id.btnPickFiles)
        tvSelectedSummary = findViewById(R.id.tvSelectedSummary)
        tvQualityValue = findViewById(R.id.tvQualityValue)
        seekQuality = findViewById(R.id.seekQuality)
        btnQ98 = findViewById(R.id.btnQ98)
        btnQ92 = findViewById(R.id.btnQ92)
        btnQ82 = findViewById(R.id.btnQ82)
        rgResize = findViewById(R.id.rgResize)
        tvBeautyValue = findViewById(R.id.tvBeautyValue)
        seekBeauty = findViewById(R.id.seekBeauty)
        btnB0 = findViewById(R.id.btnB0)
        btnB30 = findViewById(R.id.btnB30)
        btnB60 = findViewById(R.id.btnB60)
        btnB90 = findViewById(R.id.btnB90)
        tvReshapeSummary = findViewById(R.id.tvReshapeSummary)
        btnROff = findViewById(R.id.btnROff)
        btnRNatural = findViewById(R.id.btnRNatural)
        btnRStudio = findViewById(R.id.btnRStudio)
        tvSlimFaceValue = findViewById(R.id.tvSlimFaceValue)
        seekSlimFace = findViewById(R.id.seekSlimFace)
        tvBigEyesValue = findViewById(R.id.tvBigEyesValue)
        seekBigEyes = findViewById(R.id.seekBigEyes)
        tvChinReshapeValue = findViewById(R.id.tvChinReshapeValue)
        seekChinReshape = findViewById(R.id.seekChinReshape)
        tvSlimNoseValue = findViewById(R.id.tvSlimNoseValue)
        seekSlimNose = findViewById(R.id.seekSlimNose)
        swKeepExif = findViewById(R.id.swKeepExif)
        swStripGps = findViewById(R.id.swStripGps)
        btnConvert = findViewById(R.id.btnConvert)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)
        resultsContainer = findViewById(R.id.resultsContainer)

        btnPickFiles.setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                setQuality(progress + 50, fromSeekBar = true)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnQ98.setOnClickListener { setQuality(98, false) }
        btnQ92.setOnClickListener { setQuality(92, false) }
        btnQ82.setOnClickListener { setQuality(82, false) }

        seekBeauty.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) setBeautyLevel(progress, fromSeekBar = true)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnB0.setOnClickListener { setBeautyLevel(0, false) }
        btnB30.setOnClickListener { setBeautyLevel(30, false) }
        btnB60.setOnClickListener { setBeautyLevel(60, false) }
        btnB90.setOnClickListener { setBeautyLevel(90, false) }

        btnROff.setOnClickListener {
            slimFace = 0; bigEyes = 0; chinReshape = 0; slimNose = 0
            syncReshapeUi(fromSeekBar = false)
        }
        btnRNatural.setOnClickListener {
            slimFace = 30; bigEyes = 20; chinReshape = 25; slimNose = 20
            syncReshapeUi(fromSeekBar = false)
        }
        btnRStudio.setOnClickListener {
            slimFace = 55; bigEyes = 30; chinReshape = 45; slimNose = 35
            syncReshapeUi(fromSeekBar = false)
        }

        seekSlimFace.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) { slimFace = progress; syncReshapeUi(true) }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        seekBigEyes.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) { bigEyes = progress; syncReshapeUi(true) }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        seekChinReshape.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) { chinReshape = progress; syncReshapeUi(true) }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        seekSlimNose.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) { slimNose = progress; syncReshapeUi(true) }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        swKeepExif.setOnCheckedChangeListener { _, isChecked ->
            swStripGps.isEnabled = isChecked
            swStripGps.alpha = if (isChecked) 1.0f else 0.45f
        }

        btnConvert.setOnClickListener { startConversion() }
    }

    private fun setQuality(value: Int, fromSeekBar: Boolean) {
        quality = value.coerceIn(50, 100)
        tvQualityValue.text = quality.toString()
        if (!fromSeekBar) {
            seekQuality.progress = quality - 50
        }
        stylePresetButton(btnQ98, quality == 98)
        stylePresetButton(btnQ92, quality == 92)
        stylePresetButton(btnQ82, quality == 82)
    }

    private fun setBeautyLevel(value: Int, fromSeekBar: Boolean) {
        beautyLevel = value.coerceIn(0, 100)
        tvBeautyValue.text = when (beautyLevel) {
            0 -> "关闭"
            30 -> "1档 轻度 (30%)"
            60 -> "2档 自然 (60%)"
            90 -> "3档 精致 (90%)"
            else -> "自定义 ${beautyLevel}%"
        }
        if (!fromSeekBar) {
            seekBeauty.progress = beautyLevel
        }
        stylePresetButton(btnB0, beautyLevel == 0)
        stylePresetButton(btnB30, beautyLevel == 30)
        stylePresetButton(btnB60, beautyLevel == 60)
        stylePresetButton(btnB90, beautyLevel == 90)
    }

    private fun syncReshapeUi(fromSeekBar: Boolean) {
        if (!fromSeekBar) {
            seekSlimFace.progress = slimFace
            seekBigEyes.progress = bigEyes
            seekChinReshape.progress = chinReshape
            seekSlimNose.progress = slimNose
        }
        tvSlimFaceValue.text = "${slimFace}%"
        tvBigEyesValue.text = "${bigEyes}%"
        tvChinReshapeValue.text = "${chinReshape}%"
        tvSlimNoseValue.text = "${slimNose}%"

        val isOff = slimFace == 0 && bigEyes == 0 && chinReshape == 0 && slimNose == 0
        val isNatural = slimFace == 30 && bigEyes == 20 && chinReshape == 25 && slimNose == 20
        val isStudio = slimFace == 55 && bigEyes == 30 && chinReshape == 45 && slimNose == 35

        tvReshapeSummary.text = when {
            isOff -> "关闭"
            isNatural -> "自然微调"
            isStudio -> "精致上镜"
            else -> "自定义"
        }
        stylePresetButton(btnROff, isOff)
        stylePresetButton(btnRNatural, isNatural)
        stylePresetButton(btnRStudio, isStudio)
    }

    private fun stylePresetButton(btn: MaterialButton, active: Boolean) {
        val color = ContextCompat.getColor(this, if (active) R.color.accent else R.color.text_secondary)
        val stroke = ContextCompat.getColor(this, if (active) R.color.accent else R.color.border_subtle)
        btn.setTextColor(color)
        btn.strokeColor = android.content.res.ColorStateList.valueOf(stroke)
    }

    private fun updateSelectionUi() {
        if (selectedUris.isEmpty()) {
            tvSelectedSummary.text = "尚未选择文件（支持 .NEF / .NRW）"
            btnConvert.isEnabled = false
            btnConvert.text = "开始转换并保存到相册"
        } else {
            val previewNames = selectedUris.take(3).joinToString("、") {
                NefConverter.queryDisplayName(this, it)
            }
            val more = if (selectedUris.size > 3) " 等 ${selectedUris.size} 张" else ""
            tvSelectedSummary.text = "已选择：$previewNames$more"
            btnConvert.isEnabled = true
            btnConvert.text = "开始转换 (${selectedUris.size} 张)"
        }
    }

    private fun currentSettings(): ConvertSettings {
        val preset = when (rgResize.checkedRadioButtonId) {
            R.id.rb4K -> ResizePreset.LONG_4096
            R.id.rb2560 -> ResizePreset.LONG_2560
            R.id.rb1920 -> ResizePreset.LONG_1920
            R.id.rbHalf -> ResizePreset.PERCENT_50
            else -> ResizePreset.ORIGINAL
        }
        return ConvertSettings(
            quality = quality,
            resizePreset = preset,
            keepExif = swKeepExif.isChecked,
            stripGps = swStripGps.isChecked,
            beautyLevel = beautyLevel,
            slimFace = slimFace,
            bigEyes = bigEyes,
            chinReshape = chinReshape,
            slimNose = slimNose
        )
    }

    private fun startConversion() {
        if (selectedUris.isEmpty()) return
        val settings = currentSettings()
        val urisToProcess = selectedUris.toList()

        btnConvert.isEnabled = false
        btnPickFiles.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.max = urisToProcess.size
        progressBar.progress = 0
        resultsContainer.removeAllViews()

        lifecycleScope.launch {
            var success = 0
            var failed = 0

            for ((index, uri) in urisToProcess.withIndex()) {
                val name = NefConverter.queryDisplayName(this@MainActivity, uri)
                tvStatus.text = "正在转换 (${index + 1}/${urisToProcess.size})：$name"

                val result = withContext(Dispatchers.IO) {
                    runCatching { NefConverter.convertUri(this@MainActivity, uri, settings) }
                }

                result.onSuccess { res ->
                    success++
                    addResultCard(res)
                }.onFailure { err ->
                    failed++
                    Toast.makeText(
                        this@MainActivity,
                        "$name 转换失败：${err.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                progressBar.progress = index + 1
            }

            btnConvert.isEnabled = true
            btnPickFiles.isEnabled = true
            tvStatus.text = "转换完成：成功 $success 张${if (failed > 0) "，失败 $failed 张" else ""}（已保存到 相册/NEF Studio）"
        }
    }

    private fun addResultCard(res: ConvertResult) {
        val view = LayoutInflater.from(this).inflate(R.layout.item_result, resultsContainer, false)
        val ivThumb = view.findViewById<ImageView>(R.id.ivThumb)
        val tvFilename = view.findViewById<TextView>(R.id.tvFilename)
        val tvDimensions = view.findViewById<TextView>(R.id.tvDimensions)
        val tvExif = view.findViewById<TextView>(R.id.tvExif)
        val btnShare = view.findViewById<MaterialButton>(R.id.btnShare)

        if (res.thumbnail != null) {
            ivThumb.setImageBitmap(res.thumbnail)
        }
        tvFilename.text = res.outputName
        val exifLabel = if (res.exifPreserved) "EXIF 已保留" else "无 EXIF"
        val beautyLabel = if (res.beautyLevel > 0) " · 美颜 ${res.beautyLevel}%" else ""
        tvDimensions.text = "${res.width}×${res.height} · ${formatSize(res.originalSize)} → ${formatSize(res.outputSize)} · $exifLabel$beautyLabel"
        tvExif.text = res.exifSummary

        btnShare.setOnClickListener {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, res.savedUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "分享 ${res.outputName}"))
        }

        resultsContainer.addView(view)
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "${bytes}B"
            bytes < 1024 * 1024 -> String.format("%.1fKB", bytes / 1024.0)
            else -> String.format("%.2fMB", bytes / (1024.0 * 1024.0))
        }
    }
}
