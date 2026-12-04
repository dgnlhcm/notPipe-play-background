package io.github.gohoski.notpipe.api;

import java.io.IOException;

/**
 * Optional capability of a backend: it can provide an audio-only stream
 * (no video track), which saves traffic for background playback.
 */
public interface AudioStream {
    /**
     * @param id YouTube video ID
     * @param timeout network timeout in milliseconds
     * @return URL of an audio-only stream playable by MediaPlayer
     */
    String getAudioUrl(String id, int timeout) throws IOException;
}
