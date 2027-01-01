package com.hopdrop.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build

object Permissions {
    private val api = Build.VERSION.SDK_INT

    val wifi: Array<String> = if (api >= 33) {
        arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    val gallery: Array<String> = when {
        api >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        api >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
    }

    /** Empty before Android 12, where the location permission already covers Bluetooth. */
    val bluetooth: Array<String> = if (api >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
    } else emptyArray()

    fun hasBluetooth(context: Context) = bluetooth.all { has(context, it) }

    private fun has(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** The first entry is the one that matters. Notifications are optional. */
    fun hasWifi(context: Context) = has(context, wifi[0])

    fun hasCamera(context: Context) = has(context, Manifest.permission.CAMERA)

    fun hasFullGallery(context: Context) = has(context, gallery[0])

    fun hasGallery(context: Context) = hasFullGallery(context) ||
        (api >= 33 && has(context, Manifest.permission.READ_MEDIA_VIDEO)) ||
        (api >= 34 && has(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))

    /** Android 12 and older only allow Wi-Fi Direct while Location is switched on. */
    fun locationSwitchNeeded(context: Context) = api < 33 &&
        !context.getSystemService(LocationManager::class.java).isLocationEnabled
}
