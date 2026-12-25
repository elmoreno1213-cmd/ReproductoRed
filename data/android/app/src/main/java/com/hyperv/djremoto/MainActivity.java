package com.hyperv.djremoto;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.InputFilter;
import android.util.Log;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Insets;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends Activity {
    private static final String TAG = "DJRemoto";
    private static final int PICK_AUDIO = 1;
    private static final int REQUEST_NOTIFICATIONS = 2;
    private static final int REQUEST_PHONE_AUDIO = 3;
    private static final int REQUEST_RECORD_AUDIO = 4;
    private static final int SERVER_PORT = 8766;
    private static final int DISCOVERY_TIMEOUT_MS = 500;

    private int backgroundColor;
    private int panelColor;
    private int accentColor;
    private int accentTextColor;
    private int primaryTextColor;
    private int secondaryTextColor;
    private int hintTextColor;
    private int secondaryButtonColor;
    private int actionButtonColor;
    private int selectedTrackColor;
    private int errorColor;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final ExecutorService searches = Executors.newSingleThreadExecutor();
    private final AtomicBoolean polling = new AtomicBoolean();
    private volatile String verifiedUrl;
    private String pendingMediaUrl;
    private int connectionGeneration;
    private long errorVisibleUntil;
    private boolean pairingDialogShown;
    private final ExecutorService uploads = Executors.newSingleThreadExecutor();
    private final ExecutorService discovery = Executors.newFixedThreadPool(32);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayList<Integer> outputIds = new ArrayList<>();
    private final ArrayList<Future<?>> discoveryTasks = new ArrayList<>();
    private EditText addressInput;
    private Button discoverButton;
    private Spinner outputSpinner;
    private TextView currentTrack;
    private TextView timeText;
    private TextView playbackSourceLabel;
    private TextView pcVolumeLabel;
    private TextView status;
    private SeekBar progress;
    private SeekBar pcVolumeSlider;
    private LinearLayout trackList;
    private LinearLayout computerBrowser;
    private LinearLayout computerFileList;
    private LinearLayout playerPage;
    private LinearLayout queuePage;
    private Button pcQueueTrack;
    private Button clearQueueButton;
    private TextView pcQueueStatus;
    private EditText computerPathInput;
    private EditText computerSearchInput;
    private Button computerBrowserToggle;
    private Button computerParentButton;
    private Button playerNavButton;
    private Button queueNavButton;
    private Button playerPrevious;
    private Button playerToggle;
    private Button playerNext;
    private Button sourceSwitchButton;
    private Button phoneAudioButton;
    private TextView computerFilesStatus;
    private String computerParentPath;
    private String baseUrl;
    private String trackSignature = "";
    private JSONObject lastState;
    private String playbackSourceOverride = MediaControlService.SOURCE_AUTO;
    private int selectedOutputId = -1;
    private boolean updatingOutputs;
    private boolean draggingProgress;
    private boolean draggingPcVolume;
    private boolean isDiscovering;
    private boolean notificationPermissionRequested;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            String target = baseUrl;
            if (target != null && polling.compareAndSet(false, true))
                network.execute(() -> {
                    try {
                        perform(target, "/api/state", null, "GET", MainActivity.this::showState);
                    } finally {
                        polling.set(false);
                    }
                });
            handler.postDelayed(this, 1200);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ServerClient.initialize(this);
        loadPalette();
        getWindow().setStatusBarColor(backgroundColor);
        getWindow().setNavigationBarColor(backgroundColor);
        int systemUiVisibility = 0;
        if (!getResources().getBoolean(R.bool.is_dark_theme)) {
            systemUiVisibility |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                systemUiVisibility |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        getWindow().getDecorView().setSystemUiVisibility(systemUiVisibility);
        playbackSourceOverride = getSharedPreferences(
                MediaControlService.PREFERENCES, MODE_PRIVATE)
                .getString(MediaControlService.PLAYBACK_SOURCE, MediaControlService.SOURCE_AUTO);
        setContentView(createContent());
        getWindow().getDecorView().requestApplyInsets();

        String savedAddress = getPreferences(MODE_PRIVATE).getString("server", "");
        if (!savedAddress.isEmpty()) {
            addressInput.setText(savedAddress);
            connect();
        } else {
            discoverServer();
        }
        handleSharedIntent(getIntent());
        handler.post(poll);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleSharedIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(poll);
        handler.post(poll);
        // The service stops after losing the PC, so bring it back when the app is reopened.
        if (baseUrl != null && baseUrl.equals(verifiedUrl))
            startMediaControlService(baseUrl);
        updatePhoneAudioButton();
    }

    private void handleSharedIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction()))
            return;
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        String url = findWebUrl(text);
        if (url == null) {
            setStatus("El contenido compartido no contiene un enlace compatible.", true);
            return;
        }
        sendMediaUrl(url);
    }

    private void showMediaUrlDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setTextColor(primaryTextColor);
        input.setHint("https://music.youtube.com/…");
        new AlertDialog.Builder(this)
                .setTitle("Reproducir en el PC")
                .setMessage("Pega un enlace de YouTube Music, YouTube, Spotify o SoundCloud. "
                        + "También puedes usar Compartir > DJ Remoto directamente desde la app.")
                .setView(input)
                .setPositiveButton("Abrir en el PC", (dialog, which) ->
                        sendMediaUrl(findWebUrl(input.getText().toString())))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void sendMediaUrl(String url) {
        if (url == null) {
            setStatus("Introduce un enlace web compatible.", true);
            return;
        }
        if (baseUrl == null || !baseUrl.equals(verifiedUrl)) {
            pendingMediaUrl = url;
            setStatus("Conectando para abrir el enlace en el PC…", false);
            if (baseUrl == null)
                discoverServer();
            return;
        }
        setPlaybackSource(MediaControlService.SOURCE_PC);
        setStatus("Abriendo el enlace en el navegador del PC…", false);
        post("/api/media/open", json("url", url));
    }

    private String findWebUrl(String text) {
        if (text == null)
            return null;
        Matcher matcher = Pattern.compile("https?://[^\\s<>]+", Pattern.CASE_INSENSITIVE)
                .matcher(text);
        if (!matcher.find())
            return null;
        return matcher.group().replaceAll("[),.;!?]+$", "");
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (baseUrl != null &&
                (keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                        keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            adjustPcVolume(keyCode == KeyEvent.KEYCODE_VOLUME_UP ? 5 : -5);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private View createContent() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(backgroundColor);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets safe = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = safe.left;
                top = safe.top;
                right = safe.right;
                bottom = safe.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            view.setPadding(left, top, right, bottom);
            return insets;
        });

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(backgroundColor);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(24), dp(20), dp(24));
        scroll.addView(page);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        TextView eyebrow = text("CONSOLA REMOTA", 13, accentColor);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams logoParams = new LinearLayout.LayoutParams(dp(72), dp(72));
        logoParams.topMargin = dp(4);
        logoParams.bottomMargin = dp(10);
        page.addView(logo, logoParams);
        eyebrow.setLetterSpacing(0.14f);
        page.addView(eyebrow, fullWidth(0));
        TextView title = text("DJ Remoto", 28, primaryTextColor);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        page.addView(title, fullWidth(dp(4)));
        TextView description = text("La música suena en el PC. El móvil es tu mesa de mezclas.", 14,
                secondaryTextColor);
        page.addView(description, fullWidth(dp(4)));

        addressInput = new EditText(this);
        addressInput.setSingleLine(true);
        addressInput.setTextColor(primaryTextColor);
        addressInput.setHintTextColor(hintTextColor);
        addressInput.setHint("https://192.168.1.10:8766");
        addressInput.setTextSize(15);
        addressInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addressInput.setImeOptions(EditorInfo.IME_ACTION_GO);
        addressInput.setPadding(dp(14), 0, dp(14), 0);
        addressInput.setBackground(roundBackground(panelColor, dp(14)));
        page.addView(addressInput, fixedHeight(dp(52), dp(18)));
        Button connect = button("Conectar al PC", secondaryButtonColor);
        page.addView(connect, fixedHeight(dp(50), dp(8)));
        connect.setOnClickListener(view -> connect());
        discoverButton = button(getString(R.string.discover_server), actionButtonColor);
        page.addView(discoverButton, fixedHeight(dp(50), dp(8)));
        discoverButton.setOnClickListener(view -> discoverServer());
        addressInput.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO) {
                connect();
                return true;
            }
            return false;
        });

        status = text("Escribe la dirección que muestra el servidor del PC.", 13,
                secondaryTextColor);
        page.addView(status, fullWidth(dp(10)));

        playerPage = new LinearLayout(this);
        playerPage.setOrientation(LinearLayout.VERTICAL);
        page.addView(playerPage, fullWidth(0));
        queuePage = new LinearLayout(this);
        queuePage.setOrientation(LinearLayout.VERTICAL);
        queuePage.setVisibility(View.GONE);
        page.addView(queuePage, fullWidth(dp(8)));

        computerBrowser = new LinearLayout(this);
        computerBrowser.setOrientation(LinearLayout.VERTICAL);
        computerBrowser.setPadding(dp(16), dp(14), dp(16), dp(12));
        computerBrowser.setBackground(roundBackground(panelColor, dp(18)));
        computerBrowser.setVisibility(View.GONE);

        playerPage.addView(sectionLabel("SALIDA DE AUDIO DE DJ REMOTO"), fullWidth(dp(22)));
        outputSpinner = new Spinner(this);
        outputSpinner.setBackground(roundBackground(panelColor, dp(14)));
        playerPage.addView(outputSpinner, fixedHeight(dp(52), dp(8)));
        outputSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (!updatingOutputs && baseUrl != null && position < outputIds.size()) {
                    int deviceId = outputIds.get(position);
                    if (deviceId != selectedOutputId) {
                        selectedOutputId = deviceId;
                        post("/api/output", json("deviceId", deviceId));
                    }
                }
            }

            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { }
        });

        LinearLayout nowPlaying = new LinearLayout(this);
        nowPlaying.setOrientation(LinearLayout.VERTICAL);
        nowPlaying.setPadding(dp(16), dp(14), dp(16), dp(12));
        nowPlaying.setBackground(roundBackground(panelColor, dp(18)));
        playerPage.addView(nowPlaying, fullWidth(dp(18)));
        playbackSourceLabel = sectionLabel("REPRODUCTOR");
        nowPlaying.addView(playbackSourceLabel, fullWidth(0));
        currentTrack = text("Conecta y carga una canción", 17, primaryTextColor);
        currentTrack.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        nowPlaying.addView(currentTrack, fullWidth(dp(8)));
        progress = new SeekBar(this);
        progress.setMax(1000);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(accentColor));
        progress.setThumbTintList(android.content.res.ColorStateList.valueOf(primaryTextColor));
        nowPlaying.addView(progress, fullWidth(dp(2)));
        timeText = text("0:00 / 0:00", 12, secondaryTextColor);
        timeText.setGravity(Gravity.END);
        nowPlaying.addView(timeText, fullWidth(0));
        progress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) { }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { draggingProgress = true; }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                draggingProgress = false;
                seekCurrentPlayback(seekBar.getProgress());
            }
        });

        LinearLayout controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        playerPage.addView(controls, fullWidth(dp(10)));
        playerPrevious = button("⏮", panelColor);
        playerToggle = button("▶  /  ⏸", accentColor);
        playerNext = button("⏭", panelColor);
        addButton(controls, playerPrevious, 1);
        addButton(controls, playerToggle, 1.5f);
        addButton(controls, playerNext, 1);
        playerPrevious.setOnClickListener(view -> controlCurrentPlayback("previous"));
        playerToggle.setOnClickListener(view -> controlCurrentPlayback("toggle"));
        playerNext.setOnClickListener(view -> controlCurrentPlayback("next"));

        sourceSwitchButton = button("Cambiar al audio del PC", secondaryButtonColor);
        playerPage.addView(sourceSwitchButton, fixedHeight(dp(48), dp(8)));
        sourceSwitchButton.setVisibility(View.GONE);
        sourceSwitchButton.setOnClickListener(view -> {
            boolean usePc = lastState != null && !usesPcPlayback(lastState);
            setPlaybackSource(usePc ? MediaControlService.SOURCE_PC :
                    MediaControlService.SOURCE_LOCAL);
        });

        pcVolumeLabel = sectionLabel("VOLUMEN GENERAL DE WINDOWS");
        playerPage.addView(pcVolumeLabel, fullWidth(dp(12)));
        pcVolumeSlider = new SeekBar(this);
        pcVolumeSlider.setMax(100);
        pcVolumeSlider.setProgressTintList(android.content.res.ColorStateList.valueOf(accentColor));
        pcVolumeSlider.setThumbTintList(android.content.res.ColorStateList.valueOf(primaryTextColor));
        playerPage.addView(pcVolumeSlider, fullWidth(dp(2)));
        pcVolumeSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) {
                pcVolumeLabel.setText("VOLUMEN GENERAL DE WINDOWS · " + value + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { draggingPcVolume = true; }
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                draggingPcVolume = false;
                if (baseUrl != null)
                    post("/api/system/volume", json("volumePercent", seekBar.getProgress()));
            }
        });

        computerBrowserToggle = button("Buscar archivos del PC", actionButtonColor);
        playerPage.addView(computerBrowserToggle, fixedHeight(dp(50), dp(14)));
        computerBrowserToggle.setOnClickListener(view ->
                showComputerBrowser(computerBrowser.getVisibility() != View.VISIBLE));
        Button sendMediaLink = button("Reproducir un enlace del móvil en el PC", actionButtonColor);
        playerPage.addView(sendMediaLink, fixedHeight(dp(50), dp(8)));
        sendMediaLink.setOnClickListener(view -> showMediaUrlDialog());
        phoneAudioButton = button("Enviar audio interno del móvil al PC", actionButtonColor);
        playerPage.addView(phoneAudioButton, fixedHeight(dp(50), dp(8)));
        if (Build.VERSION.SDK_INT >= 29) {
            phoneAudioButton.setOnClickListener(view -> togglePhoneAudioStream());
        } else {
            phoneAudioButton.setEnabled(false);
            phoneAudioButton.setText("Audio del móvil: requiere Android 10 o superior");
        }
        updatePhoneAudioButton();
        playerPage.addView(computerBrowser, fullWidth(dp(8)));
        computerBrowser.addView(sectionLabel("ARCHIVOS Y CARPETAS DEL PC"), fullWidth(0));
        TextView computerHelp = text(
                "Explora las unidades del ordenador o busca carpetas y archivos de audio.",
                13, secondaryTextColor);
        computerBrowser.addView(computerHelp, fullWidth(dp(6)));
        computerPathInput = new EditText(this);
        computerPathInput.setSingleLine(true);
        computerPathInput.setTextColor(primaryTextColor);
        computerPathInput.setHintTextColor(hintTextColor);
        computerPathInput.setHint("Selecciona una unidad del PC");
        computerPathInput.setTextSize(14);
        computerPathInput.setInputType(InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_VARIATION_URI);
        computerPathInput.setPadding(dp(12), 0, dp(12), 0);
        computerPathInput.setBackground(roundBackground(backgroundColor, dp(12)));
        computerBrowser.addView(computerPathInput, fixedHeight(dp(48), dp(8)));

        LinearLayout computerNavigation = new LinearLayout(this);
        computerNavigation.setGravity(Gravity.CENTER);
        computerBrowser.addView(computerNavigation, fullWidth(dp(6)));
        Button computerRoots = button("Unidades", secondaryButtonColor);
        computerParentButton = button("Atrás", secondaryButtonColor);
        Button computerOpen = button("Abrir carpeta", secondaryButtonColor);
        addButton(computerNavigation, computerRoots, 1);
        addButton(computerNavigation, computerParentButton, 1);
        addButton(computerNavigation, computerOpen, 1.25f);
        computerRoots.setOnClickListener(view -> loadComputerRoots());
        computerParentButton.setEnabled(false);
        computerParentButton.setOnClickListener(view -> {
            if (computerParentPath == null)
                loadComputerRoots();
            else
                browseComputerPath(computerParentPath);
        });
        computerOpen.setOnClickListener(view ->
                browseComputerPath(computerPathInput.getText().toString()));

        computerSearchInput = new EditText(this);
        computerSearchInput.setSingleLine(true);
        computerSearchInput.setTextColor(primaryTextColor);
        computerSearchInput.setHintTextColor(hintTextColor);
        computerSearchInput.setHint("Buscar nombre en esta carpeta y subcarpetas");
        computerSearchInput.setTextSize(14);
        computerSearchInput.setPadding(dp(12), 0, dp(12), 0);
        computerSearchInput.setBackground(roundBackground(backgroundColor, dp(12)));
        computerBrowser.addView(computerSearchInput, fixedHeight(dp(48), dp(6)));
        Button computerSearch = button("Buscar", actionButtonColor);
        computerBrowser.addView(computerSearch, fixedHeight(dp(48), dp(6)));
        computerSearch.setOnClickListener(view -> searchComputerFiles());

        computerFilesStatus = text("Selecciona una unidad para empezar.", 13,
                secondaryTextColor);
        computerBrowser.addView(computerFilesStatus, fullWidth(dp(8)));
        computerFileList = new LinearLayout(this);
        computerFileList.setOrientation(LinearLayout.VERTICAL);
        computerBrowser.addView(computerFileList, fullWidth(dp(4)));

        Button closeComputerBrowser = button("Volver al control", secondaryButtonColor);
        computerBrowser.addView(closeComputerBrowser, fixedHeight(dp(48), dp(8)));
        closeComputerBrowser.setOnClickListener(view -> showComputerBrowser(false));

        queuePage.addView(sectionLabel("COLA DE REPRODUCCIÓN"), fullWidth(dp(14)));
        queuePage.addView(sectionLabel("AUDIO ACTUAL DEL PC"), fullWidth(dp(10)));
        pcQueueTrack = button("No hay audio activo en el PC", panelColor);
        pcQueueTrack.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        pcQueueTrack.setTextSize(14);
        queuePage.addView(pcQueueTrack, fixedHeight(dp(60), dp(6)));
        pcQueueTrack.setOnClickListener(view -> {
            setPlaybackSource(MediaControlService.SOURCE_PC);
            showNavigationTab(false);
        });
        pcQueueStatus = text(
                "Windows suele compartir el elemento actual, no la lista completa de YouTube.",
                12, secondaryTextColor);
        queuePage.addView(pcQueueStatus, fullWidth(dp(4)));
        queuePage.addView(sectionLabel("COLA LOCAL"), fullWidth(dp(16)));
        Button addSongs = button("+  Añadir canciones del móvil", actionButtonColor);
        queuePage.addView(addSongs, fixedHeight(dp(54), dp(8)));
        addSongs.setOnClickListener(view -> chooseAudio());
        clearQueueButton = button("Vaciar cola y archivos subidos", secondaryButtonColor);
        queuePage.addView(clearQueueButton, fixedHeight(dp(50), dp(6)));
        clearQueueButton.setOnClickListener(view -> confirmClearQueue());
        trackList = new LinearLayout(this);
        trackList.setOrientation(LinearLayout.VERTICAL);
        queuePage.addView(trackList, fullWidth(dp(8)));

        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setGravity(Gravity.CENTER);
        bottomBar.setPadding(dp(12), dp(6), dp(12), dp(8));
        bottomBar.setBackgroundColor(panelColor);
        root.addView(bottomBar, fixedHeight(dp(76), 0));
        playerNavButton = button("Reproductor", accentColor);
        queueNavButton = button("Cola de reproducción", secondaryButtonColor);
        addButton(bottomBar, playerNavButton, 1);
        addButton(bottomBar, queueNavButton, 1);
        playerNavButton.setOnClickListener(view -> showNavigationTab(false));
        queueNavButton.setOnClickListener(view -> showNavigationTab(true));
        showNavigationTab(false);
        return root;
    }

    private double lastDuration;

    private void connect() {
        cancelDiscovery();
        baseUrl = null;
        String address = addressInput.getText().toString().trim();
        if (address.isEmpty()) {
            addressInput.setError("Introduce la dirección que muestra el servidor del PC");
            return;
        }
        if (!address.contains("://"))
            address = "https://" + address;
        if (address.regionMatches(true, 0, "http://", 0, "http://".length()))
            address = "https://" + address.substring("http://".length());
        try {
            URI parsedAddress = new URI(address);
            if (!"https".equalsIgnoreCase(parsedAddress.getScheme()) ||
                    parsedAddress.getHost() == null ||
                    (parsedAddress.getRawPath() != null &&
                            !parsedAddress.getRawPath().isEmpty() &&
                            !"/".equals(parsedAddress.getRawPath())) ||
                    parsedAddress.getRawQuery() != null ||
                    parsedAddress.getRawFragment() != null) {
                setStatus("Escribe solo la dirección del PC, por ejemplo https://192.168.1.141:8766.",
                        true);
                return;
            }
            int port = parsedAddress.getPort() < 0 ? SERVER_PORT : parsedAddress.getPort();
            if (port < 1 || port > 65535) {
                setStatus("El puerto debe estar entre 1 y 65535.", true);
                return;
            }
            address = new URI("https", null, parsedAddress.getHost(), port,
                    null, null, null).toASCIIString();
        } catch (Exception exception) {
            setStatus("Dirección no válida. Usa https://IP:8766, por ejemplo https://192.168.1.141:8766.",
                    true);
            return;
        }
        addressInput.setText(address);
        String targetAddress = address;
        int generation = connectionGeneration;
        String token = ServerClient.token(this);
        setStatus("Conectando a " + targetAddress.substring("https://".length()) + "…", false);
        network.execute(() -> {
            try {
                String fingerprint = ServerClient.probeFingerprint(targetAddress, 4000);
                if (!ServerClient.isTrusted(fingerprint)) {
                    runOnUiThread(() -> {
                        if (generation == connectionGeneration && !isDestroyed())
                            showPairingDialog(targetAddress, fingerprint);
                    });
                    return;
                }
                String nonce = ServerClient.newNonce();
                JSONObject hello = ServerClient.hello(targetAddress, nonce, 4000);
                if (!ServerClient.proves(hello, targetAddress, nonce, token)) {
                    runOnUiThread(() -> {
                        if (generation == connectionGeneration && !isDestroyed())
                            showPairingDialog(targetAddress, fingerprint);
                    });
                    return;
                }
                JSONObject state = fetchState(targetAddress, token);
                runOnUiThread(() -> {
                    if (generation == connectionGeneration && !isDestroyed())
                        activateConnection(targetAddress, state);
                });
            } catch (Exception exception) {
                Log.w(TAG, "No se pudo conectar con el PC.", exception);
                runOnUiThread(() -> {
                    if (generation != connectionGeneration || isDestroyed())
                        return;
                    setStatus("No responde " + targetAddress.substring("https://".length()) +
                            ". Buscando el servidor en la Wi-Fi…", false);
                    discoverServer();
                });
            }
        });
    }

    private JSONObject fetchState(String address, String token) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = ServerClient.open(address, "/api/state", token);
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(5000);
            return ServerClient.readJson(connection);
        } finally {
            if (connection != null)
                connection.disconnect();
        }
    }

    private void showPairingDialog(String address, String fingerprint) {
        if (pairingDialogShown)
            return;
        pairingDialogShown = true;
        String host = address.substring("https://".length());
        EditText codeInput = new EditText(this);
        codeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        codeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        codeInput.setHint("Código de 6 cifras");
        new AlertDialog.Builder(this)
                .setTitle("Emparejar con " + host)
                .setMessage("Compara esta huella SHA-256 con la página de DJ Remoto abierta en el PC. " +
                        "Si no coincide exactamente, cancela y no introduzcas el código:\n\n" +
                        fingerprint + "\n\nEscribe el código de esa página solo si coincide.")
                .setView(codeInput)
                .setPositiveButton("Coincide y emparejar", (dialog, which) -> {
                    try {
                        ServerClient.saveFingerprint(this, fingerprint);
                        pair(address, codeInput.getText().toString().trim());
                    } catch (IllegalStateException exception) {
                        setStatus(exception.getMessage(), true);
                    }
                })
                .setNegativeButton("Cancelar", null)
                .setOnDismissListener(dialog -> pairingDialogShown = false)
                .show();
        setStatus("Falta emparejar el móvil con el PC.", false);
    }

    private void pair(String address, String code) {
        int generation = connectionGeneration;
        setStatus("Emparejando…", false);
        network.execute(() -> {
            HttpURLConnection connection = null;
            try {
                connection = ServerClient.open(address, "/api/pair", "");
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(4000);
                connection.setReadTimeout(5000);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(json("code", code).toString().getBytes(StandardCharsets.UTF_8));
                }
                String token = ServerClient.readJson(connection).getString("token");
                ServerClient.verify(address, token);
                ServerClient.saveToken(this, token);
                JSONObject state = fetchState(address, token);
                runOnUiThread(() -> {
                    if (generation == connectionGeneration && !isDestroyed())
                        activateConnection(address, state);
                });
            } catch (Exception exception) {
                showRequestError(exception);
            } finally {
                if (connection != null)
                    connection.disconnect();
            }
        });
    }

    private void activateConnection(String address, JSONObject state) {
        baseUrl = address;
        verifiedUrl = address;
        addressInput.setText(address);
        getPreferences(MODE_PRIVATE).edit().putString("server", address).apply();
        errorVisibleUntil = 0;
        showState(state);
        setStatus("Conectado a " + address.substring("https://".length()), false);
        startMediaControlService(address);
        if (pendingMediaUrl != null) {
            String url = pendingMediaUrl;
            pendingMediaUrl = null;
            sendMediaUrl(url);
        }
    }

    private void startMediaControlService(String address) {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED) {
            if (!notificationPermissionRequested) {
                notificationPermissionRequested = true;
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQUEST_NOTIFICATIONS);
            }
            setStatus("Permite las notificaciones para mantener el control en segundo plano.", true);
            return;
        }

        Intent service = new Intent(this, MediaControlService.class)
                .setAction(MediaControlService.ACTION_START)
                .putExtra(MediaControlService.EXTRA_SERVER_URL, address);
        try {
            if (Build.VERSION.SDK_INT >= 26)
                startForegroundService(service);
            else
                startService(service);
        } catch (IllegalStateException exception) {
            // Android forbids starting it while the app is in the background; onResume retries.
            Log.w(TAG, "No se pudo iniciar el control en segundo plano.", exception);
        }
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NOTIFICATIONS) {
            if (grantResults.length > 0 &&
                    grantResults[0] == PackageManager.PERMISSION_GRANTED && baseUrl != null) {
                startMediaControlService(baseUrl);
            } else {
                setStatus("Activa las notificaciones de DJ Remoto para mantener el banner de control.",
                        true);
            }
        } else if (requestCode == REQUEST_RECORD_AUDIO) {
            if (grantResults.length > 0 &&
                    grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                requestPhoneAudioCapture();
            } else {
                setStatus("Se necesita el permiso de audio para transmitir al PC.", true);
            }
        }
    }

    private void discoverServer() {
        if (isDiscovering || isDestroyed())
            return;

        ArrayList<String> addresses;
        try {
            addresses = getNetworkCandidates();
        } catch (Exception exception) {
            setStatus("No se pudo detectar la Wi-Fi del móvil: " +
                    exception.getMessage(), true);
            return;
        }
        if (addresses.isEmpty()) {
            setStatus("Conecta el móvil a la misma Wi-Fi que el PC e inténtalo de nuevo.", true);
            return;
        }

        isDiscovering = true;
        discoveryTasks.clear();
        discoverButton.setText(R.string.searching_server);
        discoverButton.setEnabled(false);
        setStatus("Buscando DJ Remoto en " + addresses.size() + " direcciones de la red…", false);

        AtomicInteger remaining = new AtomicInteger(addresses.size());
        AtomicBoolean found = new AtomicBoolean();
        AtomicReference<String> unpaired = new AtomicReference<>();
        AtomicReference<String> unpairedFingerprint = new AtomicReference<>();
        int generation = connectionGeneration;
        String token = ServerClient.token(this);
        for (String ip : addresses) {
            Future<?> task = discovery.submit(() -> {
                String address = "https://" + ip + ":" + SERVER_PORT;
                try {
                    String fingerprint = ServerClient.probeFingerprint(address, DISCOVERY_TIMEOUT_MS);
                    if (!ServerClient.isTrusted(fingerprint)) {
                        if (unpaired.compareAndSet(null, address))
                            unpairedFingerprint.set(fingerprint);
                        return;
                    }
                    String nonce = ServerClient.newNonce();
                    JSONObject hello = ServerClient.hello(address, nonce, DISCOVERY_TIMEOUT_MS);
                    if (!ServerClient.proves(hello, address, nonce, token)) {
                        if (unpaired.compareAndSet(null, address))
                            unpairedFingerprint.set(fingerprint);
                        return;
                    }
                    JSONObject state = fetchState(address, token);
                    if (!found.compareAndSet(false, true))
                        return;
                    runOnUiThread(() -> {
                        if (generation != connectionGeneration || isDestroyed())
                            return;
                        cancelDiscovery();
                        activateConnection(address, state);
                    });
                } catch (Exception ignored) {
                    // Unreachable devices are expected while searching the local subnet.
                } finally {
                    if (remaining.decrementAndGet() == 0 && !found.get()) {
                        runOnUiThread(() -> {
                            if (generation != connectionGeneration || isDestroyed())
                                return;
                            cancelDiscovery();
                            baseUrl = null;
                            if (unpaired.get() != null) {
                                addressInput.setText(unpaired.get());
                                showPairingDialog(unpaired.get(), unpairedFingerprint.get());
                            } else {
                                setStatus("No encontré el PC. Inicia DJ Remoto en Windows y " +
                                        "comprueba que ambos usan la misma Wi-Fi.", true);
                            }
                        });
                    }
                }
            });
            discoveryTasks.add(task);
        }
    }

    private ArrayList<String> getNetworkCandidates() throws Exception {
        ConnectivityManager connectivity =
                (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        Network activeNetwork = connectivity.getActiveNetwork();
        if (activeNetwork == null)
            return new ArrayList<>();
        LinkProperties properties = connectivity.getLinkProperties(activeNetwork);
        if (properties == null)
            return new ArrayList<>();

        Set<String> candidates = new HashSet<>();
        Set<String> ownAddresses = new HashSet<>();
        for (LinkAddress linkAddress : properties.getLinkAddresses()) {
            if (!(linkAddress.getAddress() instanceof Inet4Address))
                continue;
            Inet4Address localAddress = (Inet4Address) linkAddress.getAddress();
            if (!localAddress.isSiteLocalAddress() || localAddress.isLoopbackAddress() ||
                    localAddress.isLinkLocalAddress())
                continue;
            ownAddresses.add(localAddress.getHostAddress());

            int prefixLength = Math.max(23, linkAddress.getPrefixLength());
            prefixLength = Math.min(prefixLength, 30);
            int mask = -1 << (32 - prefixLength);
            int local = java.nio.ByteBuffer.wrap(localAddress.getAddress()).getInt();
            long networkAddress = Integer.toUnsignedLong(local & mask);
            long broadcastAddress = networkAddress | Integer.toUnsignedLong(~mask);
            for (long host = networkAddress + 1; host < broadcastAddress; host++) {
                String candidate = Inet4Address.getByAddress(
                        java.nio.ByteBuffer.allocate(4).putInt((int) host).array()).getHostAddress();
                candidates.add(candidate);
            }
        }

        candidates.removeAll(ownAddresses);
        return new ArrayList<>(candidates);
    }

    private void cancelDiscovery() {
        connectionGeneration++;
        for (Future<?> task : discoveryTasks)
            task.cancel(true);
        discoveryTasks.clear();
        isDiscovering = false;
        if (discoverButton != null) {
            discoverButton.setEnabled(true);
            discoverButton.setText(R.string.discover_server);
        }
    }

    private void showComputerBrowser(boolean show) {
        computerBrowser.setVisibility(show ? View.VISIBLE : View.GONE);
        computerBrowserToggle.setText(show ? "Cerrar búsqueda del PC" : "Buscar archivos del PC");
        if (show) {
            String path = computerPathInput.getText().toString().trim();
            if (path.isEmpty())
                loadComputerRoots();
            else
                browseComputerPath(path);
        }
    }

    private void showNavigationTab(boolean showQueue) {
        queuePage.setVisibility(showQueue ? View.VISIBLE : View.GONE);
        playerPage.setVisibility(showQueue ? View.GONE : View.VISIBLE);
        setButtonColors(queueNavButton, showQueue ? accentColor : secondaryButtonColor);
        setButtonColors(playerNavButton, showQueue ? secondaryButtonColor : accentColor);
    }

    private boolean usesPcPlayback(JSONObject state) {
        JSONObject pcMedia = state == null ? null : state.optJSONObject("pcMedia");
        boolean available = pcMedia != null && pcMedia.optBoolean("available", false);
        if (!available)
            return false;
        if (MediaControlService.SOURCE_PC.equals(playbackSourceOverride))
            return true;
        if (MediaControlService.SOURCE_LOCAL.equals(playbackSourceOverride))
            return false;
        boolean pcPlaying = pcMedia.optBoolean("playing", false);
        return pcPlaying || !state.optBoolean("playing", false);
    }

    private void setPlaybackSource(String source) {
        playbackSourceOverride = source;
        getSharedPreferences(MediaControlService.PREFERENCES, MODE_PRIVATE)
                .edit().putString(MediaControlService.PLAYBACK_SOURCE, source).apply();
        if (lastState != null)
            showState(lastState);
    }

    private void loadComputerRoots() {
        if (baseUrl == null) {
            computerFilesStatus.setText("Conecta primero con el PC.");
            return;
        }
        computerParentPath = null;
        computerParentButton.setEnabled(false);
        computerFilesStatus.setText("Buscando unidades del PC…");
        request("/api/computer/roots", null, "GET", response -> {
            computerPathInput.setText("");
            computerFileList.removeAllViews();
            JSONArray roots = response.optJSONArray("roots");
            if (roots == null || roots.length() == 0) {
                computerFilesStatus.setText("No hay unidades locales disponibles.");
                return;
            }
            computerFilesStatus.setText("Elige una unidad para ver sus carpetas y archivos de audio.");
            for (int i = 0; i < roots.length(); i++) {
                JSONObject root = roots.optJSONObject(i);
                if (root == null)
                    continue;
                String name = root.optString("name", root.optString("path", "Unidad"));
                String path = root.optString("path", "");
                Button item = button("▣  " + name, panelColor);
                item.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                computerFileList.addView(item, fixedHeight(dp(48), dp(5)));
                item.setOnClickListener(view -> browseComputerPath(path));
            }
        });
    }

    private void browseComputerPath(String path) {
        if (baseUrl == null) {
            computerFilesStatus.setText("Conecta primero con el PC.");
            return;
        }
        if (path == null || path.trim().isEmpty()) {
            loadComputerRoots();
            return;
        }
        computerFilesStatus.setText("Abriendo carpeta…");
        String encodedPath = encodeQuery(path.trim());
        request("/api/computer/browse?path=" + encodedPath, null, "GET", response -> {
            String resolvedPath = response.optString("path", path);
            computerPathInput.setText(resolvedPath);
            Object parent = response.opt("parent");
            computerParentPath = parent == null || parent == JSONObject.NULL
                    ? null : parent.toString();
            computerParentButton.setEnabled(computerParentPath != null);
            computerFilesStatus.setText("Carpeta: " + resolvedPath);
            renderComputerEntries(response.optJSONArray("entries"));
        });
    }

    private void searchComputerFiles() {
        if (baseUrl == null) {
            computerFilesStatus.setText("Conecta primero con el PC.");
            return;
        }
        String path = computerPathInput.getText().toString().trim();
        String query = computerSearchInput.getText().toString().trim();
        if (path.isEmpty()) {
            computerFilesStatus.setText("Abre primero una unidad o carpeta del PC.");
            return;
        }
        if (query.isEmpty()) {
            computerSearchInput.setError("Escribe el nombre que quieres buscar.");
            return;
        }
        computerFilesStatus.setText("Buscando en " + path + "…");
        String encodedPath = encodeQuery(path);
        String encodedQuery = encodeQuery(query);
        request("/api/computer/search?path=" + encodedPath + "&query=" + encodedQuery,
                null, "GET", response -> {
                    String message = "Resultados para «" + query + "»";
                    if (response.optBoolean("truncated", false))
                        message += " (parciales; afina la búsqueda)";
                    int skipped = response.optInt("skippedDirectories", 0);
                    if (skipped > 0)
                        message += " · " + skipped + " carpetas sin permiso omitidas";
                    computerFilesStatus.setText(message);
                    renderComputerEntries(response.optJSONArray("results"));
                });
    }

    private void renderComputerEntries(JSONArray entries) {
        computerFileList.removeAllViews();
        if (entries == null || entries.length() == 0) {
            TextView empty = text("No hay carpetas ni archivos de audio en esta ubicación.",
                    13, secondaryTextColor);
            computerFileList.addView(empty, fullWidth(dp(6)));
            return;
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null)
                continue;
            String type = entry.optString("type", "");
            String name = entry.optString("name", "Archivo");
            String path = entry.optString("path", "");
            boolean directory = "directory".equals(type);
            Button item = button((directory ? "▣  " : "▶  ") + name, panelColor);
            item.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            item.setTextSize(14);
            computerFileList.addView(item, fixedHeight(dp(48), dp(5)));
            item.setOnClickListener(view -> {
                if (directory) {
                    browseComputerPath(path);
                } else {
                    setPlaybackSource(MediaControlService.SOURCE_LOCAL);
                    setStatus("Reproduciendo archivo del PC: " + name, false);
                    post("/api/computer/play", json("path", path));
                }
            });
        }
    }

    private void chooseAudio() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("audio/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, PICK_AUDIO);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PHONE_AUDIO) {
            if (resultCode == RESULT_OK && data != null && baseUrl != null) {
                Intent service = new Intent(this, PhoneAudioStreamService.class)
                        .setAction(PhoneAudioStreamService.ACTION_START)
                        .putExtra(PhoneAudioStreamService.EXTRA_SERVER_URL, baseUrl)
                        .putExtra(PhoneAudioStreamService.EXTRA_RESULT_CODE, resultCode)
                        .putExtra(PhoneAudioStreamService.EXTRA_PROJECTION_DATA, data);
                if (Build.VERSION.SDK_INT >= 26)
                    startForegroundService(service);
                else
                    startService(service);
                setStatus("Solicitando el audio interno del móvil…", false);
            } else {
                setStatus("No se concedió permiso para capturar el audio interno.", true);
            }
            updatePhoneAudioButton();
            return;
        }
        if (requestCode != PICK_AUDIO || resultCode != RESULT_OK || data == null)
            return;
        if (baseUrl == null) {
            setStatus("Conecta primero con el PC.", true);
            return;
        }
        ArrayList<Uri> selected = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++)
                selected.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            selected.add(data.getData());
        }
        if (selected.isEmpty())
            return;
        for (Uri uri : selected) {
            try {
                upload(uri, getDisplayName(uri));
            } catch (RuntimeException exception) {
                setStatus("No se pudo leer el archivo: " + exception.getMessage(), true);
            }
        }
    }

    private void upload(Uri uri, String name) {
        setStatus("Enviando " + name + "…", false);
        String uploadBase = baseUrl;
        uploads.execute(() -> {
            HttpURLConnection connection = null;
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null)
                    throw new IllegalStateException("No se pudo abrir el archivo seleccionado.");
                String encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8.name());
                String token = ensureVerified(uploadBase);
                connection = ServerClient.open(
                        uploadBase, "/api/tracks?name=" + encodedName, token);
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(60000);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/octet-stream");
                connection.setChunkedStreamingMode(64 * 1024);
                try (OutputStream output = connection.getOutputStream()) {
                    byte[] buffer = new byte[64 * 1024];
                    int count;
                    while ((count = input.read(buffer)) != -1)
                        output.write(buffer, 0, count);
                }
                JSONObject response = ServerClient.readJson(connection);
                runOnUiThread(() -> {
                    setStatus("Canción añadida: " + name, false);
                    showState(response);
                });
            } catch (IllegalStateException exception) {
                showRequestError(exception);
            } catch (Exception exception) {
                showNetworkError(exception);
            } finally {
                if (connection != null)
                    connection.disconnect();
            }
        });
    }

    private String getDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0)
                    return cursor.getString(index);
            }
        } catch (RuntimeException exception) {
            throw new IllegalStateException("el proveedor de archivos no responde", exception);
        }
        String name = uri.getLastPathSegment();
        return name == null ? "cancion.mp3" : name;
    }

    private String ensureVerified(String base) throws Exception {
        String token = ServerClient.token(this);
        if (!base.equals(verifiedUrl)) {
            ServerClient.verify(base, token);
            verifiedUrl = base;
        }
        return token;
    }

    private void request(String path, JSONObject body, String method, StateCallback callback) {
        String requestBase = baseUrl;
        ExecutorService executor = path.startsWith("/api/computer/search") ? searches : network;
        if (requestBase == null || executor.isShutdown())
            return;
        executor.execute(() -> perform(requestBase, path, body, method, callback));
    }

    private void perform(String requestBase, String path, JSONObject body, String method,
                         StateCallback callback) {
        HttpURLConnection connection = null;
        try {
            connection = ServerClient.open(requestBase, path, ensureVerified(requestBase));
            connection.setRequestMethod(method);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(path.startsWith("/api/computer/search") ? 60000 : 8000);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            JSONObject response = ServerClient.readJson(connection);
            runOnUiThread(() -> {
                if (!isDestroyed() && requestBase.equals(baseUrl))
                    callback.onSuccess(response);
            });
        } catch (IOException exception) {
            // The address may now belong to another device: verify it again before reusing the token.
            verifiedUrl = null;
            showNetworkError(exception);
        } catch (Exception exception) {
            showRequestError(exception);
        } finally {
            if (connection != null)
                connection.disconnect();
        }
    }

    private void post(String path, JSONObject body) {
        request(path, body, "POST", this::showState);
    }

    private JSONObject json(String key, Object value) {
        try {
            return new JSONObject().put(key, value);
        } catch (JSONException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String encodeQuery(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException exception) {
            throw new IllegalStateException("UTF-8 no está disponible en Android.", exception);
        }
    }

    private void showState(JSONObject state) {
        lastState = state;
        lastDuration = state.optDouble("durationSeconds", 0);
        int currentIndex = state.optInt("currentIndex", -1);
        JSONArray tracks = state.optJSONArray("tracks");
        String signature = tracks == null ? "" : currentIndex + tracks.toString();
        if (!signature.equals(trackSignature)) {
            trackSignature = signature;
            renderTracks(tracks, currentIndex);
        }

        renderOutputs(state.optJSONArray("devices"), state.optInt("outputId", -1));
        renderPlayer(state, tracks, currentIndex);
        renderPcQueue(state.optJSONObject("pcMedia"));
        renderSystemVolume(state.optJSONObject("systemVolume"));
        boolean playing = state.optBoolean("phoneAudioStreaming", false) ||
                (usesPcPlayback(state)
                ? state.optJSONObject("pcMedia").optBoolean("playing", false)
                : state.optBoolean("playing", false));
        if (System.currentTimeMillis() >= errorVisibleUntil)
            setStatus(state.optBoolean("phoneAudioStreaming", false)
                    ? "Reproduciendo audio interno del móvil en el PC"
                    : (playing ? "Reproduciendo en el PC" : "Conectado al PC"), false);
        updatePhoneAudioButton();
    }

    private void renderPlayer(JSONObject state, JSONArray tracks, int currentIndex) {
        boolean pcSource = usesPcPlayback(state);
        boolean phoneAudioStreaming = state.optBoolean("phoneAudioStreaming", false);
        JSONObject pcMedia = state.optJSONObject("pcMedia");
        boolean pcAvailable = pcMedia != null && pcMedia.optBoolean("available", false);
        boolean playing;
        double position;
        double duration;
        String title;
        if (phoneAudioStreaming) {
            title = "Audio interno del móvil";
            playbackSourceLabel.setText("AUDIO DEL MÓVIL · PC");
            playing = true;
            position = 0;
            duration = 0;
            progress.setEnabled(false);
        } else if (pcSource && pcAvailable) {
            String source = pcMedia.optString("source", "Audio del PC");
            String artist = pcMedia.optString("artist", "").trim();
            title = pcMedia.optString("title", "").trim();
            if (!artist.isEmpty())
                title = title.isEmpty() ? artist : title + " · " + artist;
            if (title.isEmpty())
                title = source;
            playbackSourceLabel.setText("AUDIO DEL PC · " + source);
            playing = pcMedia.optBoolean("playing", false);
            position = pcMedia.optDouble("positionSeconds", 0);
            duration = pcMedia.optDouble("durationSeconds", 0);
            progress.setEnabled(pcMedia.optBoolean("canSeek", false));
        } else {
            title = "";
            if (tracks != null && currentIndex >= 0 && currentIndex < tracks.length()) {
                JSONObject track = tracks.optJSONObject(currentIndex);
                if (track != null)
                    title = track.optString("name", "");
            }
            playbackSourceLabel.setText("COLA LOCAL · AUDIO DEL PC");
            playing = state.optBoolean("playing", false);
            position = state.optDouble("positionSeconds", 0);
            duration = state.optDouble("durationSeconds", 0);
            progress.setEnabled(duration > 0);
        }
        lastDuration = duration;
        currentTrack.setText(title.isEmpty()
                ? (pcSource ? "Esperando audio del PC" : "Elige una canción de la cola")
                : title);
        if (!draggingProgress)
            progress.setProgress(duration <= 0 ? 0 :
                    (int) Math.round(Math.min(1, position / duration) * 1000));
        timeText.setText(getString(R.string.playback_time,
                formatTime(position), formatTime(duration)));
        playerToggle.setText(playing ? "⏸" : "▶");
        playerToggle.setEnabled(!phoneAudioStreaming && (pcSource ? pcAvailable :
                tracks != null && tracks.length() > 0));
        playerPrevious.setEnabled(!phoneAudioStreaming && (pcSource ? pcAvailable :
                tracks != null && tracks.length() > 0));
        playerNext.setEnabled(!phoneAudioStreaming && (pcSource ? pcAvailable :
                tracks != null && tracks.length() > 0));
        sourceSwitchButton.setVisibility(!phoneAudioStreaming && pcAvailable ? View.VISIBLE : View.GONE);
        sourceSwitchButton.setText(pcSource ? "Cambiar a la cola local" : "Cambiar al audio del PC");
    }

    private void renderPcQueue(JSONObject pcMedia) {
        boolean available = pcMedia != null && pcMedia.optBoolean("available", false);
        if (!available) {
            pcQueueTrack.setText("No hay audio activo en el PC");
            pcQueueTrack.setEnabled(false);
            pcQueueStatus.setText(
                    "Cuando Windows detecte una sesión multimedia, el elemento actual aparecerá aquí.");
            return;
        }

        String title = pcMedia.optString("title", "").trim();
        String artist = pcMedia.optString("artist", "").trim();
        String source = pcMedia.optString("source", "Audio del PC").trim();
        StringBuilder item = new StringBuilder("▶  ");
        item.append(title.isEmpty() ? source : title);
        if (!artist.isEmpty())
            item.append(" · ").append(artist);
        pcQueueTrack.setText(item.toString());
        pcQueueTrack.setEnabled(true);
        pcQueueStatus.setText((pcMedia.optBoolean("playing", false)
                ? "Reproduciendo ahora" : "En pausa") + " · " + source +
                ". La lista siguiente solo se muestra si la aplicación la publica a Windows.");
    }

    private void renderSystemVolume(JSONObject systemVolume) {
        boolean available = systemVolume != null && systemVolume.optBoolean("available", false);
        if (!available) {
            pcVolumeSlider.setEnabled(false);
            pcVolumeLabel.setText("VOLUMEN GENERAL DE WINDOWS · NO DISPONIBLE");
            return;
        }

        int volume = Math.max(0, Math.min(100,
                (int) Math.round(systemVolume.optDouble("volumePercent", 0))));
        if (!draggingPcVolume) {
            pcVolumeSlider.setProgress(volume);
            pcVolumeLabel.setText("VOLUMEN GENERAL DE WINDOWS · " + volume + "%");
        }
        pcVolumeSlider.setEnabled(true);
    }

    private void controlCurrentPlayback(String action) {
        if (baseUrl == null)
            return;
        String path = usesPcPlayback(lastState)
                ? "/api/system/" + action
                : "/api/" + action;
        post(path, new JSONObject());
    }

    private void seekCurrentPlayback(int value) {
        if (baseUrl == null)
            return;
        boolean pcSource = usesPcPlayback(lastState);
        JSONObject source = pcSource && lastState != null
                ? lastState.optJSONObject("pcMedia") : null;
        double duration = pcSource && source != null
                ? source.optDouble("durationSeconds", 0) : lastDuration;
        String path = pcSource ? "/api/system/seek" : "/api/seek";
        post(path, json("positionSeconds", duration * value / 1000.0));
    }

    private void playQueueTrack(int index) {
        setPlaybackSource(MediaControlService.SOURCE_LOCAL);
        post("/api/play", json("index", index));
    }

    private void adjustPcVolume(int delta) {
        if (baseUrl != null)
            post("/api/system/volume/adjust", json("deltaPercent", delta));
    }

    private void togglePhoneAudioStream() {
        if (PhoneAudioStreamService.isRunning) {
            stopService(new Intent(this, PhoneAudioStreamService.class)
                    .setAction(PhoneAudioStreamService.ACTION_STOP));
            post("/api/audio/stop", new JSONObject());
            setStatus("Deteniendo el audio del móvil…", false);
            updatePhoneAudioButton();
            return;
        }
        if (baseUrl == null || !baseUrl.equals(verifiedUrl)) {
            setStatus("Conecta primero con el PC.", true);
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},
                    REQUEST_RECORD_AUDIO);
            return;
        }
        requestPhoneAudioCapture();
    }

    private void requestPhoneAudioCapture() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PHONE_AUDIO);
    }

    private void updatePhoneAudioButton() {
        if (phoneAudioButton == null || Build.VERSION.SDK_INT < 29)
            return;
        phoneAudioButton.setText(PhoneAudioStreamService.isRunning
                ? "Detener audio interno del móvil"
                : "Enviar audio interno del móvil al PC");
    }

    private void renderTracks(JSONArray tracks, int currentIndex) {
        trackList.removeAllViews();
        clearQueueButton.setEnabled(tracks != null && tracks.length() > 0);
        if (tracks == null || tracks.length() == 0) {
            TextView empty = text("Aún no hay canciones. Pulsa «Añadir canciones del móvil».",
                    14, secondaryTextColor);
            trackList.addView(empty, fullWidth(dp(8)));
            return;
        }
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject track = tracks.optJSONObject(i);
            if (track == null)
                continue;
            final int index = track.optInt("index", i);
            Button item = button((index == currentIndex ? "▶  " : "") +
                    track.optString("name", "Pista"), index == currentIndex
                    ? selectedTrackColor : panelColor);
            item.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            item.setTextSize(14);
            trackList.addView(item, fixedHeight(dp(50), dp(6)));
            item.setOnClickListener(view -> playQueueTrack(index));
            item.setOnLongClickListener(view -> {
                confirmRemoveTrack(index, track.optString("name", "Pista"));
                return true;
            });
        }
    }

    private void confirmRemoveTrack(int index, String name) {
        new AlertDialog.Builder(this)
                .setTitle("Quitar de la cola")
                .setMessage("¿Quieres quitar «" + name + "»? Si la canción fue subida desde el móvil, "
                        + "también se borrará del PC.")
                .setPositiveButton("Quitar", (dialog, which) ->
                        post("/api/tracks/remove", json("index", index)))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void confirmClearQueue() {
        new AlertDialog.Builder(this)
                .setTitle("Vaciar la cola")
                .setMessage("Se quitarán todas las pistas. Los archivos enviados desde el móvil "
                        + "se borrarán del PC; los archivos originales que abriste desde "
                        + "el explorador del PC no se borran.")
                .setPositiveButton("Vaciar", (dialog, which) ->
                        post("/api/tracks/clear", new JSONObject()))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void renderOutputs(JSONArray devices, int selectedId) {
        if (devices == null)
            return;
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Integer> ids = new ArrayList<>();
        int selectedPosition = 0;
        for (int i = 0; i < devices.length(); i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null)
                continue;
            int id = device.optInt("id", -1);
            ids.add(id);
            labels.add(device.optString("name", "Salida de audio"));
            if (id == selectedId)
                selectedPosition = ids.size() - 1;
        }
        if (ids.equals(outputIds) && outputSpinner.getAdapter() != null) {
            selectedOutputId = selectedId;
            updatingOutputs = true;
            outputSpinner.setSelection(selectedPosition);
            updatingOutputs = false;
            return;
        }
        outputIds.clear();
        outputIds.addAll(ids);
        selectedOutputId = selectedId;
        updatingOutputs = true;
        outputSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels));
        outputSpinner.setSelection(selectedPosition);
        updatingOutputs = false;
    }

    private String formatTime(double seconds) {
        int total = Math.max(0, (int) seconds);
        return (total / 60) + ":" + String.format(java.util.Locale.ROOT, "%02d", total % 60);
    }

    private void showNetworkError(Exception exception) {
        String message = exception.getMessage() == null ? "Error de conexión" : exception.getMessage();
        String server = baseUrl == null ? "" : baseUrl.substring("https://".length());
        runOnUiThread(() -> setStatus("Sin conexión con " + server +
                ". Comprueba que Start-DJRemoto.ps1 esté abierto en el PC y que ambos estén " +
                "en la misma Wi-Fi. (" + message + ")", true));
    }

    private void showRequestError(Exception exception) {
        if (exception instanceof IllegalStateException) {
            String message = exception.getMessage() == null ? "La acción no está disponible."
                    : exception.getMessage();
            runOnUiThread(() -> setStatus(message, true));
        } else {
            showNetworkError(exception);
        }
    }

    private void setStatus(String message, boolean error) {
        if (error)
            errorVisibleUntil = System.currentTimeMillis() + 6000;
        status.setText(message);
        status.setTextColor(error ? errorColor : secondaryTextColor);
    }

    private TextView sectionLabel(String value) {
        TextView label = text(value, 12, secondaryTextColor);
        label.setLetterSpacing(0.08f);
        return label;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String label, int color) {
        Button view = new Button(this);
        view.setText(label);
        view.setTextSize(15);
        view.setAllCaps(false);
        view.setMinHeight(dp(50));
        setButtonColors(view, color);
        return view;
    }

    private void setButtonColors(Button button, int background) {
        button.setTextColor(getContrastingTextColor(background));
        button.setBackground(roundBackground(background, dp(14)));
    }

    private int getContrastingTextColor(int background) {
        if (background == accentColor)
            return accentTextColor;
        int brightness = (Color.red(background) * 299 +
                Color.green(background) * 587 + Color.blue(background) * 114) / 1000;
        return brightness >= 150 ? primaryTextColor : Color.WHITE;
    }

    private void loadPalette() {
        backgroundColor = getColor(R.color.background);
        panelColor = getColor(R.color.panel);
        accentColor = getColor(R.color.accent);
        accentTextColor = getColor(R.color.accent_text);
        primaryTextColor = getColor(R.color.primary_text);
        secondaryTextColor = getColor(R.color.secondary_text);
        hintTextColor = getColor(R.color.hint_text);
        secondaryButtonColor = getColor(R.color.secondary_button);
        actionButtonColor = getColor(R.color.action_button);
        selectedTrackColor = getColor(R.color.selected_track);
        errorColor = getColor(R.color.error_text);
    }

    private void addButton(LinearLayout row, Button button, float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(56), weight);
        params.setMargins(dp(4), 0, dp(4), 0);
        row.addView(button, params);
    }

    private LinearLayout.LayoutParams fullWidth(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = topMargin;
        return params;
    }

    private LinearLayout.LayoutParams fixedHeight(int height, int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, height);
        params.topMargin = topMargin;
        return params;
    }

    private android.graphics.drawable.GradientDrawable roundBackground(int color, int radius) {
        android.graphics.drawable.GradientDrawable shape =
                new android.graphics.drawable.GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        network.shutdownNow();
        uploads.shutdownNow();
        searches.shutdownNow();
        cancelDiscovery();
        discovery.shutdownNow();
        super.onDestroy();
    }

    private interface StateCallback {
        void onSuccess(JSONObject state);
    }
}
