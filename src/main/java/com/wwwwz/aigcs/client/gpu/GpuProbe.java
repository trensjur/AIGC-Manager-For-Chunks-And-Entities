package com.wwwwz.aigcs.client.gpu;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.lwjgl.opengl.GL11;
import org.slf4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;

/**
 * Detects the graphics adapters of the machine in the background.
 * <p>
 * Java itself cannot enumerate graphics devices, so on Windows the adapter
 * list is read from {@code Win32_VideoController} (WMI) once per process on a
 * daemon thread. Non-Windows systems report {@link State#UNSUPPORTED}; the
 * hardware acceleration page then explains that per-adapter selection is only
 * available on Windows.
 * <p>
 * The probe is intentionally independent of Minecraft (no level or render
 * thread access), which also keeps it testable outside the game.
 */
public final class GpuProbe {
    public enum State {
        IDLE,
        RUNNING,
        DONE,
        UNSUPPORTED,
        FAILED
    }

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String QUERY = "$ErrorActionPreference='SilentlyContinue'; "
            + "Get-CimInstance Win32_VideoController | "
            + "Select-Object Name,AdapterCompatibility,PNPDeviceID,AdapterRAM,Status | ConvertTo-Json -Compress";

    private static final AtomicInteger VERSION = new AtomicInteger();
    private static final Object LOCK = new Object();
    private static volatile State state = State.IDLE;
    private static volatile List<GpuAdapter> adapters = List.of();
    private static boolean started;

    private GpuProbe() {
    }

    /** Starts the detection once; safe to call from the client thread. */
    public static void ensureProbed() {
        synchronized (LOCK) {
            if (started) {
                return;
            }
            started = true;
            state = State.RUNNING;
        }
        Thread thread = new Thread(GpuProbe::probe, "m4cne-gpu-probe");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    public static State state() {
        return state;
    }

    public static List<GpuAdapter> adapters() {
        return adapters;
    }

    /** Real adapters that classify as dedicated GPUs. */
    public static List<GpuAdapter> discreteAdapters() {
        List<GpuAdapter> result = new ArrayList<>();
        for (GpuAdapter adapter : adapters) {
            if (adapter.discrete() && adapter.selectable()) {
                result.add(adapter);
            }
        }
        return result;
    }

    public static GpuAdapter findByKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        for (GpuAdapter adapter : adapters) {
            if (adapter.key().equalsIgnoreCase(key)) {
                return adapter;
            }
        }
        return null;
    }

