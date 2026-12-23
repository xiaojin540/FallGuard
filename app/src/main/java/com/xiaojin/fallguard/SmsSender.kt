package com.xiaojin.fallguard

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat

/** 用系统短信通道给多个联系人发送求助短信（走默认 SIM 卡）。 */
object SmsSender {
    private const val TAG = "SmsSender"

    fun sendToAll(context: Context, phones: List<String>, text: String): Boolean {
        if (phones.isEmpty()) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            val smsManager: SmsManager? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            if (smsManager == null) return false

            val parts = smsManager.divideMessage(text)
            var sentAny = false
            for (phone in phones) {
                try {
                    smsManager.sendMultipartTextMessage(phone, null, parts, null, null)
                    sentAny = true
                } catch (e: Exception) {
                    Log.w(TAG, "发送给 $phone 失败", e)
                }
            }
            sentAny
        } catch (e: Exception) {
            Log.w(TAG, "短信发送失败", e)
            false
        }
    }
}
