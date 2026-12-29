package io.github.aaron_gh.guestdroid;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Read-only inventory of guest EGL/GLES files and graphics boot properties. */
final class GuestGraphicsDiagnostics {
    private static final String[] PROPERTY_FILES = {
            "system/build.prop", "vendor/build.prop", "product/build.prop"
    };
    private static final String[] PROPERTY_KEYS = {
            "ro.build.id", "ro.build.display.id", "ro.build.fingerprint",
            "ro.build.version.release", "ro.build.version.sdk", "ro.build.version.incremental",
            "ro.build.date.utc", "ro.product.cpu.abi", "ro.product.cpu.abilist",
            "ro.hardware", "ro.hardware.egl", "ro.hardware.gralloc", "ro.opengles.version",
            "ro.kernel.qemu", "ro.kernel.qemu.gltransport", "ro.boot.hardware.gltransport"
    };
    private static final String[] GRAPHICS_FILES = {
            "system/lib/egl/libEGL_emulation.so",
            "system/lib64/egl/libEGL_emulation.so",
            "vendor/lib/egl/libEGL_emulation.so",
            "vendor/lib64/egl/libEGL_emulation.so",
            "system/lib/egl/libGLESv1_CM_emulation.so",
            "system/lib64/egl/libGLESv1_CM_emulation.so",
            "vendor/lib/egl/libGLESv1_CM_emulation.so",
            "vendor/lib64/egl/libGLESv1_CM_emulation.so",
            "system/lib/egl/libGLESv2_emulation.so",
            "system/lib64/egl/libGLESv2_emulation.so",
            "vendor/lib/egl/libGLESv2_emulation.so",
            "vendor/lib64/egl/libGLESv2_emulation.so",
            "system/lib/libGLESv2_enc.so",
            "system/lib64/libGLESv2_enc.so",
            "vendor/lib/libGLESv2_enc.so",
            "vendor/lib64/libGLESv2_enc.so",
            "system/lib/egl/libGLESv2_enc.so",
            "system/lib64/egl/libGLESv2_enc.so",
            "vendor/lib/egl/libGLESv2_enc.so",
            "vendor/lib64/egl/libGLESv2_enc.so",
            "system/lib/libGLESv1_enc.so",
            "system/lib64/libGLESv1_enc.so",
            "system/lib/egl/libGLESv1_enc.so",
            "system/lib64/egl/libGLESv1_enc.so",
            "vendor/lib/egl/libGLESv1_enc.so",
            "vendor/lib64/egl/libGLESv1_enc.so",
            "system/lib/lib_renderControl_enc.so",
            "system/lib64/lib_renderControl_enc.so",
            "system/lib/egl/lib_renderControl_enc.so",
            "system/lib64/egl/lib_renderControl_enc.so",
            "vendor/lib/lib_renderControl_enc.so",
            "vendor/lib64/lib_renderControl_enc.so",
            "vendor/lib/egl/lib_renderControl_enc.so",
            "vendor/lib64/egl/lib_renderControl_enc.so",
            "system/lib/egl/libGLES_android.so",
            "system/lib64/egl/libGLES_android.so",
            "vendor/lib/egl/libGLES_android.so",
            "vendor/lib64/egl/libGLES_android.so",
            "system/lib/libOpenglSystemCommon.so",
            "system/lib64/libOpenglSystemCommon.so",
            "system/lib/egl/libOpenglSystemCommon.so",
            "system/lib64/egl/libOpenglSystemCommon.so",
            "system/lib/hw/gralloc.goldfish.so",
            "system/lib64/hw/gralloc.goldfish.so",
            "vendor/lib/hw/gralloc.goldfish.so",
            "vendor/lib64/hw/gralloc.goldfish.so",
            "system/lib/hw/gralloc.ranchu.so",
            "system/lib64/hw/gralloc.ranchu.so",
            "vendor/lib/hw/gralloc.ranchu.so",
            "vendor/lib64/hw/gralloc.ranchu.so"
    };

    private static final String[] CORE_GOLDFISH_LIBRARIES = {
            "system/lib64/libOpenglSystemCommon.so",
            "system/lib64/egl/libEGL_emulation.so",
            "system/lib64/egl/libGLESv2_emulation.so",
            "system/lib64/libGLESv2_enc.so",
            "system/lib64/lib_renderControl_enc.so"
    };

    private GuestGraphicsDiagnostics() {
    }

