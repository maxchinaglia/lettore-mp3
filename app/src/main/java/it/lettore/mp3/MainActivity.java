package it.lettore.mp3;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements MusicService.Listener {

    private static final int REQ_PERMISSIONS = 1;
    private static final int HIGHLIGHT = Color.parseColor("#FF9800");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Track> allTracks = new ArrayList<>();
    private final List<Track> shownTracks = new ArrayList<>();
    private TrackAdapter adapter;

    private MusicService service;
    private Uri pendingViewUri;
    private boolean userSeeking = false;

    private TextView emptyText, nowTitle, nowArtist, posText, durText;
    private SeekBar seekBar;
    private ImageButton playBtn, shuffleBtn, repeatBtn;
    private EditText searchBox;

    // ---- Avvio ----------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        searchBox = findViewById(R.id.search);
        emptyText = findViewById(R.id.emptyText);
        ListView list = findViewById(R.id.list);
        nowTitle = findViewById(R.id.nowTitle);
        nowArtist = findViewById(R.id.nowArtist);
        posText = findViewById(R.id.posText);
        durText = findViewById(R.id.durText);
        seekBar = findViewById(R.id.seek);
        playBtn = findViewById(R.id.playBtn);
        shuffleBtn = findViewById(R.id.shuffleBtn);
        repeatBtn = findViewById(R.id.repeatBtn);

        adapter = new TrackAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (service != null) service.setPlaylist(shownTracks, position);
        });

        searchBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { applyFilter(); }
        });

        playBtn.setOnClickListener(v -> { if (service != null) service.toggle(); });
        findViewById(R.id.nextBtn).setOnClickListener(v -> { if (service != null) service.next(); });
        findViewById(R.id.prevBtn).setOnClickListener(v -> { if (service != null) service.previous(); });
        shuffleBtn.setOnClickListener(v -> { if (service != null) service.setShuffle(!service.isShuffle()); });
        repeatBtn.setOnClickListener(v -> { if (service != null) service.cycleRepeat(); });

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) posText.setText(Track.formatTime(p));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { userSeeking = true; }
            @Override public void onStopTrackingTouch(SeekBar s) {
                userSeeking = false;
                if (service != null) service.seekTo(s.getProgress());
            }
        });

        handleViewIntent(getIntent());

        Intent si = new Intent(this, MusicService.class);
        startService(si);
        bindService(si, connection, Context.BIND_AUTO_CREATE);

        if (hasAudioPermission()) loadTracks();
        requestMissingPermissions();
        updateUi();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleViewIntent(intent);
        playPendingUri();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(ticker);
        if (service != null) service.setListener(null);
        unbindService(connection);
        super.onDestroy();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((MusicService.LocalBinder) binder).getService();
            service.setListener(MainActivity.this);
            playPendingUri();
            updateUi();
            handler.post(ticker);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    // ---- Permessi --------------------------------------------------------------------

    private String audioPermission() {
        return Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMissingPermissions() {
        List<String> needed = new ArrayList<>();
        if (!hasAudioPermission()) needed.add(audioPermission());
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (hasAudioPermission()) {
            loadTracks();
        } else {
            emptyText.setText("Per mostrare i tuoi brani serve il permesso \"Musica e audio\".\n"
                    + "Puoi concederlo da Impostazioni › App › Lettore MP3 › Autorizzazioni.");
            emptyText.setVisibility(View.VISIBLE);
        }
    }

    // ---- Caricamento brani -----------------------------------------------------------

    private void loadTracks() {
        emptyText.setText("Caricamento…");
        emptyText.setVisibility(View.VISIBLE);
        new Thread(() -> {
            List<Track> found = queryTracks();
            runOnUiThread(() -> {
                allTracks.clear();
                allTracks.addAll(found);
                applyFilter();
            });
        }).start();
    }

    private List<Track> queryTracks() {
        List<Track> result = new ArrayList<>();
        Uri collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        String[] projection = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.DURATION
        };
        String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0";
        String sort = MediaStore.Audio.Media.TITLE + " COLLATE NOCASE ASC";
        try (Cursor c = getContentResolver().query(collection, projection, selection, null, sort)) {
            if (c == null) return result;
            int idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
            int titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE);
            int artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST);
            int durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION);
            while (c.moveToNext()) {
                long id = c.getLong(idCol);
                String title = c.getString(titleCol);
                String artist = c.getString(artistCol);
                if (artist == null || "<unknown>".equals(artist)) artist = "Artista sconosciuto";
                result.add(new Track(title != null ? title : "Senza titolo", artist,
                        c.getLong(durCol), ContentUris.withAppendedId(collection, id)));
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    private void applyFilter() {
        String q = searchBox.getText().toString().trim().toLowerCase(Locale.getDefault());
        shownTracks.clear();
        for (Track t : allTracks) {
            if (q.isEmpty()
                    || t.title.toLowerCase(Locale.getDefault()).contains(q)
                    || t.artist.toLowerCase(Locale.getDefault()).contains(q)) {
                shownTracks.add(t);
            }
        }
        adapter.notifyDataSetChanged();
        if (allTracks.isEmpty()) {
            emptyText.setText("Nessun brano trovato sul telefono.");
            emptyText.setVisibility(View.VISIBLE);
        } else if (shownTracks.isEmpty()) {
            emptyText.setText("Nessun risultato.");
            emptyText.setVisibility(View.VISIBLE);
        } else {
            emptyText.setVisibility(View.GONE);
        }
    }

    // ---- Apertura di un file da un'altra app -----------------------------------------------

    private void handleViewIntent(Intent intent) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            pendingViewUri = intent.getData();
        }
    }

    private void playPendingUri() {
        if (service == null || pendingViewUri == null) return;
        Uri uri = pendingViewUri;
        pendingViewUri = null;
        String name = displayName(uri);
        service.setPlaylist(Collections.singletonList(new Track(name, "File aperto", 0, uri)), 0);
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) return n.replaceAll("\\.[^.]+$", "");
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "Brano";
    }

    // ---- Aggiornamento interfaccia --------------------------------------------------------

    @Override
    public void onPlayerChanged() {
        updateUi();
    }

    private void updateUi() {
        Track t = service != null ? service.getCurrentTrack() : null;
        if (t == null) {
            nowTitle.setText("Nessun brano");
            nowArtist.setText("Tocca un brano per iniziare");
            durText.setText("0:00");
            posText.setText("0:00");
            seekBar.setMax(1);
            seekBar.setProgress(0);
        } else {
            nowTitle.setText(t.title);
            nowArtist.setText(t.artist);
            int dur = service.getDuration();
            seekBar.setMax(Math.max(dur, 1));
            durText.setText(Track.formatTime(dur));
        }
        boolean playing = service != null && service.isPlaying();
        playBtn.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);

        boolean shuffle = service != null && service.isShuffle();
        shuffleBtn.setAlpha(shuffle ? 1f : 0.35f);

        int repeat = service != null ? service.getRepeat() : MusicService.REPEAT_OFF;
        repeatBtn.setImageResource(repeat == MusicService.REPEAT_ONE ? R.drawable.ic_repeat_one : R.drawable.ic_repeat);
        repeatBtn.setAlpha(repeat == MusicService.REPEAT_OFF ? 0.35f : 1f);

        adapter.notifyDataSetChanged();
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (service != null && !userSeeking && service.getCurrentTrack() != null) {
                int pos = service.getPosition();
                int dur = service.getDuration();
                if (seekBar.getMax() != Math.max(dur, 1)) {
                    seekBar.setMax(Math.max(dur, 1));
                    durText.setText(Track.formatTime(dur));
                }
                seekBar.setProgress(pos);
                posText.setText(Track.formatTime(pos));
            }
            handler.postDelayed(this, 500);
        }
    };

    // ---- Elenco brani -------------------------------------------------------------------

    private class TrackAdapter extends BaseAdapter {
        @Override public int getCount() { return shownTracks.size(); }
        @Override public Object getItem(int position) { return shownTracks.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView != null ? convertView
                    : LayoutInflater.from(MainActivity.this).inflate(R.layout.item_track, parent, false);
            Track t = shownTracks.get(position);
            TextView title = v.findViewById(R.id.itemTitle);
            TextView sub = v.findViewById(R.id.itemSub);
            title.setText(t.title);
            sub.setText(t.artist + "  ·  " + Track.formatTime(t.durationMs));

            Track current = service != null ? service.getCurrentTrack() : null;
            boolean isCurrent = current != null && current.uri.equals(t.uri);
            title.setTextColor(isCurrent ? HIGHLIGHT : Color.WHITE);
            return v;
        }
    }
}
