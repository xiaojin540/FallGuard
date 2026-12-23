package com.xiaojin.fallguard

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

/**
 * 前台守护服务：
 * 1. 持续监听加速度传感器，调用 FallDetector 判断跌倒；
 * 2. 判定跌倒后播放最大音量铃声 + 震动 + 全屏通知；
 * 3. 倒计时结束仍未取消，就给所有紧急联系人发送带位置的求助短信。
 */
class FallDetectionService : Service(), SensorEventListener {

    companion object {
        private const val TAG = "FallDetectionService"

        const val ACTION_START = "com.xiaojin.fallguard.action.START"
        const val ACTION_STOP = "com.xiaojin.fallguard.action.STOP"
        const val ACTION_TEST_FALL = "com.xiaojin.fallguard.action.TEST_FALL"
        const val ACTION_CANCEL_ALARM = "com.xiaojin.fallguard.action.CANCEL_ALARM"
        const val ACTION_SEND_SOS = "com.xiaojin.fallguard.action.SEND_SOS"
        const val ACTION_ALARM_STATE = "com.xiaojin.fallguard.action.ALARM_STATE"

        const val EXTRA_STATE = "state"
        const val STATE_ALARMING = "alarming"
        const val STATE_SOS_SENT = "sos_sent"
        const val STATE_CANCELLED = "cancelled"

        private const val CHANNEL_GUARD = "guard_channel"
        private const val CHANNEL_ALERT = "alert_channel"
        private const val NOTIF_GUARD_ID = 1001
        private const val NOTIF_ALERT_ID = 1002

        // 以下状态供报警界面读取（同一进程内）
        @Volatile var isRunning = false
            private set
        @Volatile var isAlarming = false
            private set
        @Volatile var alarmEndAt = 0L
            private set
        @Volatile var sosSent = false
            private set
        @Volatile var sosMessage = ""
            private set
        @Volatile var lastAlarmIsTest = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, FallDetectionService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, FallDetectionService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                context.stopService(Intent(context, FallDetectionService::class.java))
            }
        }

        fun testFall(context: Context) {
            val intent = Intent(context, FallDetectionService::class.java).setAction(ACTION_TEST_FALL)
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancelAlarm(context: Context) {
            val intent = Intent(context, FallDetectionService::class.java).setAction(ACTION_CANCEL_ALARM)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "取消报警失败", e)
            }
        }

        fun requestSos(context: Context) {
            val intent = Intent(context, FallDetectionService::class.java).setAction(ACTION_SEND_SOS)
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "发送求助失败", e)
            }
        }
    }

    private lateinit var notificationManager: NotificationManager
    private lateinit var sensorManager: SensorManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var detector = FallDetector(FallDetector.Config.forSensitivity(Sensitivity.MEDIUM))

    private val handler = Handler(Looper.getMainLooper())
    private var alarmRunnable: Runnable? = null
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var temporaryForTest = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        sensorManager = getSystemService(SensorManager::class.java)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                AppSettings.setGuardEnabled(this, true)
                temporaryForTest = false
                if (!ensureForeground()) return START_NOT_STICKY
                if (isRunning) {
                    // 灵敏度可能改了，重新创建检测器
                    detector = FallDetector(FallDetector.Config.forSensitivity(AppSettings.sensitivity(this)))
                } else {
                    startMonitoring()
                }
                updateGuardNotification()
            }

            ACTION_STOP -> {
                AppSettings.setGuardEnabled(this, false)
                cancelAlarmInternal(notifyUi = true)
                stopMonitoring()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TEST_FALL -> {
                if (!ensureForeground()) return START_NOT_STICKY
                if (!isRunning && AppSettings.isGuardEnabled(this)) {
                    startMonitoring()
                }
                if (!isRunning) temporaryForTest = true
                triggerFall(isTest = true)
            }

            ACTION_CANCEL_ALARM -> {
                cancelAlarmInternal(notifyUi = true)
                if (!isRunning && !isAlarming) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            ACTION_SEND_SOS -> {
                sendSosNow()
                if (!isRunning && !isAlarming) stopSelf()
            }

            else -> {
                if (!ensureForeground()) return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopMonitoring()
        stopAlarmFeedback()
        handler.removeCallbacksAndMessages(null)
        isAlarming = false
        isRunning = false
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 前台通知

    private fun createChannels() {
        val guard = NotificationChannel(
            CHANNEL_GUARD, "守护运行状态", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "守护运行时的常驻通知"
            setShowBadge(false)
        }
        val alert = NotificationChannel(
            CHANNEL_ALERT, "跌倒报警", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "检测到跌倒时的全屏报警通知"
            setSound(null, null)       // 铃声由 App 自己循环播放（保证最大音量）
            enableVibration(false)     // 震动由 App 自己控制
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannels(listOf(guard, alert))
    }

    private fun buildGuardNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_GUARD)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("跌倒守护运行中")
            .setContentText("正在监测手机姿态，检测到跌倒会响铃并发送求助短信")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateGuardNotification() {
        if (isRunning) {
            try {
                notificationManager.notify(NOTIF_GUARD_ID, buildGuardNotification())
            } catch (_: Exception) {
            }
        }
    }

    private fun ensureForeground(): Boolean {
        val notification = buildGuardNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_GUARD_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
            } else {
                startForeground(NOTIF_GUARD_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 失败", e)
            EventLog.add(this, "启动失败", "前台服务启动失败：${e.javaClass.simpleName}")
            stopSelf()
            false
        }
    }

    private fun showAlertNotification(text: String, actionsEnabled: Boolean) {
        val openAlarm = PendingIntent.getActivity(
            this, 20,
            Intent(this, AlarmActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 21,
            Intent(this, FallDetectionService::class.java).setAction(ACTION_CANCEL_ALARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val sosPi = PendingIntent.getService(
            this, 22,
            Intent(this, FallDetectionService::class.java).setAction(ACTION_SEND_SOS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (actionsEnabled) "检测到疑似跌倒" else "跌倒守护")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(openAlarm, true)
            .setContentIntent(openAlarm)
            .setOngoing(true)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (actionsEnabled) {
            builder.addAction(0, "我没事", cancelPi)
            builder.addAction(0, "立即呼救", sosPi)
        } else {
            builder.addAction(0, "关闭", cancelPi)
        }
        try {
            notificationManager.notify(NOTIF_ALERT_ID, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "报警通知发送失败", e)
        }
    }

    // ---------------------------------------------------------------- 传感器监听

    private fun startMonitoring() {
        val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (accelerometer == null) {
            EventLog.add(this, "启动失败", "这台手机没有加速度传感器")
            return
        }
        detector = FallDetector(FallDetector.Config.forSensitivity(AppSettings.sensitivity(this)))
        sensorManager.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_GAME)
        acquireWakeLock()
        isRunning = true
    }

    private fun stopMonitoring() {
        if (isRunning) {
            try {
                sensorManager.unregisterListener(this)
            } catch (_: Exception) {
            }
        }
        isRunning = false
        releaseWakeLock()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FallGuard::GuardWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        if (isAlarming) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val magnitude = sqrt(x * x + y * y + z * z)
        if (detector.feed(event.timestamp / 1_000_000L, magnitude)) {
            triggerFall(isTest = false)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ---------------------------------------------------------------- 报警流程

    private fun triggerFall(isTest: Boolean) {
        if (isAlarming) return
        isAlarming = true
        sosSent = false
        sosMessage = ""
        lastAlarmIsTest = isTest

        val seconds = AppSettings.countdownSeconds(this)
        alarmEndAt = SystemClock.elapsedRealtime() + seconds * 1000L

        EventLog.add(
            this,
            if (isTest) "模拟跌倒（测试）" else "检测到跌倒",
            "倒计时 $seconds 秒，超时后自动给紧急联系人发短信"
        )

        startAlarmFeedback()
        showAlertNotification("$seconds 秒后自动发送求助短信，请点击“我没事”取消", actionsEnabled = true)

        // 多数系统允许直接弹出；部分系统会拦截后台启动界面，此时由全屏通知兜底
        try {
            val intent = Intent(this, AlarmActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "直接打开报警界面失败，等待全屏通知拉起", e)
        }

        broadcastAlarmState(STATE_ALARMING)

        val runnable = Runnable { sendSosNow() }
        alarmRunnable = runnable
        handler.postDelayed(runnable, seconds * 1000L)
    }

    private fun sendSosNow() {
        if (!isAlarming || sosSent) return
        alarmRunnable?.let { handler.removeCallbacks(it) }
        alarmRunnable = null
        sosSent = true

        val contacts = AppSettings.contacts(this)
        val timeText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

        if (contacts.isEmpty()) {
            EventLog.add(this, "呼救失败", "还没有设置紧急联系人")
            finishSos("未设置紧急联系人，请手动求助")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            EventLog.add(this, "呼救失败", "没有授予发送短信权限")
            finishSos("没有短信权限，无法发送求助短信，请手动求助")
            return
        }

        sosMessage = "正在获取位置并发送求助短信…"
        broadcastAlarmState(STATE_SOS_SENT)
        showAlertNotification(sosMessage, actionsEnabled = false)

        val prefix = if (lastAlarmIsTest) "【跌倒守护·测试】" else "【跌倒守护】"
        val baseText = "${prefix}我可能跌倒了，请尽快联系我！时间：$timeText"

        LocationHelper.getLocation(this, 6000) { location ->
            val text = if (location != null) {
                val lat = String.format(Locale.US, "%.6f", location.latitude)
                val lng = String.format(Locale.US, "%.6f", location.longitude)
                "$baseText 位置：https://maps.google.com/?q=$lat,$lng"
            } else {
                "$baseText（未能获取到位置）"
            }

            val ok = SmsSender.sendToAll(this, contacts.map { it.phone }, text)
            if (ok) {
                EventLog.add(
                    this, "已发送求助短信",
                    "已通知：${contacts.joinToString("、") { it.name.ifBlank { it.phone } }}"
                )
                finishSos("已发送求助短信给 ${contacts.size} 位紧急联系人")
            } else {
                EventLog.add(this, "短信发送失败", "请检查短信权限、信号或电话卡状态")
                finishSos("短信发送失败，请检查短信权限、信号或电话卡状态")
            }
        }
    }

    private fun finishSos(message: String) {
        sosMessage = message
        stopAlarmFeedback()
        showAlertNotification(message, actionsEnabled = false)
        broadcastAlarmState(STATE_SOS_SENT)
    }

    private fun cancelAlarmInternal(notifyUi: Boolean) {
        val wasAlarming = isAlarming
        val wasSosSent = sosSent
        alarmRunnable?.let { handler.removeCallbacks(it) }
        alarmRunnable = null
        stopAlarmFeedback()
        isAlarming = false
        alarmEndAt = 0L
        sosSent = false
        sosMessage = ""
        notificationManager.cancel(NOTIF_ALERT_ID)

        if (wasAlarming) {
            val testSuffix = if (lastAlarmIsTest) "（测试）" else ""
            if (wasSosSent) {
                EventLog.add(this, "已关闭报警$testSuffix", "求助流程已结束")
            } else {
                EventLog.add(this, "已取消报警$testSuffix", "用户确认安全")
            }
        }
        if (notifyUi) broadcastAlarmState(STATE_CANCELLED)

        if (temporaryForTest) {
            temporaryForTest = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun broadcastAlarmState(state: String) {
        try {
            sendBroadcast(
                Intent(ACTION_ALARM_STATE).setPackage(packageName).putExtra(EXTRA_STATE, state)
            )
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------- 声音与震动

    private fun startAlarmFeedback() {
        startAlarmSound()
        startVibration()
    }

    private fun startAlarmSound() {
        if (player != null) return
        try {
            val am = getSystemService(AudioManager::class.java)
            if (am != null) {
                // 报警时把闹钟音量调到最大
                am.setStreamVolume(
                    AudioManager.STREAM_ALARM,
                    am.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                    0
                )
            }
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: return
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(this@FallDetectionService, uri)
                isLooping = true
                setVolume(1f, 1f)
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "无法播放报警铃声", e)
            try {
                player?.release()
            } catch (_: Exception) {
            }
            player = null
        }
    }

    private fun startVibration() {
        try {
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            }
            vibrator = v
            v?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 800, 400, 800, 400), 0)
            )
        } catch (e: Exception) {
            Log.w(TAG, "无法震动", e)
        }
    }

    private fun stopAlarmFeedback() {
        try {
            player?.stop()
            player?.release()
        } catch (_: Exception) {
        }
        player = null
        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        vibrator = null
    }
}
