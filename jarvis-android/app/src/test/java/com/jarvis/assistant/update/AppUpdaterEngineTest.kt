package com.jarvis.assistant.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdaterEngineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun handlesMissingOrEmptyFileGracefully() {
        val nonExistent = File(context.cacheDir, "non_existent.apk")
        val result = AppUpdaterEngine.validateAndPrepareUpdate(context, nonExistent)
        assertFalse(result.success)
        assertNotNull(result.message)
    }

    @Test
    fun handlesCorruptNonApkFileGracefully() {
        val corruptFile = File(context.cacheDir, "corrupt.apk")
        corruptFile.writeText("Not an APK archive")
        val result = AppUpdaterEngine.validateAndPrepareUpdate(context, corruptFile)
        assertFalse(result.success)
        assertNotNull(result.message)
        corruptFile.delete()
    }
}