    static String inspect(Context context) {
        File root = GuestService.rootfs(context);
        if (root == null || !root.isDirectory()) {
            return "No installed Android guest is selected. Install or select an Android version in Android Versions first.";
        }

        StringBuilder report = new StringBuilder();
        report.append("Guest: ").append(root.getParentFile() != null
                ? root.getParentFile().getName() : root.getName()).append('\n');

        Properties properties = new Properties();
        List<String> loaded = new ArrayList<>();
        for (String relative : PROPERTY_FILES) {
            File file = new File(root, relative);
            if (!file.isFile()) continue;
            try (FileInputStream input = new FileInputStream(file)) {
                Properties part = new Properties();
                part.load(input);
                for (String key : PROPERTY_KEYS) {
                    if (!properties.containsKey(key) && part.containsKey(key)) {
                        properties.setProperty(key, part.getProperty(key));
                    }
                }
                loaded.add(relative);
            } catch (IOException e) {
                report.append("Could not read ").append(relative).append(": ")
                        .append(e.getMessage()).append('\n');
            }
        }

        report.append("Build properties read: ");
        report.append(loaded.isEmpty() ? "none" : join(loaded)).append('\n');
        for (String key : PROPERTY_KEYS) {
            String value = properties.getProperty(key);
            if (value != null && !value.trim().isEmpty()) {
                report.append(key).append(": ").append(value.trim()).append('\n');
            }
        }

        File commandLine = new File(root, ".gd/cmdline");
        String cmdline = readSmallText(commandLine, 4096);
        if (cmdline != null) {
            report.append("Guest boot graphics settings: ").append(cmdline.trim()).append('\n');
            if (cmdline.contains("qemu.gles=0")) {
                report.append("Current selection: software GLES rendering (qemu.gles=0).\n");
            } else if (cmdline.contains("qemu.gles=1")) {
                report.append("Current selection: emulator GLES path requested (qemu.gles=1).\n");
            } else {
                report.append("No explicit qemu.gles setting was found in the guest command line.\n");
            }
        } else {
            report.append("Guest graphics command line: not found.\n");
        }

        List<String> found = new ArrayList<>();
        for (String relative : GRAPHICS_FILES) {
            if (new File(root, relative).isFile()) found.add(relative);
        }
        report.append("Core Goldfish library fingerprints:\n");
        boolean fingerprintFound = false;
        for (String relative : CORE_GOLDFISH_LIBRARIES) {
            File library = new File(root, relative);
            if (!library.isFile()) continue;
            fingerprintFound = true;
            report.append(relative).append(" | ").append(library.length())
                    .append(" bytes | SHA-256 ").append(sha256(library)).append('\n');
        }
        if (!fingerprintFound) {
            report.append("No 64-bit core Goldfish library was found in the expected paths.\n");
        }

        report.append("Graphics libraries found (").append(found.size()).append("): ");
        report.append(found.isEmpty() ? "none in the standard locations" : join(found)).append('\n');

        // Android's EGL loader uses an ABI-specific library directory. Check the 64-bit
        // locations first because GuestDroid currently installs arm64-only guest images.
        // Keep the 32-bit locations as diagnostics for mixed-ABI images and older layouts.
        String[] eglConfigPaths = {
                "system/lib64/egl/egl.cfg",
                "vendor/lib64/egl/egl.cfg",
                "product/lib64/egl/egl.cfg",
                "system/lib/egl/egl.cfg",
                "vendor/lib/egl/egl.cfg",
                "product/lib/egl/egl.cfg"
        };
        List<String> eglConfigs = new ArrayList<>();
        for (String relative : eglConfigPaths) {
            String config = readSmallText(new File(root, relative), 2048);
            if (config != null) {
                eglConfigs.add(relative + ": " + config.trim().replace('\n', ';'));
            }
        }
        if (eglConfigs.isEmpty()) {
            report.append("EGL configuration file: not found in the checked 64-bit or 32-bit AOSP locations.\n");
        } else {
            for (String config : eglConfigs) {
                report.append("EGL configuration (").append(config).append(")\n");
            }
        }
        boolean goldfishEgl = containsSuffix(found, "libEGL_emulation.so");
        boolean goldfishGles = containsSuffix(found, "libGLESv2_emulation.so")
                && containsSuffix(found, "libGLESv2_enc.so");
        boolean renderControl = containsSuffix(found, "lib_renderControl_enc.so");
        if (goldfishEgl && goldfishGles && renderControl) {
            report.append("Assessment: Goldfish guest EGL/GLES encoder libraries appear to be present. ")
                    .append("The next step is to match their Goldfish transport and host decoder revision. ")
                    .append("The qemu_pipe opengles handshake applies only to the pipe route; the TCP route has its own stream setup. GuestDroid's current qemu_pipe FIFO implements neither graphics transport.\n");
        } else if (goldfishEgl || goldfishGles || renderControl) {
            report.append("Assessment: some Goldfish graphics components are present, but the standard ")
                    .append("EGL/GLES encoder set appears incomplete. More compatibility inspection is needed.\n");
        } else {
            report.append("Assessment: no standard Goldfish EGL/GLES encoder set was found in these locations. ")
                    .append("A separate guest-side Mesa virpipe build may be needed for VirGL.\n");
        }

        report.append("This report is read-only. It did not change the guest files or graphics settings.");
        return report.toString();
    }

    private static String readSmallText(File file, int limit) {
        if (file == null || !file.isFile()) return null;
        StringBuilder text = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            char[] buffer = new char[512];
            int n;
            while ((n = reader.read(buffer)) > 0 && text.length() < limit) {
                text.append(buffer, 0, Math.min(n, limit - text.length()));
            }
            return text.toString();
        } catch (IOException e) {
            return null;
        }
    }

    private static String sha256(File file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[16 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, count);
                }
            }
            char[] digits = "0123456789abcdef".toCharArray();
            byte[] hash = digest.digest();
            StringBuilder result = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                result.append(digits[(value >>> 4) & 0x0f]);
                result.append(digits[value & 0x0f]);
            }
            return result.toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            return "unavailable (" + e.getClass().getSimpleName() + ")";
        }
    }

    private static boolean containsSuffix(List<String> files, String name) {
        for (String path : files) if (path.endsWith("/" + name)) return true;
        return false;
    }

    private static String join(List<String> values) {
        StringBuilder joined = new StringBuilder();
        for (String value : values) {
            if (joined.length() > 0) joined.append(", ");
            joined.append(value);
        }
        return joined.toString();
    }
}
