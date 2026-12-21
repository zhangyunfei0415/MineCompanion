package dev.mibao.companion.neo.input;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import dev.mibao.companion.LocalDialogue;
import java.util.List;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;

class InputHooksTest {
    @Test
    void vanillaInputAndMiningTargetsMatchThePinnedClientApi() throws ReflectiveOperationException {
        signature(InputConstants.class, boolean.class, "isKeyDown", Window.class, int.class);
        signature(Minecraft.class, boolean.class, "isWindowActive");
        signature(Window.class, void.class, "onFocus", long.class, boolean.class);
        signature(KeyboardHandler.class, void.class, "keyPress",
                long.class, int.class, KeyEvent.class);
        signature(KeyboardHandler.class, void.class, "charTyped", long.class, CharacterEvent.class);
        for (String axis : new String[] {"xpos", "ypos"}) {
            signature(MouseHandler.class, double.class, axis);
            assertEquals(double.class, MouseHandler.class.getDeclaredField(axis).getType());
        }
        for (String button : new String[] {"isLeftPressed", "isRightPressed", "isMiddlePressed"}) {
            signature(MouseHandler.class, boolean.class, button);
        }
        signature(MouseHandler.class, void.class, "turnPlayer", double.class);
        signature(MouseHandler.class, void.class, "onButton", long.class, MouseButtonInfo.class, int.class);
        signature(MouseHandler.class, void.class, "onScroll", long.class, double.class, double.class);
        signature(MouseHandler.class, void.class, "onMove", long.class, double.class, double.class);
        signature(MultiPlayerGameMode.class, boolean.class, "startDestroyBlock", BlockPos.class, Direction.class);
        signature(MultiPlayerGameMode.class, boolean.class, "continueDestroyBlock", BlockPos.class, Direction.class);
    }

    @Test
    void inputRemainsVanillaWithoutAnAuthorizedClient() {
        InputControl.disconnect();
        assertFalse(InputControl.arm());
        assertFalse(InputControl.isArmed());
        assertFalse(InputControl.hasLease(InputControl.epoch()));
        assertEquals(-1, InputControl.keyState(17L, GLFW.GLFW_KEY_W));
        assertFalse(InputControl.backgroundFocus());
        assertFalse(InputControl.keyboard(17L, GLFW.GLFW_KEY_F9, 0, GLFW.GLFW_PRESS));
        assertFalse(InputControl.character(17L, 'a'));
        assertFalse(InputControl.blockWorldMouse());
        assertFalse(InputControl.physicalMouseButton(17L, GLFW.GLFW_PRESS));
        assertEquals(3.0, InputControl.mouseX(3.0));
        assertEquals(4.0, InputControl.mouseY(4.0));
        assertTrue(InputControl.mouseButton(true, 0));
        assertFalse(InputControl.mouseButton(false, 1));
        assertTrue(InputControl.permitBreak(BlockPos.ZERO));
        assertEquals(-1, InputControl.keyState(17L, GLFW.GLFW_KEY_UNKNOWN));
        assertEquals(-1, InputControl.keyState(17L, GLFW.GLFW_KEY_LEFT_SHIFT));
        assertEquals(-1, InputControl.keyState(17L, GLFW.GLFW_KEY_RIGHT_SUPER));
        assertFalse(InputControl.beginLease(InputControl.epoch(), List.of(GLFW.GLFW_KEY_LEFT_SHIFT), 100L, false));
        boolean prev = LocalDialogue.editing;
        try {
            LocalDialogue.editing = true;
            assertFalse(InputControl.character(17L, 'a'));
        } finally {
            LocalDialogue.editing = prev;
        }
    }

    private static void signature(Class<?> target, Class<?> returns, String name, Class<?>... arguments)
            throws ReflectiveOperationException {
        assertEquals(returns, target.getDeclaredMethod(name, arguments).getReturnType());
    }
}
