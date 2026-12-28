package com.sofatv.app

import android.app.Application
import android.content.pm.ActivityInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class SofaApp : Application() {
    override fun onCreate() { super.onCreate(); Core.init(this) }
}

class MainActivity : ComponentActivity() {
    private var remote: Remote? = null
    private val net = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) = runOnUiThread { updateUrl() }
        override fun onLost(n: Network) = runOnUiThread { updateUrl() }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Core.phone) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        } else {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            remote = Remote.start(applicationContext, ::remoteKey) // en el móvil no hay nada que manejar a distancia
        }
        updateUrl()
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(net)
        setContent { Root() }
    }

    override fun onStart() { super.onStart(); Core.visible = true; Core.checkUpdate(applicationContext) }
    override fun onStop() { Core.visible = false; super.onStop() }

    override fun onDestroy() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(net)
        remote?.stop()
        super.onDestroy()
    }

    fun updateUrl() {
        val ip = Remote.ip()
        Core.remoteUrl = remote?.let { r -> ip?.let { "http://$it:${r.listeningPort}/#${Core.token}" } }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean =
        Core.playerKeys?.invoke(e) == true || super.dispatchKeyEvent(e)

    private fun remoteKey(k: String) {
        val code = when (k) {
            "up" -> KeyEvent.KEYCODE_DPAD_UP; "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT; "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "ok" -> KeyEvent.KEYCODE_DPAD_CENTER; "menu" -> KeyEvent.KEYCODE_MENU
            "back" -> { onBackPressedDispatcher.onBackPressed(); return }
            "home" -> { if (Core.api != null) Core.tab(Tab.HOME); return }
            else -> return
        }
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}
