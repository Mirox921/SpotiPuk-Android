package com.project.puk.ui

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.project.puk.core.internetAvailability

@Composable
internal fun rememberInternetAvailable(): State<Boolean> {
    val context = LocalContext.current.applicationContext
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val initial = manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    return produceState(initial, context) {
        internetAvailability(context).collect { value = it }
    }
}
