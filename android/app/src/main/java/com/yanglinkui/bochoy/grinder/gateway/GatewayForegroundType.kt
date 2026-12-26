package com.yanglinkui.bochoy.grinder.gateway

import android.content.pm.ServiceInfo
import android.os.Build

internal object GatewayForegroundType {
    fun forSdk(sdk: Int): Int = if (sdk >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    } else {
        0
    }
}
