package it.lettore.mp3;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Servizio che riproduce la musica, anche con l'app chiusa o lo schermo spento.
 * Gestisce notifica, schermata di blocco, cuffie e interruzioni (chiamate, altre app).
 */
public class MusicService extends Service {

    public static final String ACTION_TOGGLE = "it.lettore.mp3.TOGGLE";
    public static final String ACTION_NEXT = "it.lettore.mp3.NEXT";
    public static final String ACTION_PREV = "it.lettore.mp3.PREV";

    public static final int REPEAT_OFF = 0;
    public static final int REPEAT_ALL = 1;
    public static final int REPEAT_ONE = 2;

    private static final String CHANNEL_ID = "riproduzione";
    private static final int NOTIF_ID = 1;

    public interface Listener {
        void onPlayerChanged();
    }

    public class LocalBinder extends Binder {
        public MusicService getService() { return MusicService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private final List<Track> playlist = new ArrayList<>();
    private final Random random = new Random();

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioAttributes attributes;
    private Object focusRequest; // AudioFocusRequest (Android 8+)
    private Listener listener;

    private int index = -1;
    private boolean prepared = false;
    private boolean playWhenReady = false;
    private boolean resumeOnFocusGain = false;
    private boolean noisyRegistered = false;
    private boolean shuffle = false;
    private int repeat = REPEAT_OFF;

    // ---- Ciclo di vita ---------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        player = new MediaPlayer();
        player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        player.setOnPreparedListener(mp -> {
            prepared = true;
            updateMetadata();
            if (playWhenReady) startPlayback();
            else updateAll();
        });
        player.setOnCompletionListener(mp -> onTrackCompleted());
        player.setOnErrorListener((mp, what, extra) -> {
            prepared = false;
            playWhenReady = false;
            Track t = getCurrentTrack();
            Toast.makeText(this, "Impossibile riprodurre" + (t != null ? ": " + t.title : ""),
                    Toast.LENGTH_SHORT).show();
            updateAll();
            return true;
        });

        session = new MediaSession(this, "LettoreMP3");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { previous(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
            @Override public void onStop() { pause(); }
        });
        if (Build.VERSION.SDK_INT < 26) {
            //noinspection deprecation
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        }
        session.setActive(true);

        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Riproduzione musica", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_TOGGLE: toggle(); break;
                case ACTION_NEXT: next(); break;
                case ACTION_PREV: previous(); break;
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // App chiusa dalle recenti: se non sta suonando, chiudi tutto
        if (!isPlaying()) stopSelf();
    }

    @Override
    public void onDestroy() {
        unregisterNoisy();
        abandonFocus();
        player.release();
        session.release();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.cancel(NOTIF_ID);
        super.onDestroy();
    }

    // ---- API per l'interfaccia ---------------------------------------------------

    public void setListener(Listener l) { listener = l; }

    public void setPlaylist(List<Track> tracks, int startIndex) {
        playlist.clear();
        playlist.addAll(tracks);
        playIndex(startIndex);
    }

    public Track getCurrentTrack() {
        return (index >= 0 && index < playlist.size()) ? playlist.get(index) : null;
    }

    public boolean isPlaying() {
        if (prepared) return player.isPlaying();
        return playWhenReady && index >= 0; // in caricamento
    }

    public int getPosition() {
        return prepared ? player.getCurrentPosition() : 0;
    }

    public int getDuration() {
        if (prepared) return player.getDuration();
        Track t = getCurrentTrack();
        return t != null ? (int) t.durationMs : 0;
    }

    public boolean isShuffle() { return shuffle; }

    public void setShuffle(boolean s) {
        shuffle = s;
        notifyListener();
    }

    public int getRepeat() { return repeat; }

    public void cycleRepeat() {
        repeat = (repeat + 1) % 3;
        notifyListener();
    }

    public void toggle() {
        if (isPlaying()) pause();
        else play();
    }

    public void play() {
        if (index < 0) {
            if (!playlist.isEmpty()) playIndex(0);
            return;
        }
        if (!prepared) {
            playIndex(index); // ricarica il brano (es. dopo un errore)
            return;
        }
        startPlayback();
    }

    public void pause() {
        playWhenReady = false;
        if (prepared && player.isPlaying()) player.pause();
        unregisterNoisy();
        updateAll();
    }

    public void next() {
        if (playlist.isEmpty()) return;
        playIndex(nextIndex());
    }

    public void previous() {
        if (playlist.isEmpty()) return;
        if (prepared && player.getCurrentPosition() > 3000) {
            seekTo(0); // primo tocco: torna all'inizio del brano
            return;
        }
        int p = index - 1;
        if (p < 0) p = playlist.size() - 1;
        playIndex(p);
    }

