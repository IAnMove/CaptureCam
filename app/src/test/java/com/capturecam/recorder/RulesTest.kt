package com.capturecam.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {

    @Test
    fun rateHintOnlyFromThirdRecordingAndOnce() {
        assertFalse(Rules.shouldShowRateHint(0, alreadyShown = false))
        assertFalse(Rules.shouldShowRateHint(2, alreadyShown = false))
        assertTrue(Rules.shouldShowRateHint(3, alreadyShown = false))
        assertTrue(Rules.shouldShowRateHint(10, alreadyShown = false))
        assertFalse(Rules.shouldShowRateHint(3, alreadyShown = true))
    }

    @Test
    fun maxDurationOptions() {
        assertEquals(0L, Rules.maxDurationMs(0))
        assertEquals(60_000L, Rules.maxDurationMs(1))
        assertEquals(3_600_000L, Rules.maxDurationMs(Rules.MAX_MINUTES.size - 1))
        // Un valor guardado que ya no existe no pone límite.
        assertEquals(0L, Rules.maxDurationMs(99))
        assertEquals(0L, Rules.maxDurationMs(-1))
    }

    @Test
    fun trimStartStaysBeforeEnd() {
        assertEquals(5_000, Rules.clampTrimStart(5_000, 20_000))
        assertEquals(19_000, Rules.clampTrimStart(19_500, 20_000))
        assertEquals(0, Rules.clampTrimStart(-10, 20_000))
        assertEquals(0, Rules.clampTrimStart(300, 500))
    }

    @Test
    fun trimEndStaysAfterStartAndInsideVideo() {
        assertEquals(15_000, Rules.clampTrimEnd(5_000, 15_000, 20_000))
        assertEquals(6_000, Rules.clampTrimEnd(5_000, 5_200, 20_000))
        assertEquals(20_000, Rules.clampTrimEnd(5_000, 25_000, 20_000))
        // Con el inicio pegado al final, el fin no puede salirse del vídeo.
        assertEquals(20_000, Rules.clampTrimEnd(19_500, 19_600, 20_000))
    }

    @Test
    fun trimMustRemoveSomething() {
        assertFalse(Rules.trimChangesSomething(0, 20_000, 20_000))
        assertTrue(Rules.trimChangesSomething(1, 20_000, 20_000))
        assertTrue(Rules.trimChangesSomething(0, 19_000, 20_000))
        assertFalse(Rules.trimChangesSomething(0, 0, 0))
        assertFalse(Rules.trimChangesSomething(5_000, 5_000, 20_000))
    }

    @Test
    fun rebaseStartsAtZeroAndNeverGoesNegative() {
        assertEquals(0L, Rules.rebase(4_000_000L, 4_000_000L))
        assertEquals(1_500_000L, Rules.rebase(5_500_000L, 4_000_000L))
        assertEquals(0L, Rules.rebase(3_990_000L, 4_000_000L))
    }

    @Test
    fun percentStopsAt99() {
        assertEquals(0, Rules.percent(0, 0))
        assertEquals(50, Rules.percent(5, 10))
        assertEquals(99, Rules.percent(10, 10))
        assertEquals(0, Rules.percent(-5, 10))
    }

    @Test
    fun frameNames() {
        assertEquals("CaptureCam_20261219_101500_frame_01m05s.png",
            Rules.frameName("CaptureCam_20261219_101500.mp4", 65_400))
        assertEquals("CaptureCam_frame_1h02m03s.png", Rules.frameName("", 3_723_000))
        assertEquals("clip_frame_00m00s.png", Rules.frameName("clip.mp4", -20))
    }

    @Test
    fun trimDurationValidationMatchesWrittenSpan() {
        // Tramo normal de 10 s.
        assertTrue(Rules.trimDurationValid(outMs = 10_050, spanMs = 10_000))
        // Vídeo sin audio con pantalla quieta al final: se pidió hasta 15 s pero la última muestra estaba en 9 s.
        assertTrue(Rules.trimDurationValid(outMs = 9_033, spanMs = 9_000))
        // Incluso si solo cayó un único fotograma clave en el tramo (spanMs = 0), un MP4 de ~33 ms es válido.
        assertTrue(Rules.trimDurationValid(outMs = 33, spanMs = 0))
        // Archivo truncado o corrupto se rechaza.
        assertFalse(Rules.trimDurationValid(outMs = 0, spanMs = 5_000))
        assertFalse(Rules.trimDurationValid(outMs = 3_000, spanMs = 10_000))
    }

    private fun bubble(x: Int, y: Int) = FacePlacement(x, y, 200, 1000, 2000, 480, 640, 0f, 5f)

    @Test
    fun faceSitsWhereTheUserSeesIt() {
        // La app ocupa toda la pantalla y el vídeo va a la mitad.
        assertEquals(Circle(100f, 300f, 50f), Rules.faceInVideo(bubble(100, 500), 1000, 2000, 500, 1000))
    }

    @Test
    fun faceStaysInsideTheAppWithBands() {
        // App apaisada en un vídeo vertical: 500x250 centrado, con bandas de 375 arriba y abajo.
        val p = FacePlacement(1800, 800, 200, 2000, 1000, 480, 640, -90f, 5f)
        assertEquals(Circle(475f, 600f, 25f), Rules.faceInVideo(p, 2000, 1000, 500, 1000))
    }

    @Test
    fun faceKeepsItsCornerInASmallerWindow() {
        // App a media pantalla: la burbuja de la esquina inferior derecha sigue en la suya.
        assertEquals(Circle(900f, 1400f, 100f), Rules.faceInVideo(bubble(800, 1800), 1000, 1000, 1000, 2000))
    }

    @Test
    fun faceImageIsCroppedNotStretched() {
        assertEquals(1f to 0.75f, Rules.faceCrop(480, 640))
        assertEquals(0.75f to 1f, Rules.faceCrop(640, 480))
    }
}
