package com.jarvis.assistant.ui.face

import org.junit.Assert.assertTrue
import org.junit.Test

class HumanFacePointCloudTest {

    @Test
    fun generatesDenseHumanFacePointCloudWithAllRegions() {
        val particles = HumanFacePointCloud.generate()
        assertTrue("Expected at least 1200 particles, got ${particles.size}", particles.size >= 1200)

        val regions = particles.map { it.region }.toSet()
        FacialRegion.entries.forEach { expectedRegion ->
            assertTrue("Missing facial region $expectedRegion", expectedRegion in regions)
        }

        particles.forEach { p ->
            assertTrue("x out of bounds: ${p.x}", p.x in -1.2f..1.2f)
            assertTrue("y out of bounds: ${p.y}", p.y in -1.2f..1.3f)
            assertTrue("z out of bounds: ${p.z}", p.z in -1.0f..1.2f)
        }
    }
}
