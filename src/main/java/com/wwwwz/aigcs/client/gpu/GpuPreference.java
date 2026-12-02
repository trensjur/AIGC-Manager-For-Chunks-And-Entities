package com.wwwwz.aigcs.client.gpu;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

/**
 * Writes the Windows per-application GPU preference for the running game.
 * <p>
 * A Java process cannot switch the GPU of an already created OpenGL context.
 * The operating system however supports a per executable preference
 * ({@code HKCU\Software\Microsoft\DirectX\UserGpuPreferences}) that the
 * graphics driver reads when the next process starts. This is exactly the
 * setting the Windows "Graphics settings" page uses:
 * <ul>
 * <li>{@code GpuPreference=2;} asks for the high performance GPU,</li>
 * <li>{@code SpecificAdapter=<VEN>&<DEV>&<SUBSYS>;GpuPreference=1073741824;}
 * pins one concrete adapter.</li>
 * </ul>
 * The preference therefore takes effect after a game restart and the final
 * choice always belongs to the operating system and the driver.
 */
public final class GpuPreference {
    public enum Status {
        APPLIED,
        UNSUPPORTED,
        NO_EXECUTABLE,
        FAILED
    }

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String KEY = "HKCU\\Software\\Microsoft\\DirectX\\UserGpuPreferences";
    /** Opaque "specific adapter" mode flag used by Windows. */
    private static final String SPECIFIC_MODE = "1073741824";

    private static volatile Status lastStatus;
    private static volatile String lastAdapter = "";

    private GpuPreference() {
    }

    /**
     * Applies the preference for the current executable.
     *
     * @param adapter concrete adapter, or {@code null} for "high performance"
     */
    public static Status apply(GpuAdapter adapter) {
        if (!GpuProbe.isWindows()) {
            return set(Status.UNSUPPORTED, adapter);
        }
        String executable = currentExecutable();
        if (executable == null || executable.isBlank()) {
            return set(Status.NO_EXECUTABLE, adapter);
        }
        String value = adapter != null && adapter.selectable()
                ? "SpecificAdapter=" + adapter.preferenceToken() + ";GpuPreference=" + SPECIFIC_MODE + ";"
                : "GpuPreference=2;";
        try {
            ProcessBuilder builder = new ProcessBuilder("reg", "add", KEY, "/v", executable, "/t", "REG_SZ",
                    "/d", value, "/f");
            builder.redirectErrorStream(true);
            Process process = builder.start();
            process.getInputStream().readAllBytes();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return set(Status.FAILED, adapter);
            }
            return set(process.exitValue() == 0 ? Status.APPLIED : Status.FAILED, adapter);
        } catch (IOException | InterruptedException exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn("Could not write the GPU preference", exception);
            return set(Status.FAILED, adapter);
        }
    }

    public static Status lastStatus() {
        return lastStatus;
    }

    public static String lastAdapterName() {
        return lastAdapter;
    }

    /** Path of the executable the OS associates with the running process. */
    public static String currentExecutable() {
        return ProcessHandle.current().info().command().orElse(null);
    }

    /** Reads the currently stored preference for testing and diagnostics. */
    public static String readPreference(String executable) {
        if (!GpuProbe.isWindows() || executable == null) {
            return null;
        }
        try {
            ProcessBuilder builder = new ProcessBuilder("reg", "query", KEY, "/v", executable);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes());
            process.waitFor(5, TimeUnit.SECONDS);
            for (String line : output.split("\\R")) {
                int index = line.indexOf("REG_SZ");
                if (index >= 0) {
                    return line.substring(index + "REG_SZ".length()).trim();
                }
            }
        } catch (IOException | InterruptedException exception) {
            if (exception instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        return null;
    }

    private static Status set(Status status, GpuAdapter adapter) {
        lastStatus = status;
        lastAdapter = adapter != null ? adapter.name() : "auto";
        return status;
    }
}
