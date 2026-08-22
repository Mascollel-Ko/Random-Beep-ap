package com.example.digitcalltrainer;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Reconstructed from the recovered APK of Digit Call Trainer.
 *
 * Added:
 * 1) Split beep -> adjustable delay -> spoken number
 * 2) Automatic persistence of the last-used settings via SharedPreferences.
 *
 * No XML layout is required; the UI is built entirely in this file.
 */
public class MainActivity extends Activity implements TextToSpeech.OnInitListener {

    private static final String PREFS = "digit_call_settings";
    private static final String PRESETS = "presets";

    // Last-used state keys. These are independent from user-created presets.
    private static final String LAST_START = "last_start";
    private static final String LAST_END = "last_end";
    private static final String LAST_TIMER_SECONDS = "last_timer_seconds";
    private static final String LAST_BASE_PROGRESS = "last_base_progress";
    private static final String LAST_VARIANCE_PROGRESS = "last_variance_progress";
    private static final String LAST_SPLIT_PROGRESS = "last_split_progress";
    private static final String LAST_VOLUME_PROGRESS = "last_volume_progress";

    // Original APK defaults.
    private static final int DEFAULT_START = 1;
    private static final int DEFAULT_END = 10;
    private static final int DEFAULT_TIMER_SECONDS = 30;
    private static final int DEFAULT_BASE_PROGRESS = 20;       // 1.0 + 20 / 10 = 3.0 sec
    private static final int DEFAULT_VARIANCE_PROGRESS = 8;   // +/- 0.8 sec
    private static final int DEFAULT_VOLUME_PROGRESS = 100;   // 100%

    // New default: 250 ms between split cue and the number.
    // SeekBar uses 10 ms per step.
    private static final int DEFAULT_SPLIT_PROGRESS = 25;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Random random = new Random();
    private final List<Integer> recentCalls = new ArrayList<>();
    private final List<Preset> presets = new ArrayList<>();

    private SharedPreferences prefs;

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private ToneGenerator toneGenerator;

    private boolean playing = false;
    private boolean restoringState = false;
    private long timerEndsAtMillis = 0L;
    private int countdownValue = 3;

    private Settings activeSettings;

    private NumberPicker startPicker;
    private NumberPicker endPicker;
    private NumberPicker minutePicker;
    private NumberPicker secondPicker;

    private SeekBar baseIntervalSeek;
    private SeekBar varianceSeek;
    private SeekBar splitDelaySeek;
    private SeekBar volumeSeek;

    private TextView baseIntervalLabel;
    private TextView varianceLabel;
    private TextView splitDelayLabel;
    private TextView volumeLabel;
    private TextView timerLabel;
    private TextView currentCallLabel;
    private TextView statusLabel;

    private Spinner presetSpinner;
    private Button saveButton;
    private Button deleteButton;
    private Button playButton;
    private Button stopButton;

