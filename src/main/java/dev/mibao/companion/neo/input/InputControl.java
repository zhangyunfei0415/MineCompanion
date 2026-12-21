package dev.mibao.companion.neo.input;

import dev.mibao.companion.LocalDialogue;
import dev.mibao.companion.VirtualInput;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import org.lwjgl.glfw.GLFW;

/** Client-thread ownership of bounded, game-local input. GLFW is only sampled. */
public final class InputControl {
    private static final long MAX_LEASE_MILLIS = 500;
    private static KeyMapping stopKey;
    private static Runnable onStop = () -> {};
    private static Predicate<Screen> managementScreen = screen -> false;
    private static LocalPlayer owner;
    private static ClientLevel level;
    private static long epoch;
    private static boolean watching;
    private static boolean physicallyFocused;
    private static Lease lease;
    private static Pointer pointer;
    private static Predicate<BlockPos> miningBoundary;
    private static IntPredicate textInput;
    private static String lastStopReason = "";

    private record Lease(long window, Screen screen, long expiresAt, Set<Integer> keys,
                         boolean backgroundFocus) {}

    private record Pointer(double x, double y, int width, int height, int buttons) {}

    private InputControl() {}

    public static void configure(KeyMapping key, Runnable stopped, Predicate<Screen> isManagementScreen) {
        stopKey = Objects.requireNonNull(key);
        onStop = Objects.requireNonNull(stopped);
        managementScreen = Objects.requireNonNull(isManagementScreen);
    }

