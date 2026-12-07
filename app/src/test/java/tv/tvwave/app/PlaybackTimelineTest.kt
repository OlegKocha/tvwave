package tv.tvwave.app

import org.junit.Assert.*
import org.junit.Test

class PlaybackTimelineTest {
    private val minute = 60_000L
    private val programme = Programme("one", 10*minute, 70*minute, "Film")

    @Test fun livePauseAndRewindUseTheWholeProgramme() {
        val live = playbackTimeline(programme, 25*minute, 40*minute, 40*minute)
        assertEquals(60*minute, live.duration)
        assertEquals(30*minute, live.position)
        assertEquals(RecordingTrack(.25f, .5f), live.recording)
        val paused = playbackTimeline(programme, 25*minute, 43*minute, 40*minute)
        assertEquals(live.position, paused.position)
        assertEquals(30*minute, paused.duration-paused.position)
        assertEquals(RecordingTrack(.25f,.55f), paused.recording)
        val rewound = playbackTimeline(programme, 25*minute, 43*minute, 39*minute)
        assertEquals(29*minute, rewound.position)
        assertEquals(paused.recording, rewound.recording)
    }
    @Test fun recordingClipsAtBothProgrammeBoundaries() {
        assertEquals(RecordingTrack(0f,1f), playbackTimeline(programme,0L,90*minute,25*minute).recording)
        assertNull(playbackTimeline(programme,0L,9*minute,30*minute).recording)
    }
    @Test fun missingGuideFallsBackOnlyToSeekableMedia() {
        assertEquals(PlaybackTimeline(2*minute,minute,RecordingTrack(0f,1f)),playbackTimeline(null,20*minute,22*minute,21*minute))
        assertEquals(PlaybackTimeline(0,0,null),playbackTimeline(null,null,null,21*minute))
        assertEquals(PlaybackTimeline(60*minute,11*minute,null),playbackTimeline(programme,null,null,21*minute))
    }
}
