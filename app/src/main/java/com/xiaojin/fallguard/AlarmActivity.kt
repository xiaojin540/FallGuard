package com.xiaojin.fallguard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import kotlin.math.ceil

/**
 * 跌倒报警界面：全屏红色、显示倒计时。
 * 用户点“我没事”取消；倒计时结束或点“立即发送求助短信”则给紧急联系人发短信。
 */
class AlarmActivity : AppCompatActivity() {

    private lateinit var tvCountdown: TextView
    private lateinit var tvAlarmSub: TextView
    private lateinit var btnSafe: MaterialButton
    private lateinit var btnSos: MaterialButton

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500L)
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getStringExtra(FallDetectionService.EXTRA_STATE)
            if (state == FallDetectionService.STATE_CANCELLED) {
                finish()
                return
            }
            refresh()
        }
    }
    private var receiverRegistered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        setContentView(R.layout.activity_alarm)

        tvCountdown = findViewById(R.id.tvCountdown)
        tvAlarmSub = findViewById(R.id.tvAlarmSub)
        btnSafe = findViewById(R.id.btnSafe)
        btnSos = findViewById(R.id.btnSos)

        btnSafe.setOnClickListener {
            FallDetectionService.cancelAlarm(this)
            finish()
        }
        btnSos.setOnClickListener {
            btnSos.isEnabled = false
            FallDetectionService.requestSos(this)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 禁止用返回键关闭，避免误触
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                stateReceiver,
                IntentFilter(FallDetectionService.ACTION_ALARM_STATE),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (!FallDetectionService.isAlarming) {
            finish()
            return
        }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onStop() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(stateReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun refresh() {
        if (!FallDetectionService.isAlarming) {
            finish()
            return
        }

        if (FallDetectionService.sosSent) {
            tvCountdown.text = FallDetectionService.sosMessage.ifEmpty { "已处理" }
            btnSos.isEnabled = false
            btnSos.text = "求助流程已结束"
            btnSafe.text = "关闭"
            tvAlarmSub.text = if (FallDetectionService.sosMessage.startsWith("已发送")) {
                "如果您仍然感到不适，请直接拨打 120"
            } else {
                "请尽快手动联系家人或拨打 120"
            }
        } else {
            val remainingMs = FallDetectionService.alarmEndAt - SystemClock.elapsedRealtime()
            val seconds = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(0)
            tvCountdown.text = "${seconds} 秒后自动发送求助短信"
            btnSafe.text = "我没事，取消报警"
            btnSos.isEnabled = true
            btnSos.text = "立即发送求助短信"
            val count = AppSettings.contacts(this).size
            tvAlarmSub.text = if (count > 0) {
                "将短信通知 $count 位紧急联系人，并附带当前位置"
            } else {
                "还没有设置紧急联系人，请先打开 App 添加"
            }
        }
    }
}
