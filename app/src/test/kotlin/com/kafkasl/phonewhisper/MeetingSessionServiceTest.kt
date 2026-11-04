package com.kafkasl.phonewhisper

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingSessionServiceTest {
    @Test
    fun testServiceLifecycleAndStateFlow() {
        val controller = Robolectric.buildService(MeetingSessionService::class.java)
        val service = controller.create().get()

        val binder = service.onBind(null) as MeetingSessionService.MeetingBinder
        assertNotNull(binder)
        assertEquals(MeetingStatus.IDLE, binder.service.uiState.value.status)

        // Démarrer la session
        binder.service.startMeeting("Test Séance")
        assertEquals(MeetingStatus.RECORDING, binder.service.uiState.value.status)

        // Mettre en pause
        binder.service.pauseMeeting()
        assertEquals(MeetingStatus.PAUSED, binder.service.uiState.value.status)

        // Reprendre
        binder.service.resumeMeeting()
        assertEquals(MeetingStatus.RECORDING, binder.service.uiState.value.status)

        controller.destroy()
    }
}
