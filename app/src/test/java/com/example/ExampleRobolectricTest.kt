package com.example

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.example.service.FixAiAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Fix AI", appName)
    }

    @Test
    fun `accessibility service is registered in manifest`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent("android.accessibilityservice.AccessibilityService").apply {
            setPackage(context.packageName)
        }
        val resolved = context.packageManager.queryIntentServices(intent, 0)
        assertTrue(
            "Expected FixAiAccessibilityService to be registered",
            resolved.any { it.serviceInfo.name == FixAiAccessibilityService::class.java.name }
        )
    }
}
