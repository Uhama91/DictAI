package com.kafkasl.phonewhisper

import android.widget.Button
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeetingActivityTest {
    @Test
    fun testMeetingActivityInitialViews() {
        val activity = Robolectric.buildActivity(MeetingActivity::class.java).setup().get()
        assertNotNull(activity)

        val timerView = activity.findViewById<TextView>(R.id.meetingTimer)
        val pauseButton = activity.findViewById<Button>(R.id.btnMeetingPause)
        val finishButton = activity.findViewById<Button>(R.id.btnMeetingFinish)

        assertNotNull(timerView)
        assertNotNull(pauseButton)
        assertNotNull(finishButton)
    }
}
