package com.xiaojin.fallguard

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

/** 获取一次当前位置：优先用较新的缓存位置，否则请求一次定位，超时则返回缓存位置或 null。 */
object LocationHelper {

    @SuppressLint("MissingPermission")
    fun getLocation(context: Context, timeoutMs: Long, callback: (Location?) -> Unit) {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            callback(null)
            return
        }

        val lm = context.getSystemService(LocationManager::class.java)
        if (lm == null) {
            callback(null)
            return
        }

        var best: Location? = null
        try {
            for (provider in lm.getProviders(true)) {
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
        } catch (e: Exception) {
            // 忽略，继续尝试实时定位
        }

        if (best != null && System.currentTimeMillis() - best.time < 60_000L) {
            callback(best)
            return
        }

        val provider = when {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        }
        if (provider == null) {
            callback(best)
            return
        }

        val mainHandler = Handler(Looper.getMainLooper())
        var finished = false

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (finished) return
                finished = true
                lm.removeUpdates(this)
                mainHandler.removeCallbacksAndMessages(null)
                callback(location)
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

            override fun onProviderEnabled(provider: String) {}

            override fun onProviderDisabled(provider: String) {}
        }

        try {
            lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
        } catch (e: Exception) {
            callback(best)
            return
        }

        mainHandler.postDelayed({
            if (!finished) {
                finished = true
                try {
                    lm.removeUpdates(listener)
                } catch (_: Exception) {
                }
                callback(best)
            }
        }, timeoutMs)
    }
}