    private final Runnable countdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playing) return;

            if (countdownValue > 0) {
                currentCallLabel.setText(String.valueOf(countdownValue));
                statusLabel.setText(String.format(Locale.KOREA, "%d초 후 시작", countdownValue));
                countdownValue--;
                handler.postDelayed(this, 1000L);
            } else {
                beginTraining();
            }
        }
    };

    private final Runnable timerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playing) return;

            long remainingMillis = timerEndsAtMillis - System.currentTimeMillis();
            if (remainingMillis <= 0L) {
                finishPlayback();
                return;
            }

            int remainingSeconds = (int) Math.ceil(remainingMillis / 1000.0);
            timerLabel.setText(formatTime(remainingSeconds));
            handler.postDelayed(this, 100L);
        }
    };

    /**
     * Split is scheduled BEFORE each spoken number.
     * For later calls, the existing number-to-number random interval is preserved
     * whenever the sampled interval is at least as long as the split delay.
     */
    private final Runnable splitRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playing) return;

            if (System.currentTimeMillis() >= timerEndsAtMillis) {
                finishPlayback();
                return;
            }

            playSplitTone();

            long delay = activeSettings == null ? 250L : activeSettings.splitDelayMs;
            handler.postDelayed(numberRunnable, delay);
        }
    };

    private final Runnable numberRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playing || activeSettings == null) return;

            if (System.currentTimeMillis() >= timerEndsAtMillis) {
                finishPlayback();
                return;
            }

            int number = pickNextNumber(activeSettings.start, activeSettings.end);
            rememberCall(number);

            currentCallLabel.setText(String.valueOf(number));
            speakText(String.valueOf(number), activeSettings.volume);

            // Original APK logic: sampled interval is the number-to-number interval.
            long intervalMillis = Math.round(nextIntervalSeconds(activeSettings) * 1000.0);

            // We need the split cue to happen D ms before the next number.
            // If a sampled interval is shorter than D, the next split happens immediately
            // and the actual number-to-number interval becomes D ms.
            long untilNextSplit = Math.max(0L, intervalMillis - activeSettings.splitDelayMs);
            handler.postDelayed(splitRunnable, untilNextSplit);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        tts = new TextToSpeech(this, this);
        toneGenerator = new ToneGenerator(AudioManager.STREAM_MUSIC, 100);

        restoringState = true;
        buildUi();
        loadPresets();
        refreshPresetSpinner();
        loadLastSettings();
        restoringState = false;

        updateLabels();
        updateTimerPreview();
    }

    @Override
    protected void onPause() {
        // Synchronous write here gives an extra guarantee when the app is backgrounded/killed.
        saveLastSettings(true);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopPlayback(false);
        handler.removeCallbacksAndMessages(null);

        if (toneGenerator != null) {
            toneGenerator.release();
            toneGenerator = null;
        }

        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }

        super.onDestroy();
    }

    @Override
    public void onInit(int status) {
        if (status == TextToSpeech.SUCCESS && tts != null) {
            int result = tts.setLanguage(Locale.KOREAN);
            if (result == TextToSpeech.LANG_MISSING_DATA
                    || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                result = tts.setLanguage(Locale.KOREA);
            }

            if (result != TextToSpeech.LANG_MISSING_DATA
                    && result != TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setPitch(1.0f);
                tts.setSpeechRate(1.1f); // matches recovered APK
                ttsReady = true;
                if (!playing && statusLabel != null) {
                    statusLabel.setText("설정을 정한 뒤 재생을 누르세요.");
                }
            } else {
                ttsReady = false;
                if (statusLabel != null) {
                    statusLabel.setText("한국어 음성 엔진을 사용할 수 없습니다.");
                }
            }
        } else {
            ttsReady = false;
            if (statusLabel != null) {
                statusLabel.setText("음성 엔진 초기화에 실패했습니다.");
            }
        }
    }

    private void buildUi() {
        ScrollView scrollView = new ScrollView(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(18));
        root.setBackgroundColor(Color.rgb(250, 252, 248));
        scrollView.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView title = text("Digit Call Trainer", 28, true);
        root.addView(title);

        TextView subtitle = text("배드민턴 반응 훈련용 랜덤 숫자 콜", 15, false);
        root.addView(subtitle);

        currentCallLabel = text("-", 72, true);
        currentCallLabel.setGravity(Gravity.CENTER);
        root.addView(currentCallLabel);

        timerLabel = text("00:30", 32, true);
        timerLabel.setGravity(Gravity.CENTER);
        root.addView(timerLabel);

        statusLabel = text("설정을 정한 뒤 재생을 누르세요.", 15, false);
        statusLabel.setGravity(Gravity.CENTER);
        root.addView(statusLabel);

        // Number range
        root.addView(sectionLabel("숫자 범위"));
        LinearLayout numberRow = row();

        startPicker = numberPicker(1, 99, DEFAULT_START);
        endPicker = numberPicker(1, 99, DEFAULT_END);

        numberRow.addView(labeledPicker("시작", startPicker),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        numberRow.addView(labeledPicker("끝", endPicker),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        startPicker.setOnValueChangedListener((picker, oldValue, newValue) -> {
            if (newValue > endPicker.getValue()) {
                endPicker.setValue(newValue);
            }
            settingChanged();
        });

        endPicker.setOnValueChangedListener((picker, oldValue, newValue) -> {
            if (newValue < startPicker.getValue()) {
                startPicker.setValue(newValue);
            }
            settingChanged();
        });

        root.addView(numberRow);

        // Timer
        root.addView(sectionLabel("타이머"));
        LinearLayout timerRow = row();

        minutePicker = numberPicker(0, 60, 0);
        secondPicker = numberPicker(0, 59, 30);

        timerRow.addView(labeledPicker("분", minutePicker),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        timerRow.addView(labeledPicker("초", secondPicker),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        NumberPicker.OnValueChangeListener timerChangeListener =
                (picker, oldValue, newValue) -> {
                    updateTimerPreview();
                    settingChanged();
                };
        minutePicker.setOnValueChangedListener(timerChangeListener);
        secondPicker.setOnValueChangedListener(timerChangeListener);

        root.addView(timerRow);

        // Base interval
        root.addView(sectionLabel("기본 간격"));
        baseIntervalLabel = text("", 16, false);
        root.addView(baseIntervalLabel);

        baseIntervalSeek = new SeekBar(this);
        baseIntervalSeek.setMax(70);              // 1.0 to 8.0 sec
        baseIntervalSeek.setProgress(DEFAULT_BASE_PROGRESS);
        baseIntervalSeek.setOnSeekBarChangeListener(simpleSeekListener());
        root.addView(baseIntervalSeek);

        // Gaussian randomness
        root.addView(sectionLabel("간격 랜덤성"));
        varianceLabel = text("", 16, false);
        root.addView(varianceLabel);

        varianceSeek = new SeekBar(this);
        varianceSeek.setMax(30);                  // +/- 0.0 to +/- 3.0 sec
        varianceSeek.setProgress(DEFAULT_VARIANCE_PROGRESS);
        varianceSeek.setOnSeekBarChangeListener(simpleSeekListener());
        root.addView(varianceSeek);

        // New split -> number delay
        root.addView(sectionLabel("Split → 숫자 간격"));
        splitDelayLabel = text("", 16, false);
        root.addView(splitDelayLabel);

        splitDelaySeek = new SeekBar(this);
        splitDelaySeek.setMax(100);               // 0 to 1000 ms, 10 ms per step
        splitDelaySeek.setProgress(DEFAULT_SPLIT_PROGRESS);
        splitDelaySeek.setOnSeekBarChangeListener(simpleSeekListener());
        root.addView(splitDelaySeek);

        // Volume
        root.addView(sectionLabel("음성 음량"));
        volumeLabel = text("", 16, false);
        root.addView(volumeLabel);

        volumeSeek = new SeekBar(this);
        volumeSeek.setMax(100);
        volumeSeek.setProgress(DEFAULT_VOLUME_PROGRESS);
        volumeSeek.setOnSeekBarChangeListener(simpleSeekListener());
        root.addView(volumeSeek);

        // Presets
        root.addView(sectionLabel("저장한 설정"));
        presetSpinner = new Spinner(this);
        root.addView(presetSpinner);

        LinearLayout presetButtons = row();
        saveButton = button("저장");
        deleteButton = button("삭제");

        presetButtons.addView(saveButton,
                new LinearLayout.LayoutParams(0, dp(48), 1f));
        presetButtons.addView(deleteButton,
                new LinearLayout.LayoutParams(0, dp(48), 1f));
        root.addView(presetButtons);

        saveButton.setOnClickListener(v -> askPresetName());
        deleteButton.setOnClickListener(v -> deleteSelectedPreset());

        // Playback
        LinearLayout playbackButtons = row();
        playButton = button("재생");
        stopButton = button("중지");

        playbackButtons.addView(playButton,
                new LinearLayout.LayoutParams(0, dp(56), 1f));
        playbackButtons.addView(stopButton,
                new LinearLayout.LayoutParams(0, dp(56), 1f));
        root.addView(playbackButtons);

        playButton.setOnClickListener(v -> startPlayback());
        stopButton.setOnClickListener(v -> stopPlayback(true));

        stopButton.setEnabled(false);

        setContentView(scrollView);
    }

    private void settingChanged() {
        updateLabels();
        updateTimerPreview();

        if (!restoringState) {
            saveLastSettings(false);
        }
    }

    private SeekBar.OnSeekBarChangeListener simpleSeekListener() {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                settingChanged();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                // no-op
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (!restoringState) {
                    saveLastSettings(false);
                }
            }
        };
    }

    private void updateLabels() {
        if (baseIntervalSeek != null && baseIntervalLabel != null) {
            double base = 1.0 + baseIntervalSeek.getProgress() / 10.0;
            baseIntervalLabel.setText(String.format(
                    Locale.KOREA,
                    "%.1f초마다 기본 콜",
                    base
            ));
        }

        if (varianceSeek != null && varianceLabel != null) {
            double variance = varianceSeek.getProgress() / 10.0;
            varianceLabel.setText(String.format(
                    Locale.KOREA,
                    "정규분포 랜덤성: -%.1f초 ~ +%.1f초",
                    variance,
                    variance
            ));
        }

        if (splitDelaySeek != null && splitDelayLabel != null) {
            int delayMs = splitDelaySeek.getProgress() * 10;
            splitDelayLabel.setText(String.format(
                    Locale.KOREA,
                    "Split → 숫자: %d ms",
                    delayMs
            ));
        }

        if (volumeSeek != null && volumeLabel != null) {
            volumeLabel.setText(String.format(
                    Locale.KOREA,
                    "음성 음량: %d%%",
                    volumeSeek.getProgress()
            ));
        }
    }

    private void updateTimerPreview() {
        if (playing || timerLabel == null || minutePicker == null || secondPicker == null) {
            return;
        }

        int totalSeconds = minutePicker.getValue() * 60 + secondPicker.getValue();
        timerLabel.setText(formatTime(totalSeconds));
    }

    private void startPlayback() {
        if (!ttsReady) {
            Toast.makeText(this, "음성 엔진을 준비하는 중입니다.", Toast.LENGTH_SHORT).show();
            return;
        }

        activeSettings = readCurrentSettings();
        if (activeSettings.timerSeconds <= 0) {
            Toast.makeText(this, "0초보다 긴 타이머를 설정하세요.", Toast.LENGTH_SHORT).show();
            return;
        }

        // Save exactly what the user is about to train with.
        saveLastSettings(true);

        playing = true;
        countdownValue = 3;
        recentCalls.clear();

        handler.removeCallbacks(countdownRunnable);
        handler.removeCallbacks(timerRunnable);
        handler.removeCallbacks(splitRunnable);
        handler.removeCallbacks(numberRunnable);

        setControlsEnabled(false);

        currentCallLabel.setText("3");
        statusLabel.setText("3초 후 시작");
        timerLabel.setText(formatTime(activeSettings.timerSeconds));

        handler.post(countdownRunnable);
    }

    private void beginTraining() {
        if (!playing || activeSettings == null) return;

        timerEndsAtMillis = System.currentTimeMillis()
                + activeSettings.timerSeconds * 1000L;

        timerLabel.setText(formatTime(activeSettings.timerSeconds));
        statusLabel.setText("재생 중: 현재 설정으로 계속 콜합니다.");
        currentCallLabel.setText("-");

        handler.post(timerRunnable);

        // First cycle: split immediately, then number after the configured delay.
        handler.post(splitRunnable);
    }

    private void stopPlayback(boolean userInitiated) {
        if (!playing) {
            if (userInitiated && statusLabel != null) {
                statusLabel.setText("중지됨: 설정을 바꿀 수 있습니다.");
            }
            return;
        }

        playing = false;

        handler.removeCallbacks(countdownRunnable);
        handler.removeCallbacks(timerRunnable);
        handler.removeCallbacks(splitRunnable);
        handler.removeCallbacks(numberRunnable);

        if (tts != null) {
            tts.stop();
        }

        setControlsEnabled(true);

        if (currentCallLabel != null) {
            currentCallLabel.setText("-");
        }

        if (userInitiated) {
            statusLabel.setText("중지됨: 설정을 바꿀 수 있습니다.");
            updateTimerPreview();
        }
    }

    private void finishPlayback() {
        if (!playing) return;

        playing = false;

        handler.removeCallbacks(countdownRunnable);
        handler.removeCallbacks(timerRunnable);
        handler.removeCallbacks(splitRunnable);
        handler.removeCallbacks(numberRunnable);

        if (tts != null) {
            tts.stop();
        }

        setControlsEnabled(true);

        currentCallLabel.setText("완료");
        timerLabel.setText(formatTime(0));
        statusLabel.setText("타이머가 끝났습니다.");

        playFinishTone();
    }

    private Settings readCurrentSettings() {
        int start = startPicker.getValue();
        int end = endPicker.getValue();
        int timerSeconds = minutePicker.getValue() * 60 + secondPicker.getValue();

        double baseSeconds = 1.0 + baseIntervalSeek.getProgress() / 10.0;
        double varianceSeconds = varianceSeek.getProgress() / 10.0;
        int splitDelayMs = splitDelaySeek.getProgress() * 10;
        float volume = Math.max(0.0f, Math.min(1.0f, volumeSeek.getProgress() / 100.0f));

        return new Settings(
                start,
                end,
                timerSeconds,
                baseSeconds,
                varianceSeconds,
                splitDelayMs,
                volume
        );
    }

    /**
     * Reproduces the recovered APK's interval logic:
     * noise = gaussian * (variance / 2)
     * then clipped to [-variance, +variance].
     * Final interval is clamped to at least 0.25 sec.
     */
    private double nextIntervalSeconds(Settings settings) {
        if (settings.varianceSeconds <= 0.0) {
            return Math.max(0.25, settings.baseSeconds);
        }

        double noise = random.nextGaussian() * (settings.varianceSeconds / 2.0);
        noise = Math.max(-settings.varianceSeconds, Math.min(settings.varianceSeconds, noise));

        return Math.max(0.25, settings.baseSeconds + noise);
    }

    private int pickNextNumber(int start, int end) {
        int count = end - start + 1;
        if (count <= 1) {
            return start;
        }

        int blockLast = Math.min(3, Math.min(recentCalls.size(), count - 1));

        for (int tries = 0; tries < 30; tries++) {
            int candidate = start + random.nextInt(count);
            boolean blocked = false;

            for (int i = 0; i < blockLast; i++) {
                int recentIndex = recentCalls.size() - 1 - i;
                if (recentIndex >= 0 && recentCalls.get(recentIndex) == candidate) {
                    blocked = true;
                    break;
                }
            }

            if (!blocked) {
                return candidate;
            }
        }

        // Extremely unlikely fallback.
        int last = recentCalls.isEmpty() ? Integer.MIN_VALUE
                : recentCalls.get(recentCalls.size() - 1);

        for (int n = start; n <= end; n++) {
            if (n != last) return n;
        }

        return start;
    }

    private void rememberCall(int number) {
        recentCalls.add(number);
        while (recentCalls.size() > 3) {
            recentCalls.remove(0);
        }
    }

    private void playSplitTone() {
        if (toneGenerator != null) {
            toneGenerator.startTone(ToneGenerator.TONE_PROP_BEEP, 70);
        }
    }

    private void playFinishTone() {
        if (toneGenerator != null) {
            // 93 / 900 ms matches the recovered APK.
            toneGenerator.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 900);
        }
    }

    private void speakText(String text, float volume) {
        if (!ttsReady || tts == null) return;

        Bundle params = new Bundle();
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume);

        String utteranceId = "call-" + System.currentTimeMillis();
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId);
    }

    // -------------------------------------------------------------------------
    // Last-used setting persistence
    // -------------------------------------------------------------------------

    @SuppressLint("ApplySharedPref")
    private void saveLastSettings(boolean synchronous) {
        if (prefs == null
                || startPicker == null
                || endPicker == null
                || minutePicker == null
                || secondPicker == null
                || baseIntervalSeek == null
                || varianceSeek == null
                || splitDelaySeek == null
                || volumeSeek == null) {
            return;
        }

        SharedPreferences.Editor editor = prefs.edit()
                .putInt(LAST_START, startPicker.getValue())
                .putInt(LAST_END, endPicker.getValue())
                .putInt(
                        LAST_TIMER_SECONDS,
                        minutePicker.getValue() * 60 + secondPicker.getValue()
                )
                .putInt(LAST_BASE_PROGRESS, baseIntervalSeek.getProgress())
                .putInt(LAST_VARIANCE_PROGRESS, varianceSeek.getProgress())
                .putInt(LAST_SPLIT_PROGRESS, splitDelaySeek.getProgress())
                .putInt(LAST_VOLUME_PROGRESS, volumeSeek.getProgress());

        if (synchronous) {
            editor.commit();
        } else {
            editor.apply();
        }
    }

    private void loadLastSettings() {
        if (prefs == null) return;

        restoringState = true;

        int start = clamp(
                prefs.getInt(LAST_START, DEFAULT_START),
                startPicker.getMinValue(),
                startPicker.getMaxValue()
        );

        int end = clamp(
                prefs.getInt(LAST_END, DEFAULT_END),
                endPicker.getMinValue(),
                endPicker.getMaxValue()
        );

        if (start > end) {
            end = start;
        }

        startPicker.setValue(start);
        endPicker.setValue(end);

        int totalSeconds = clamp(
                prefs.getInt(LAST_TIMER_SECONDS, DEFAULT_TIMER_SECONDS),
                0,
                minutePicker.getMaxValue() * 60 + secondPicker.getMaxValue()
        );

        minutePicker.setValue(totalSeconds / 60);
        secondPicker.setValue(totalSeconds % 60);

        baseIntervalSeek.setProgress(clamp(
                prefs.getInt(LAST_BASE_PROGRESS, DEFAULT_BASE_PROGRESS),
                0,
                baseIntervalSeek.getMax()
        ));

        varianceSeek.setProgress(clamp(
                prefs.getInt(LAST_VARIANCE_PROGRESS, DEFAULT_VARIANCE_PROGRESS),
                0,
                varianceSeek.getMax()
        ));

        splitDelaySeek.setProgress(clamp(
                prefs.getInt(LAST_SPLIT_PROGRESS, DEFAULT_SPLIT_PROGRESS),
                0,
                splitDelaySeek.getMax()
        ));

        volumeSeek.setProgress(clamp(
                prefs.getInt(LAST_VOLUME_PROGRESS, DEFAULT_VOLUME_PROGRESS),
                0,
                volumeSeek.getMax()
        ));

        restoringState = false;

        updateLabels();
        updateTimerPreview();
    }

    // -------------------------------------------------------------------------
    // Presets - compatible with the recovered APK's JSON structure.
    // Old presets without splitDelayMs automatically use 250 ms.
    // -------------------------------------------------------------------------

    private void loadPresets() {
        presets.clear();

        String raw = prefs.getString(PRESETS, "[]");
        if (raw == null || raw.trim().isEmpty()) {
            return;
        }

        try {
            JSONArray array = new JSONArray(raw);

            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.getJSONObject(i);

                String name = item.optString("name", "설정 " + (i + 1));
                int start = item.optInt("start", DEFAULT_START);
                int end = item.optInt("end", DEFAULT_END);
                int timerSeconds = item.optInt("timerSeconds", DEFAULT_TIMER_SECONDS);
                double baseSeconds = item.optDouble("baseSeconds", 3.0);
                double varianceSeconds = item.optDouble("varianceSeconds", 0.8);
                int splitDelayMs = item.optInt("splitDelayMs", 250);
                float volume = (float) item.optDouble("volume", 1.0);

                presets.add(new Preset(
                        name,
                        new Settings(
                                start,
                                end,
                                timerSeconds,
                                baseSeconds,
                                varianceSeconds,
                                splitDelayMs,
                                volume
                        )
                ));
            }
        } catch (JSONException ignored) {
            // Keep the app usable even if an old/corrupt JSON value exists.
        }
    }

    private void persistPresets() {
        JSONArray array = new JSONArray();

        for (Preset preset : presets) {
            JSONObject item = new JSONObject();

            try {
                item.put("name", preset.name);
                item.put("start", preset.settings.start);
                item.put("end", preset.settings.end);
                item.put("timerSeconds", preset.settings.timerSeconds);
                item.put("baseSeconds", preset.settings.baseSeconds);
                item.put("varianceSeconds", preset.settings.varianceSeconds);
                item.put("splitDelayMs", preset.settings.splitDelayMs);
                item.put("volume", preset.settings.volume);
                array.put(item);
            } catch (JSONException ignored) {
                // JSONObject.put normally cannot fail for these primitive values.
            }
        }

        prefs.edit().putString(PRESETS, array.toString()).apply();
    }

    private void refreshPresetSpinner() {
        List<String> names = new ArrayList<>();
        names.add("저장한 설정 선택");

        for (Preset preset : presets) {
            names.add(preset.name);
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item,
                names
        );
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);

        presetSpinner.setAdapter(adapter);
        presetSpinner.setSelection(0, false);

        presetSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(
                    AdapterView<?> parent,
                    View view,
                    int position,
                    long id
            ) {
                if (position <= 0 || position > presets.size() || playing) {
                    return;
                }

                applyPreset(presets.get(position - 1));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                // no-op
            }
        });
    }

    private void applyPreset(Preset preset) {
        if (preset == null) return;

        restoringState = true;

        Settings s = preset.settings;

        int start = clamp(s.start, startPicker.getMinValue(), startPicker.getMaxValue());
        int end = clamp(s.end, endPicker.getMinValue(), endPicker.getMaxValue());
        if (start > end) end = start;

        startPicker.setValue(start);
        endPicker.setValue(end);

        int totalSeconds = clamp(
                s.timerSeconds,
                0,
                minutePicker.getMaxValue() * 60 + secondPicker.getMaxValue()
        );
        minutePicker.setValue(totalSeconds / 60);
        secondPicker.setValue(totalSeconds % 60);

        baseIntervalSeek.setProgress(clamp(
                (int) Math.round((s.baseSeconds - 1.0) * 10.0),
                0,
                baseIntervalSeek.getMax()
        ));

        varianceSeek.setProgress(clamp(
                (int) Math.round(s.varianceSeconds * 10.0),
                0,
                varianceSeek.getMax()
        ));

        splitDelaySeek.setProgress(clamp(
                (int) Math.round(s.splitDelayMs / 10.0),
                0,
                splitDelaySeek.getMax()
        ));

        volumeSeek.setProgress(clamp(
                Math.round(s.volume * 100.0f),
                0,
                volumeSeek.getMax()
        ));

        restoringState = false;

        updateLabels();
        updateTimerPreview();
        saveLastSettings(false);
    }

    private void askPresetName() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("예: 풋워크 30초");

        new AlertDialog.Builder(this)
                .setTitle("설정 이름")
                .setView(input)
                .setPositiveButton("저장", (dialog, which) -> {
                    String name = input.getText().toString().trim();
                    savePreset(name);
                })
                .setNegativeButton("취소", null)
                .show();
    }

    private void savePreset(String name) {
        if (name == null || name.trim().isEmpty()) {
            Toast.makeText(this, "이름을 입력하세요.", Toast.LENGTH_SHORT).show();
            return;
        }

        String cleanName = name.trim();
        Settings current = readCurrentSettings();

        for (int i = 0; i < presets.size(); i++) {
            if (presets.get(i).name.equals(cleanName)) {
                presets.set(i, new Preset(cleanName, current));
                persistPresets();
                refreshPresetSpinner();
                saveLastSettings(false);
                Toast.makeText(this, "설정을 덮어썼습니다.", Toast.LENGTH_SHORT).show();
                return;
            }
        }

        presets.add(new Preset(cleanName, current));
        persistPresets();
        refreshPresetSpinner();
        saveLastSettings(false);
        Toast.makeText(this, "설정을 저장했습니다.", Toast.LENGTH_SHORT).show();
    }

    private void deleteSelectedPreset() {
        int position = presetSpinner.getSelectedItemPosition();

        if (position <= 0 || position > presets.size()) {
            Toast.makeText(this, "삭제할 설정을 선택하세요.", Toast.LENGTH_SHORT).show();
            return;
        }

        presets.remove(position - 1);
        persistPresets();
        refreshPresetSpinner();
    }

    // -------------------------------------------------------------------------
    // UI helpers
    // -------------------------------------------------------------------------

    private TextView text(String value, int sizeSp, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(Color.rgb(35, 39, 37));
        view.setPadding(0, dp(4), 0, dp(4));

        if (bold) {
            view.setTypeface(view.getTypeface(), Typeface.BOLD);
        }

        return view;
    }

    private TextView sectionLabel(String value) {
        TextView view = text(value, 18, true);
        view.setPadding(0, dp(18), 0, dp(6));
        return view;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        return row;
    }

    private NumberPicker numberPicker(int min, int max, int value) {
        NumberPicker picker = new NumberPicker(this);
        picker.setMinValue(min);
        picker.setMaxValue(max);
        picker.setValue(clamp(value, min, max));
        picker.setWrapSelectorWheel(false);
        return picker;
    }

    private LinearLayout labeledPicker(String label, NumberPicker picker) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView labelView = text(label, 17, false);
        labelView.setGravity(Gravity.CENTER);

        box.addView(labelView);
        box.addView(picker);

        return box;
    }

    private Button button(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        return button;
    }

    private void setControlsEnabled(boolean enabled) {
        startPicker.setEnabled(enabled);
        endPicker.setEnabled(enabled);
        minutePicker.setEnabled(enabled);
        secondPicker.setEnabled(enabled);

        baseIntervalSeek.setEnabled(enabled);
        varianceSeek.setEnabled(enabled);
        splitDelaySeek.setEnabled(enabled);
        volumeSeek.setEnabled(enabled);

        presetSpinner.setEnabled(enabled);
        saveButton.setEnabled(enabled);
        deleteButton.setEnabled(enabled);

        playButton.setEnabled(enabled);
        stopButton.setEnabled(!enabled);
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private String formatTime(int totalSeconds) {
        int safe = Math.max(0, totalSeconds);
        int minutes = safe / 60;
        int seconds = safe % 60;

        return String.format(
                Locale.KOREA,
                "%02d:%02d",
                minutes,
                seconds
        );
    }

    private static class Settings {
        final int start;
        final int end;
        final int timerSeconds;
        final double baseSeconds;
        final double varianceSeconds;
        final int splitDelayMs;
        final float volume;

        Settings(
                int start,
                int end,
                int timerSeconds,
                double baseSeconds,
                double varianceSeconds,
                int splitDelayMs,
                float volume
        ) {
            this.start = start;
            this.end = end;
            this.timerSeconds = timerSeconds;
            this.baseSeconds = baseSeconds;
            this.varianceSeconds = varianceSeconds;
            this.splitDelayMs = splitDelayMs;
            this.volume = volume;
        }
    }

    private static class Preset {
        final String name;
        final Settings settings;

        Preset(String name, Settings settings) {
            this.name = name;
            this.settings = settings;
        }
    }
}
