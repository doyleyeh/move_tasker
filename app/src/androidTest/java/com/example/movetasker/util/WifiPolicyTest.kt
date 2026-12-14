package com.example.movetasker.util

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WifiPolicyTest {
    @Suppress("DEPRECATION")
    @Test
    fun backgroundPolicyUsesActiveWifiTransport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val expected = InstrumentationRegistry.getArguments().getString("expectedWifi")?.toBooleanStrict()
            ?: (cm.activeNetworkInfo?.type == ConnectivityManager.TYPE_WIFI)
        InstrumentationRegistry.getArguments().getString("expectedMetered")?.let {
            assertEquals(it.toBooleanStrict(), cm.isActiveNetworkMetered)
        }
        assertEquals(expected, NetworkPolicy.isWifiConnected(context))
    }
}
