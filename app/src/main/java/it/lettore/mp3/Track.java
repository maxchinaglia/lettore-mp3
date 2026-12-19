package it.lettore.mp3;

import android.net.Uri;

import java.util.Locale;

/** Un brano audio. */
public class Track {
    public final String title;
    public final String artist;
    public final long durationMs;
    public final Uri uri;

    public Track(String title, String artist, long durationMs, Uri uri) {
        this.title = title;
        this.artist = artist;
        this.durationMs = durationMs;
        this.uri = uri;
    }

    public static String formatTime(long ms) {
        long s = Math.max(0, ms) / 1000;
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }
}