    /** Incremented whenever the detection result changes (for page refreshes). */
    public static int version() {
        return VERSION.get();
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * Renderer string of the GL context the game currently uses. Must be called
     * from the render thread; returns a placeholder on failure.
     */
    public static String activeRenderer() {
        try {
            String renderer = GL11.glGetString(GL11.GL_RENDERER);
            return renderer == null || renderer.isBlank() ? "unknown" : renderer;
        } catch (Throwable throwable) {
            return "unknown";
        }
    }

    // ---------------------------------------------------------------- probing

    private static void probe() {
        if (!isWindows()) {
            state = State.UNSUPPORTED;
            VERSION.incrementAndGet();
            return;
        }
        try {
            List<GpuAdapter> found = queryWindows();
            adapters = List.copyOf(found);
            state = State.DONE;
        } catch (Exception exception) {
            LOGGER.warn("Could not enumerate graphics adapters", exception);
            state = State.FAILED;
        } finally {
            VERSION.incrementAndGet();
        }
    }

    private static List<GpuAdapter> queryWindows() throws Exception {
        ProcessBuilder builder = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive",
                "-ExecutionPolicy", "Bypass", "-Command", QUERY);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("GPU detection timed out");
        }
        String output;
        try (InputStream stream = process.getInputStream()) {
            output = readAll(stream);
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("GPU detection exited with " + process.exitValue());
        }
        String json = output.trim();
        if (json.isEmpty()) {
            return List.of();
        }
        JsonElement root = JsonParser.parseString(json);
        List<JsonObject> objects = new ArrayList<>();
        if (root.isJsonArray()) {
            JsonArray array = root.getAsJsonArray();
            for (JsonElement element : array) {
                if (element.isJsonObject()) {
                    objects.add(element.getAsJsonObject());
                }
            }
        } else if (root.isJsonObject()) {
            objects.add(root.getAsJsonObject());
        }
        Map<String, GpuAdapter> unique = new LinkedHashMap<>();
        for (JsonObject object : objects) {
            GpuAdapter adapter = parse(object);
            if (adapter != null) {
                unique.putIfAbsent(adapter.key(), adapter);
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static GpuAdapter parse(JsonObject object) {
        String name = string(object, "Name");
        String pnp = string(object, "PNPDeviceID");
        String status = string(object, "Status");
        if (name == null || name.isBlank() || (status != null && !"OK".equalsIgnoreCase(status))) {
            return null;
        }
        String upperPnp = pnp == null ? "" : pnp.toUpperCase(Locale.ROOT);
        String vendorId = pciPart(upperPnp, "VEN_");
        String deviceId = pciPart(upperPnp, "DEV_");
        String subSysId = pciPart(upperPnp, "SUBSYS_");
        if (subSysId != null && subSysId.length() > 4) {
            // Win32 gives the full 8 digit subsystem id; the preference token
            // uses it without leading zeros.
            subSysId = subSysId.replaceFirst("^0+", "");
            if (subSysId.isEmpty()) {
                subSysId = "0";
            }
        }
        boolean pci = upperPnp.startsWith("PCI\\") && vendorId != null && deviceId != null;
        String lower = name.toLowerCase(Locale.ROOT);
        boolean virtual = lower.contains("basic render") || lower.contains("remote") || lower.contains("virtual")
                || lower.contains("idd") || lower.contains("oray") || lower.contains("parsec")
                || lower.contains("sunshine") || "1414".equals(vendorId);
        boolean software = !pci || virtual;
        boolean discrete = !software && isDiscrete(vendorId, lower);
        long memory = 0L;
        JsonElement memoryElement = object.get("AdapterRAM");
        if (memoryElement != null && memoryElement.isJsonPrimitive()) {
            try {
                memory = memoryElement.getAsLong();
            } catch (RuntimeException ignored) {
                memory = 0L;
            }
        }
        return new GpuAdapter(name, vendorId, deviceId, subSysId, discrete, software, memory);
    }

    private static String string(JsonObject object, String key) {
        JsonElement element = object.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : null;
    }

    private static String pciPart(String pnp, String prefix) {
        int start = pnp.indexOf(prefix);
        if (start < 0) {
            return null;
        }
        int begin = start + prefix.length();
        int end = begin;
        while (end < pnp.length() && isHex(pnp.charAt(end))) {
            end++;
        }
        return end > begin ? pnp.substring(begin, end) : null;
    }

    private static boolean isHex(char character) {
        return (character >= '0' && character <= '9') || (character >= 'A' && character <= 'F');
    }

    /**
     * Heuristic classification of dedicated vs integrated GPUs. NVIDIA desktop
     * and laptop GPUs are always dedicated; Intel Arc and AMD RX / Pro cards are
     * dedicated, while Intel HD/UHD/Iris and AMD APU "Radeon Graphics" devices
     * are integrated.
     */
    private static boolean isDiscrete(String vendorId, String lowerName) {
        if ("10DE".equals(vendorId)) {
            return !lowerName.contains("tegra");
        }
        if ("8086".equals(vendorId)) {
            return lowerName.contains("arc");
        }
        if ("1002".equals(vendorId) || "1022".equals(vendorId)) {
            return lowerName.matches(".*\\brx\\b.*") || lowerName.contains("radeon pro")
                    || lowerName.contains("firepro") || lowerName.contains("instinct")
                    || lowerName.contains("radeon vii");
        }
        return false;
    }

    private static String readAll(InputStream stream) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = stream.read(chunk)) >= 0) {
            output.write(chunk, 0, read);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