    /** Called from the local UI. Each new authorization gets a fresh epoch. */
    public static boolean arm() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || !mc.isSameThread() || mc.player == null || mc.level == null
                || !mc.player.isAlive() || !focused(mc)) return false;
        if (isArmed()) return true;
        stop("session changed");
        owner = mc.player;
        level = mc.level;
        physicallyFocused = true;
        epoch++;
        return true;
    }

    public static long epoch() {
        return epoch;
    }

    public static boolean isArmed() {
        if (owner == null) return false;
        Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.isSameThread() && owner == mc.player && level != null
                && level == mc.level && owner.isAlive();
    }

    public static String lastStopReason() {
        return lastStopReason;
    }

    /** Must be called by an already authorized action on the client thread. */
    public static boolean beginLease(long expectedEpoch, Collection<Integer> keys,
                                     long durationMillis, boolean backgroundFocus) {
        if (!isArmed() || epoch != expectedEpoch || LocalDialogue.editing
                || durationMillis <= 0 || durationMillis > MAX_LEASE_MILLIS) return false;
        if (keys != null && keys.stream().anyMatch(k -> k == null || k < 0 || VirtualInput.modifierKey(k))) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.isPaused() || isManagementScreen(mc.gui.screen())) return false;
        boolean focused = focused(mc);
        if ((physicallyFocused && !focused) || (!focused && !backgroundFocus)) {
            stop("window lost focus");
            return false;
        }
        if (lease != null && !leaseActive(mc)) {
            stop("input lease ended");
            return false;
        }
        lease = new Lease(mc.getWindow().handle(), mc.gui.screen(),
                System.nanoTime() + durationMillis * 1_000_000L, Set.copyOf(keys), backgroundFocus);
        return true;
    }

    public static void endLease(long expectedEpoch) {
        if (isArmed() && epoch == expectedEpoch) clearInput();
    }

    public static boolean hasLease(long expectedEpoch) {
        return expectedEpoch == epoch && leaseActive(Minecraft.getInstance());
    }

    /** Watching is a local choice. It takes effect only while a lease is active. */
    public static boolean setWatching(boolean value) {
        if (!isArmed()) return false;
        if (watching == value) return true;
        if (value && (!leaseActive(Minecraft.getInstance()) || !focused(Minecraft.getInstance()))) {
            return false;
        }
        watching = value;
        if (value) KeyMapping.releaseAll();
        return true;
    }

    public static boolean setPointer(long expectedEpoch, double x, double y, int buttons) {
        Minecraft mc = Minecraft.getInstance();
        if (!leaseActive(mc) || epoch != expectedEpoch || mc.gui.screen() == null
                || !Double.isFinite(x) || !Double.isFinite(y) || (buttons & ~7) != 0) return false;
        int width = mc.getWindow().getGuiScaledWidth();
        int height = mc.getWindow().getGuiScaledHeight();
        if (x < 0 || x >= width || y < 0 || y >= height) return false;
        pointer = new Pointer(x, y, width, height, buttons);
        return true;
    }

    /** Optional local-dialogue consumer. A null consumer closes the text gate. */
    public static boolean setTextInput(long expectedEpoch, IntPredicate consumer) {
        if (!leaseActive(Minecraft.getInstance()) || epoch != expectedEpoch) return false;
        textInput = consumer;
        return true;
    }

    /** An expedition installs its loaded-area and block policy while its lease is active. */
    public static boolean setMiningBoundary(long expectedEpoch, Predicate<BlockPos> boundary) {
        if (!leaseActive(Minecraft.getInstance()) || epoch != expectedEpoch) return false;
        miningBoundary = boundary;
        return true;
    }

    public static void tick() {
        Minecraft mc = Minecraft.getInstance();
        if (owner == null) return;
        if (!isArmed()) {
            stop("world or player changed");
            return;
        }
        windowFocusChanged(focused(mc));
        if (lease != null && !leaseActive(mc)) stop("input lease ended");
    }

    public static void windowFocusChanged(boolean focused) {
        if (owner == null) return;
        if (physicallyFocused && !focused) {
            stop("window lost focus");
            return;
        }
        physicallyFocused = focused;
    }

    public static void disconnect() {
        stop("disconnected");
    }

    public static void stop(String reason) {
        boolean wasArmed = owner != null;
        owner = null;
        level = null;
        clearInput();
        physicallyFocused = false;
        if (wasArmed) {
            epoch++;
            lastStopReason = reason;
            onStop.run();
        }
    }

    private static void clearInput() {
        lease = null;
        pointer = null;
        textInput = null;
        miningBoundary = null;
        watching = false;
    }

    private static boolean focused(Minecraft mc) {
        return GLFW.glfwGetWindowAttrib(mc.getWindow().handle(), GLFW.GLFW_FOCUSED) == GLFW.GLFW_TRUE;
    }

    private static boolean isManagementScreen(Screen screen) {
        return screen != null && managementScreen.test(screen);
    }

    private static boolean leaseActive(Minecraft mc) {
        return lease != null && isArmed() && !LocalDialogue.editing
                && System.nanoTime() - lease.expiresAt() < 0
                && lease.window() == mc.getWindow().handle() && lease.screen() == mc.gui.screen()
                && !mc.isPaused() && !isManagementScreen(mc.gui.screen())
                && (focused(mc) || (!physicallyFocused && lease.backgroundFocus()));
    }

    public static int keyState(long window, int key) {
        if (key < 0 || VirtualInput.modifierKey(key) || VirtualInput.passthrough(window)) return -1;
        Minecraft mc = Minecraft.getInstance();
        if (!leaseActive(mc) || window != lease.window()) return -1;
        return lease.keys().contains(key) ? 1 : -1;
    }

    public static boolean backgroundFocus() {
        return leaseActive(Minecraft.getInstance()) && lease.backgroundFocus();
    }

    public static boolean keyboard(long window, int key, int scan, int action) {
        if (owner == null) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getWindow() == null || window != mc.getWindow().handle()) return false;
        if (stopKey != null && stopKey.matches(new net.minecraft.client.input.KeyEvent(key, scan, 0))
                && (mc.gui.screen() == null && !LocalDialogue.editing
                    || (key >= GLFW.GLFW_KEY_F1 && key <= GLFW.GLFW_KEY_F25))) {
            if (action == GLFW.GLFW_PRESS) stop("physical emergency stop");
            return true;
        }
        if (mc.gui.screen() != null || LocalDialogue.editing || !leaseActive(mc)) return false;
        if (action == GLFW.GLFW_PRESS && key == GLFW.GLFW_KEY_ESCAPE) {
            boolean consume = watching || textInput != null;
            stop("physical Escape");
            return consume;
        }
        if (watching || textInput != null) return true;
        if (action == GLFW.GLFW_PRESS && key >= GLFW.GLFW_KEY_SPACE && !VirtualInput.modifierKey(key)) {
            stop("physical keyboard input");
        }
        return false;
    }

    public static boolean character(long window, int codePoint) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gui.screen() != null || LocalDialogue.editing) return false;
        if (!leaseActive(mc) || window != lease.window()) return false;
        return textInput == null ? watching : textInput.test(codePoint);
    }

    public static boolean blockWorldMouse() {
        return leaseActive(Minecraft.getInstance()) && (watching || textInput != null);
    }

    public static boolean physicalMouse(long window) {
        Minecraft mc = Minecraft.getInstance();
        if (!leaseActive(mc) || window != lease.window()) return false;
        if (watching || textInput != null) return true;
        stop("physical mouse input");
        return false;
    }

    public static boolean physicalMouseButton(long window, int action) {
        // Let vanilla drain its physical button latches, even in watch mode.
        return action == GLFW.GLFW_PRESS && physicalMouse(window);
    }

    public static void physicalPointerMoved(long window, double distance) {
        Minecraft mc = Minecraft.getInstance();
        if (distance > 1 && leaseActive(mc) && window == lease.window() && !watching
                && (pointer != null || mc.gui.screen() == null)) {
            stop("physical mouse moved");
        }
    }

    private static boolean livePointer(Minecraft mc) {
        return pointer != null && leaseActive(mc)
                && pointer.width() == mc.getWindow().getGuiScaledWidth()
                && pointer.height() == mc.getWindow().getGuiScaledHeight();
    }

    public static boolean hasPointerOverride() {
        return livePointer(Minecraft.getInstance());
    }

    public static int pointerButtonState(int button) {
        Minecraft mc = Minecraft.getInstance();
        if (!livePointer(mc)) return -1;
        return (pointer.buttons() & (1 << button)) != 0 ? 1 : 0;
    }

    public static double mouseX(double real) {
        Minecraft mc = Minecraft.getInstance();
        return livePointer(mc) ? pointer.x() * mc.getWindow().getScreenWidth() / pointer.width() : real;
    }

    public static double mouseY(double real) {
        Minecraft mc = Minecraft.getInstance();
        return livePointer(mc) ? pointer.y() * mc.getWindow().getScreenHeight() / pointer.height() : real;
    }

    public static boolean mouseButton(boolean real, int button) {
        return livePointer(Minecraft.getInstance()) ? (pointer.buttons() & (1 << button)) != 0 : real;
    }

    public static boolean permitBreak(BlockPos pos) {
        if (miningBoundary == null || !leaseActive(Minecraft.getInstance())) return true;
        return level.hasChunkAt(pos) && !level.getBlockState(pos).hasBlockEntity() && miningBoundary.test(pos);
    }
}
