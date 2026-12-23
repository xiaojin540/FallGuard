package com.xiaojin.fallguard

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var tvStatus: TextView
    private lateinit var tvLive: TextView
    private lateinit var btnToggle: MaterialButton
    private lateinit var spSensitivity: Spinner
    private lateinit var spCountdown: Spinner
    private lateinit var llContacts: LinearLayout
    private lateinit var llPermissions: LinearLayout
    private lateinit var etName: EditText
    private lateinit var etPhone: EditText
    private lateinit var btnAdd: MaterialButton
    private lateinit var btnTest: MaterialButton
    private lateinit var tvEvents: TextView

    private lateinit var sensorManager: SensorManager
    private lateinit var powerManager: PowerManager
    private lateinit var notificationManager: NotificationManager
    private var accelerometer: Sensor? = null
    private var pendingStart = false

    private val countdownOptions = listOf(10, 15, 30)
    private val countdownLabels = listOf("10 秒", "15 秒（推荐）", "30 秒")

    private class PermRowView(
        val button: MaterialButton,
        val status: TextView,
        val desc: String,
        val check: () -> Boolean
    )

    private val permRows = ArrayList<PermRowView>()

    private val refreshHandler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            updateStatus()
            refreshHandler.postDelayed(this, 1000L)
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updatePermissions()
        if (pendingStart) {
            pendingStart = false
            if (hasStartPermissions()) {
                startGuard()
            } else {
                toast("需要授予“身体活动识别”和通知权限才能开启守护")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvLive = findViewById(R.id.tvLive)
        btnToggle = findViewById(R.id.btnToggle)
        spSensitivity = findViewById(R.id.spSensitivity)
        spCountdown = findViewById(R.id.spCountdown)
        llContacts = findViewById(R.id.llContacts)
        llPermissions = findViewById(R.id.llPermissions)
        etName = findViewById(R.id.etName)
        etPhone = findViewById(R.id.etPhone)
        btnAdd = findViewById(R.id.btnAdd)
        btnTest = findViewById(R.id.btnTest)
        tvEvents = findViewById(R.id.tvEvents)

        sensorManager = getSystemService(SensorManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        setupSensitivitySpinner()
        setupCountdownSpinner()
        setupPermissionRows()
        setupButtons()

        if (accelerometer == null) {
            tvLive.text = "未检测到加速度传感器，无法使用自动跌倒检测"
        }
    }

    override fun onResume() {
        super.onResume()
        accelerometer?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        updateStatus()
        updatePermissions()
        refreshContacts()
        updateEvents()
        refreshHandler.removeCallbacks(refreshRunnable)
        refreshHandler.post(refreshRunnable)
    }

    override fun onPause() {
        refreshHandler.removeCallbacks(refreshRunnable)
        try {
            sensorManager.unregisterListener(this)
        } catch (_: Exception) {
        }
        super.onPause()
    }

    // ---------------------------------------------------------------- 设置项

    private fun setupSensitivitySpinner() {
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item, Sensitivity.entries.map { it.label }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spSensitivity.adapter = adapter
        spSensitivity.setSelection(AppSettings.sensitivity(this).ordinal)
        spSensitivity.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val level = Sensitivity.entries[position]
                if (level != AppSettings.sensitivity(this@MainActivity)) {
                    AppSettings.setSensitivity(this@MainActivity, level)
                    if (FallDetectionService.isRunning) {
                        // 重新发送 START，让新灵敏度立即生效并刷新检测器
                        FallDetectionService.start(this@MainActivity)
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun setupCountdownSpinner() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, countdownLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spCountdown.adapter = adapter
        val saved = AppSettings.countdownSeconds(this)
        spCountdown.setSelection(countdownOptions.indexOf(saved).coerceAtLeast(0))
        spCountdown.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                AppSettings.setCountdownSeconds(this@MainActivity, countdownOptions[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun setupButtons() {
        btnToggle.setOnClickListener {
            if (FallDetectionService.isRunning) {
                FallDetectionService.stop(this)
                toast("已停止守护")
                refreshHandler.postDelayed({ updateStatus() }, 400L)
                return@setOnClickListener
            }
            if (accelerometer == null) {
                toast("这台手机没有加速度传感器，无法使用自动跌倒检测")
                return@setOnClickListener
            }
            if (!hasStartPermissions()) {
                pendingStart = true
                val missing = ArrayList<String>()
                if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACTIVITY_RECOGNITION)) {
                    missing.add(Manifest.permission.ACTIVITY_RECOGNITION)
                }
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    missing.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                permLauncher.launch(missing.toTypedArray())
            } else {
                startGuard()
            }
        }

        btnAdd.setOnClickListener {
            val name = etName.text.toString().trim()
            val phone = etPhone.text.toString().trim().replace(" ", "").replace("-", "")
            if (!Regex("^\\+?[0-9]{5,20}$").matches(phone)) {
                toast("请输入正确的手机号")
                return@setOnClickListener
            }
            val list = AppSettings.contacts(this).toMutableList()
            if (list.any { it.phone == phone }) {
                toast("这个号码已经添加过了")
                return@setOnClickListener
            }
            list.add(Contact(name.ifBlank { "联系人" }, phone))
            AppSettings.saveContacts(this, list)
            etName.text.clear()
            etPhone.text.clear()
            refreshContacts()
            toast("已添加紧急联系人")
        }

        btnTest.setOnClickListener {
            btnTest.isEnabled = false
            FallDetectionService.testFall(this)
            toast("已触发模拟跌倒，听到铃声后可在报警页点“我没事”取消")
            refreshHandler.postDelayed({
                btnTest.isEnabled = true
                updateStatus()
                updateEvents()
            }, 1500L)
        }
    }

    private fun startGuard() {
        FallDetectionService.start(this)
        toast("守护已开启，请把手机随身携带")
        refreshHandler.postDelayed({
            updateStatus()
            updateEvents()
        }, 600L)
    }

    // ---------------------------------------------------------------- 权限

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasStartPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACTIVITY_RECOGNITION)) return false
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) return false
        return true
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun setupPermissionRows() {
        // 1. 身体活动识别（Android 10+ 前台服务健康类型需要）
        addPermRow(
            title = "身体活动识别（开启守护必须）",
            desc = "系统要求，用于运行跌倒检测前台服务",
            check = {
                Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACTIVITY_RECOGNITION)
            },
            action = { permLauncher.launch(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION)) }
        )
        // 2. 通知
        addPermRow(
            title = "通知权限（开启守护必须）",
            desc = "用于显示守护状态和跌倒全屏报警",
            check = {
                Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)
            },
            action = { permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
        )
        // 3. 短信
        addPermRow(
            title = "发送短信",
            desc = "倒计时结束自动给紧急联系人发求助短信",
            check = { granted(Manifest.permission.SEND_SMS) },
            action = { permLauncher.launch(arrayOf(Manifest.permission.SEND_SMS)) }
        )
        // 4. 位置
        addPermRow(
            title = "位置信息",
            desc = "在求助短信里附带当前位置链接",
            check = {
                granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    granted(Manifest.permission.ACCESS_COARSE_LOCATION)
            },
            action = {
                permLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        )
        // 5. 电池优化白名单
        addPermRow(
            title = "忽略电池优化",
            desc = "防止锁屏后被系统限制或杀掉",
            check = { powerManager.isIgnoringBatteryOptimizations(packageName) },
            action = {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        toast("请到系统设置里手动允许后台运行")
                    }
                }
            }
        )
        // 6. 全屏通知（Android 14+）
        addPermRow(
            title = "全屏通知（Android 14 及以上）",
            desc = "锁屏状态下直接弹出报警页面",
            check = {
                Build.VERSION.SDK_INT < 34 || notificationManager.canUseFullScreenIntent()
            },
            action = {
                if (Build.VERSION.SDK_INT >= 34) {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        toast("请到系统设置里允许“全屏通知”")
                    }
                }
            }
        )
    }

    private fun addPermRow(title: String, desc: String, check: () -> Boolean, action: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tvTitle = TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_main))
        }
        val tvState = TextView(this).apply { textSize = 12f }
        texts.addView(tvTitle)
        texts.addView(tvState)
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val btn = MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = "去授权"
            textSize = 13f
            minWidth = 0
            minimumWidth = 0
            insetTop = 0
            insetBottom = 0
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)
            )
            setOnClickListener { action() }
        }
        row.addView(btn)
        llPermissions.addView(row)
        permRows.add(PermRowView(btn, tvState, desc, check))
    }

    private fun updatePermissions() {
        for (row in permRows) {
            val ok = row.check()
            row.status.text = if (ok) "已授权" else "未授权 · ${row.desc}"
            row.status.setTextColor(
                ContextCompat.getColor(this, if (ok) R.color.primary else R.color.text_secondary)
            )
            row.button.text = if (ok) "已授权" else "去授权"
            row.button.isEnabled = !ok
        }
    }

    // ---------------------------------------------------------------- 界面刷新

    private fun updateStatus() {
        val running = FallDetectionService.isRunning
        if (running) {
            tvStatus.text = "● 守护中"
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.primary))
            btnToggle.text = "停止守护"
            btnToggle.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.danger))
        } else {
            tvStatus.text = "○ 未开启"
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            btnToggle.text = "开始守护"
            btnToggle.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        }
        if (accelerometer == null) {
            tvLive.text = "未检测到加速度传感器，无法使用自动跌倒检测"
        }
    }

    private fun refreshContacts() {
        llContacts.removeAllViews()
        val contacts = AppSettings.contacts(this)
        if (contacts.isEmpty()) {
            val tv = TextView(this).apply {
                text = "还没有紧急联系人，跌倒后无法自动发送求助短信。"
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                setPadding(0, dp(6), 0, dp(6))
            }
            llContacts.addView(tv)
            return
        }
        val inflater = LayoutInflater.from(this)
        for ((index, contact) in contacts.withIndex()) {
            val view = inflater.inflate(R.layout.item_contact, llContacts, false)
            view.findViewById<TextView>(R.id.tvContactName).text = contact.name.ifBlank { "联系人" }
            view.findViewById<TextView>(R.id.tvContactPhone).text = contact.phone
            view.findViewById<ImageButton>(R.id.btnDeleteContact).setOnClickListener {
                val list = AppSettings.contacts(this).toMutableList()
                if (index in list.indices) {
                    list.removeAt(index)
                    AppSettings.saveContacts(this, list)
                    refreshContacts()
                    toast("已删除联系人")
                }
            }
            llContacts.addView(view)
        }
    }

    private fun updateEvents() {
        val events = EventLog.recent(this, 6)
        if (events.isEmpty()) {
            tvEvents.text = "暂无记录"
            return
        }
        val format = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        tvEvents.text = events.joinToString("\n") {
            "${format.format(Date(it.time))}  ${it.title} · ${it.detail}"
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 实时加速度显示

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val magnitude = sqrt(x * x + y * y + z * z)
        tvLive.text = String.format(
            Locale.US, "当前加速度：%.1f m/s²（静止时约为 9.8）", magnitude
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