    public void seekTo(int ms) {
        if (prepared) player.seekTo(ms);
        updatePlaybackState();
    }

    // ---- Logica di riproduzione ---------------------------------------------------

    private int nextIndex() {
        int size = playlist.size();
        if (shuffle && size > 1) {
            int n;
            do { n = random.nextInt(size); } while (n == index);
            return n;
        }
        return (index + 1) % size;
    }

    private void playIndex(int i) {
        if (i < 0 || i >= playlist.size()) return;
        index = i;
        prepared = false;
        playWhenReady = true;
        try {
            player.reset();
            player.setAudioAttributes(attributes);
            player.setDataSource(this, playlist.get(i).uri);
            player.prepareAsync();
        } catch (Exception e) {
            playWhenReady = false;
            Toast.makeText(this, "File non leggibile", Toast.LENGTH_SHORT).show();
        }
        updateMetadata();
        updateAll();
    }

    private void startPlayback() {
        playWhenReady = true;
        if (!prepared) return;
        if (!requestFocus()) return;
        player.setVolume(1f, 1f);
        player.start();
        registerNoisy();
        updateAll();
    }

    private void onTrackCompleted() {
        if (repeat == REPEAT_ONE) {
            player.seekTo(0);
            player.start();
            return;
        }
        boolean lastTrack = index >= playlist.size() - 1;
        if (!shuffle && lastTrack && repeat == REPEAT_OFF) {
            // Fine della lista: si ferma all'inizio dell'ultimo brano
            playWhenReady = false;
            player.seekTo(0);
            unregisterNoisy();
            updateAll();
            return;
        }
        next();
    }

    // ---- Audio focus (chiamate, altre app) ------------------------------------------

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS:
                resumeOnFocusGain = false;
                pause();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                resumeOnFocusGain = isPlaying();
                pause();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (prepared) player.setVolume(0.3f, 0.3f);
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                if (prepared) player.setVolume(1f, 1f);
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false;
                    startPlayback();
                }
                break;
        }
    };

    @SuppressWarnings("deprecation")
    private boolean requestFocus() {
        int result;
        if (Build.VERSION.SDK_INT >= 26) {
            result = requestFocusModern();
        } else {
            result = audioManager.requestAudioFocus(focusListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    @TargetApi(26)
    private int requestFocusModern() {
        if (focusRequest == null) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
        }
        return audioManager.requestAudioFocus((AudioFocusRequest) focusRequest);
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            abandonFocusModern();
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
    }

    @TargetApi(26)
    private void abandonFocusModern() {
        if (focusRequest != null) audioManager.abandonAudioFocusRequest((AudioFocusRequest) focusRequest);
    }

    // ---- Cuffie scollegate: metti in pausa -------------------------------------------

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pause();
        }
    };

    private void registerNoisy() {
        if (noisyRegistered) return;
        IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisyReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(noisyReceiver, f);
        noisyRegistered = true;
    }

    private void unregisterNoisy() {
        if (!noisyRegistered) return;
        unregisterReceiver(noisyReceiver);
        noisyRegistered = false;
    }

    // ---- Sessione, notifica e interfaccia ---------------------------------------------

    private void updateAll() {
        updatePlaybackState();
        updateNotification();
        notifyListener();
    }

    private void notifyListener() {
        if (listener != null) listener.onPlayerChanged();
    }

    private void updateMetadata() {
        Track t = getCurrentTrack();
        if (t == null) return;
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, getDuration())
                .build());
    }

    private void updatePlaybackState() {
        int state = isPlaying() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP)
                .setState(state, getPosition(), isPlaying() ? 1f : 0f)
                .build());
    }

    private PendingIntent servicePending(String action, int code) {
        Intent i = new Intent(this, MusicService.class).setAction(action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @SuppressWarnings("deprecation")
    private void updateNotification() {
        Track t = getCurrentTrack();
        if (t == null) return;
        boolean playing = isPlaying();

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);

        Notification n = b.setSmallIcon(R.drawable.ic_note)
                .setContentTitle(t.title)
                .setContentText(t.artist)
                .setContentIntent(open)
                .setOngoing(playing)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_prev), "Precedente",
                        servicePending(ACTION_PREV, 1)).build())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, playing ? R.drawable.ic_pause : R.drawable.ic_play),
                        playing ? "Pausa" : "Riproduci",
                        servicePending(ACTION_TOGGLE, 2)).build())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_next), "Successivo",
                        servicePending(ACTION_NEXT, 3)).build())
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (playing) {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIF_ID, n);
                }
            } catch (Exception e) {
                nm.notify(NOTIF_ID, n);
            }
        } else {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_DETACH);
            else stopForeground(false);
            nm.notify(NOTIF_ID, n);
        }
    }
}
