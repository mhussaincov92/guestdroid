package io.github.aaron_gh.guestdroid;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

/** Screen-reader-labelled performance controls and a diagnostic for the host EGL driver. */
public final class DisplaySettingsActivity extends Activity {
    private int selectedPercent = GuestDisplayProfile.DEFAULT_SCALE_PERCENT;
    private TextView status;
    private TextView guestGraphicsStatus;
    private Button guestGraphicsProbeButton;
    private TextView rendererServiceStatus;
    private SharedPreferences rendererPreferences;
    private final SharedPreferences.OnSharedPreferenceChangeListener rendererPreferenceListener =
            (preferences, key) -> {
                if (VirglRendererService.KEY_MESSAGE.equals(key)) runOnUiThread(this::updateRendererServiceStatus);
            };
    private Button probeButton;
    private TextView goldfishRendererStatus;
    private android.content.SharedPreferences goldfishRendererPreferences;
    private final SharedPreferences.OnSharedPreferenceChangeListener goldfishPreferenceListener =
            (preferences, key) -> {
                if (GoldfishRenderer.KEY_STATUS.equals(key)) updateGoldfishRendererStatus();
            };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle(R.string.display_settings);
        rendererPreferences = getSharedPreferences(VirglRendererService.PREFS, MODE_PRIVATE);

        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad, pad, pad);

        TextView heading = new TextView(this);
        heading.setText(R.string.display_resolution_title);
        heading.setTextSize(20);
        heading.setAccessibilityHeading(true);
        content.addView(heading);

        TextView explanation = new TextView(this);
        explanation.setText(R.string.display_settings_description);
        explanation.setPadding(0, pad / 2, 0, pad);
        content.addView(explanation);

        selectedPercent = GuestDisplayProfile.normaliseScalePercent(
                getSharedPreferences(GuestDisplayProfile.PREFERENCES, MODE_PRIVATE)
                        .getInt(GuestDisplayProfile.SCALE_KEY, GuestDisplayProfile.DEFAULT_SCALE_PERCENT));
        RadioGroup choices = new RadioGroup(this);
        choices.setOrientation(RadioGroup.VERTICAL);
        addChoice(choices, 50, R.string.display_option_performance);
        addChoice(choices, 67, R.string.display_option_balanced);
        addChoice(choices, 83, R.string.display_option_detail);
        addChoice(choices, 100, R.string.display_option_full);
        choices.setOnCheckedChangeListener((group, checkedId) -> {
            if (checkedId > 0) selectedPercent = checkedId;
        });
        choices.check(selectedPercent);
        content.addView(choices);

        Button save = new Button(this);
        save.setText(R.string.display_save);
        save.setOnClickListener(v -> saveSettings());
        content.addView(save, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView rendererHeading = new TextView(this);
        rendererHeading.setText(R.string.display_renderer_title);
        rendererHeading.setTextSize(20);
        rendererHeading.setAccessibilityHeading(true);
        rendererHeading.setPadding(0, pad, 0, pad / 2);
        content.addView(rendererHeading);

        TextView rendererStatus = new TextView(this);
        rendererStatus.setText(R.string.display_renderer_status);
        content.addView(rendererStatus);

        TextView goldfishHeading = new TextView(this);
        goldfishHeading.setText(R.string.display_goldfish_heading);
        goldfishHeading.setTextSize(20);
        goldfishHeading.setAccessibilityHeading(true);
        goldfishHeading.setPadding(0, pad, 0, pad / 2);
        content.addView(goldfishHeading);

        TextView goldfishExplanation = new TextView(this);
        goldfishExplanation.setText(R.string.display_goldfish_description);
        goldfishExplanation.setPadding(0, 0, 0, pad / 2);
        content.addView(goldfishExplanation);

        CheckBox goldfishToggle = new CheckBox(this);
        goldfishToggle.setText(R.string.display_goldfish_toggle);
        goldfishToggle.setContentDescription(getString(R.string.display_goldfish_toggle_accessibility));
        goldfishToggle.setChecked(GoldfishRenderer.isEnabled(this));
        goldfishToggle.setOnCheckedChangeListener((button, checked) -> {
            GoldfishRenderer.setEnabled(this, checked);
            goldfishRendererStatus.setText(checked
                    ? R.string.display_goldfish_restart_enabled
                    : R.string.display_goldfish_restart_disabled);
        });
        content.addView(goldfishToggle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        goldfishRendererStatus = new TextView(this);
        goldfishRendererStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        goldfishRendererStatus.setPadding(0, pad / 2, 0, pad / 2);
        content.addView(goldfishRendererStatus);
        updateGoldfishRendererStatus();

        TextView guestGraphicsHeading = new TextView(this);
        guestGraphicsHeading.setText(R.string.display_guest_graphics_heading);
        guestGraphicsHeading.setTextSize(20);
        guestGraphicsHeading.setAccessibilityHeading(true);
        guestGraphicsHeading.setPadding(0, pad, 0, pad / 2);
        content.addView(guestGraphicsHeading);

        TextView guestGraphicsExplanation = new TextView(this);
        guestGraphicsExplanation.setText(R.string.display_guest_graphics_description);
        content.addView(guestGraphicsExplanation);

        guestGraphicsProbeButton = new Button(this);
        guestGraphicsProbeButton.setText(R.string.display_guest_graphics_probe);
        guestGraphicsProbeButton.setOnClickListener(v -> inspectGuestGraphics());
        content.addView(guestGraphicsProbeButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        guestGraphicsStatus = new TextView(this);
        guestGraphicsStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        guestGraphicsStatus.setPadding(0, pad / 2, 0, pad / 2);
        content.addView(guestGraphicsStatus);

        TextView serviceExplanation = new TextView(this);
        serviceExplanation.setText(R.string.display_gpu_service_description);
        serviceExplanation.setPadding(0, pad / 2, 0, pad / 2);
        content.addView(serviceExplanation);

        Button startRenderer = new Button(this);
        startRenderer.setText(R.string.display_gpu_service_start);
        startRenderer.setOnClickListener(v -> startRendererService());
        content.addView(startRenderer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button stopRenderer = new Button(this);
        stopRenderer.setText(R.string.display_gpu_service_stop);
        stopRenderer.setOnClickListener(v -> stopRendererService());
        content.addView(stopRenderer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rendererServiceStatus = new TextView(this);
        rendererServiceStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        rendererServiceStatus.setPadding(0, pad / 2, 0, pad);
        content.addView(rendererServiceStatus);

        probeButton = new Button(this);
        probeButton.setText(R.string.display_gpu_probe);
        probeButton.setOnClickListener(v -> checkPhoneGpu());
        content.addView(probeButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(0, pad / 2, 0, 0);
        content.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(content);
        setContentView(scroll);
    }

    private void addChoice(RadioGroup group, int percent, int label) {
        RadioButton button = new RadioButton(this);
        button.setId(percent);
        button.setText(label);
        button.setAllCaps(false);
        group.addView(button, new RadioGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void saveSettings() {
        selectedPercent = GuestDisplayProfile.normaliseScalePercent(selectedPercent);
        getSharedPreferences(GuestDisplayProfile.PREFERENCES, MODE_PRIVATE).edit()
                .putInt(GuestDisplayProfile.SCALE_KEY, selectedPercent).apply();
        status.setText(R.string.display_saved);
    }

    @Override
    protected void onResume() {
        super.onResume();
        rendererPreferences.registerOnSharedPreferenceChangeListener(rendererPreferenceListener);
        goldfishRendererPreferences = getSharedPreferences(GoldfishRenderer.PREFERENCES, MODE_PRIVATE);
        goldfishRendererPreferences.registerOnSharedPreferenceChangeListener(goldfishPreferenceListener);
        updateRendererServiceStatus();
        updateGoldfishRendererStatus();
    }

    @Override
    protected void onPause() {
        rendererPreferences.unregisterOnSharedPreferenceChangeListener(rendererPreferenceListener);
        if (goldfishRendererPreferences != null) {
            goldfishRendererPreferences.unregisterOnSharedPreferenceChangeListener(goldfishPreferenceListener);
        }
        super.onPause();
    }

    private void updateGoldfishRendererStatus() {
        String message = GoldfishRenderer.status(this);
        if (message == null || message.isEmpty()) {
            goldfishRendererStatus.setText(GoldfishRenderer.isEnabled(this)
                    ? R.string.display_goldfish_restart_enabled
                    : R.string.display_goldfish_restart_disabled);
        } else {
            goldfishRendererStatus.setText(message);
        }
    }

    private void startRendererService() {
        startForegroundService(new android.content.Intent(this, VirglRendererService.class)
                .setAction(VirglRendererService.ACTION_START));
        rendererServiceStatus.setText(R.string.display_gpu_service_starting);
    }

    private void stopRendererService() {
        startService(new android.content.Intent(this, VirglRendererService.class)
                .setAction(VirglRendererService.ACTION_STOP));
        rendererServiceStatus.setText(R.string.display_gpu_service_stopped);
    }

    private void updateRendererServiceStatus() {
        String message = rendererPreferences.getString(VirglRendererService.KEY_MESSAGE, null);
        if (message == null) rendererServiceStatus.setText(R.string.display_gpu_service_stopped);
        else rendererServiceStatus.setText(message);
    }

    private void inspectGuestGraphics() {
        guestGraphicsProbeButton.setEnabled(false);
        guestGraphicsStatus.setText(R.string.display_guest_graphics_checking);
        new Thread(() -> {
            String report = GuestGraphicsDiagnostics.inspect(this);
            runOnUiThread(() -> {
                guestGraphicsProbeButton.setEnabled(true);
                guestGraphicsStatus.setText(report);
            });
        }, "GuestDroidGraphicsInspector").start();
    }

    private void checkPhoneGpu() {
        probeButton.setEnabled(false);
        status.setText(R.string.display_gpu_checking);
        new Thread(() -> {
            HostGpuProbe.Result result = HostGpuProbe.probe();
            runOnUiThread(() -> {
                probeButton.setEnabled(true);
                if (!result.available) {
                    status.setText(getString(R.string.display_gpu_unavailable, result.error));
                    return;
                }
                int classification = result.hardwareRenderer
                        ? R.string.display_gpu_hardware_path : R.string.display_gpu_software_path;
                String summary = getString(R.string.display_gpu_available,
                        result.vendor, result.renderer, result.version, getString(classification));
                String compatibility = result.goldfishHostRequirementsMet
                        ? getString(R.string.display_gpu_goldfish_ready)
                        : getString(R.string.display_gpu_goldfish_missing,
                                result.missingGoldfishRequirements);
                status.setText(summary + "\n" + compatibility);
            });
        }, "GuestDroidGpuProbe").start();
    }
}
