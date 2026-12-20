package com.autoglass;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.lwjgl.glfw.GLFW;

public class AutoGlassClientMod implements ClientModInitializer {
    private static KeyBinding startKey;
    private static KeyBinding stopKey;
    private static boolean prevNum7Down = false;
    private static boolean prevNum9Down = false;

    private static final AutoGlassController CONTROLLER = new AutoGlassController();

    @Override
    public void onInitializeClient() {
        startKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autoglass.start",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_KP_7,
                KeyBinding.Category.MISC
        ));

        stopKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autoglass.stop",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_KP_9,
                KeyBinding.Category.MISC
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null) {
            if (CONTROLLER.isRunning()) {
                CONTROLLER.stop(client, false);
            }
            prevNum7Down = false;
            prevNum9Down = false;
            return;
        }

        boolean startPressed = false;
        while (startKey.wasPressed()) {
            startPressed = true;
        }

        boolean stopPressed = false;
        while (stopKey.wasPressed()) {
            stopPressed = true;
        }

        // Raw Numpad 7 / Numpad 9 polling so Stop works immediately even when a GUI is open
        boolean num7Down = InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_KP_7);
        boolean num9Down = InputUtil.isKeyPressed(client.getWindow(), GLFW.GLFW_KEY_KP_9);

        if (num7Down && !prevNum7Down) {
            startPressed = true;
        }
        if (num9Down && !prevNum9Down) {
            stopPressed = true;
        }
        prevNum7Down = num7Down;
        prevNum9Down = num9Down;

        if (stopPressed && CONTROLLER.isRunning()) {
            CONTROLLER.stop(client, true);
            return;
        }

        if (startPressed && !CONTROLLER.isRunning()) {
            CONTROLLER.start(client);
            return;
        }

        CONTROLLER.tick(client);
    }
}
