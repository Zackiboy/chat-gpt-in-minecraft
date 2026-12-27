package dev.zackiboy.controller;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

public class ChatGPTControllerClient implements ClientModInitializer {
    private static final ConcurrentLinkedQueue<JsonObject> ACTIONS = new ConcurrentLinkedQueue<>();
    private static final String TOKEN = System.getProperty(
        "chatgptcontroller.token",
        "change-this-local-token"
    );
    private static final int MAX_REQUEST_BYTES = 16_384;
    private static final int MAX_HOLD_TICKS = 600;

    // HTTP requests are queued and executed only on the Minecraft client thread.
    private static volatile String statusJson = "{\"inWorld\":false}";
    private final Set<String> heldKeys = new HashSet<>();
    private int holdTicksRemaining;
    private BlockPos breakingPos;
    private Direction breakingFace;
    private int breakingTicksRemaining;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            tickHeldKeys(client);
            tickBlockBreaking(client);

            JsonObject action;
            while ((action = ACTIONS.poll()) != null) {
                executeAction(client, action);
            }

            updateStatus(client);
        });

        Thread serverThread = new Thread(this::startServer, "ChatGPT-Controller-HTTP");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void startServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8765), 0);
            server.createContext("/status", exchange -> {
                if (!authorized(exchange)) {
                    respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
                    return;
                }
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"GET required\"}");
                    return;
                }
                respond(exchange, 200, statusJson);
            });

            server.createContext("/action", exchange -> {
                if (!authorized(exchange)) {
                    respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
                    return;
                }
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"POST required\"}");
                    return;
                }

                try {
                    byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
                    if (body.length > MAX_REQUEST_BYTES) {
                        respond(exchange, 413, "{\"error\":\"Request too large\"}");
                        return;
                    }

                    JsonElement parsed = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
                    if (!parsed.isJsonObject()) {
                        respond(exchange, 400, "{\"error\":\"Expected a JSON object\"}");
                        return;
                    }

                    JsonObject payload = parsed.getAsJsonObject();
                    String action = stringValue(payload, "action", "");
                    if (!isSupportedAction(action)) {
                        respond(exchange, 400, "{\"error\":\"Unsupported action. See GET /help\"}");
                        return;
                    }

                    ACTIONS.offer(payload);
                    respond(exchange, 202, "{\"queued\":true,\"action\":\"" + jsonEscape(action) + "\"}");
                } catch (RuntimeException exception) {
                    respond(exchange, 400, "{\"error\":\"Invalid JSON or action parameters\"}");
                }
            });

            // Backwards-compatible endpoint for the first controller version.
            server.createContext("/command", exchange -> {
                if (!authorized(exchange)) {
                    respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
                    return;
                }
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"POST required\"}");
                    return;
                }

                String command = new String(
                    exchange.getRequestBody().readNBytes(128),
                    StandardCharsets.UTF_8
                ).trim().toLowerCase(Locale.ROOT);

                JsonObject payload = new JsonObject();
                if (Set.of("forward", "back", "left", "right").contains(command)) {
                    payload.addProperty("action", "move");
                    payload.addProperty("direction", command);
                    payload.addProperty("ticks", 1);
                } else if ("jump".equals(command)) {
                    payload.addProperty("action", "jump");
                } else if ("stop".equals(command)) {
                    payload.addProperty("action", "stop");
                } else {
                    respond(exchange, 400, "{\"error\":\"Use POST /action for the expanded action API\"}");
                    return;
                }
                ACTIONS.offer(payload);
                respond(exchange, 202, "{\"queued\":true}");
            });

            server.createContext("/help", exchange -> {
                if (!authorized(exchange)) {
                    respond(exchange, 401, "{\"error\":\"Unauthorized\"}");
                    return;
                }
                if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                    respond(exchange, 405, "{\"error\":\"GET required\"}");
                    return;
                }
                respond(exchange, 200,
                    "{\"actions\":[\"move\",\"stop\",\"jump\",\"sneak\",\"sprint\",\"look\",\"break\",\"place\",\"use_item\",\"interact\",\"drop\",\"swap_offhand\",\"inventory\",\"close_screen\",\"select_hotbar\",\"select_item\",\"click_slot\",\"craft\",\"chat\",\"command\"],"
                    + "\"examples\":["
                    + "{\"action\":\"move\",\"directions\":[\"forward\",\"left\"],\"ticks\":30},"
                    + "{\"action\":\"look\",\"yaw\":90,\"pitch\":10},"
                    + "{\"action\":\"break\",\"ticks\":80},"
                    + "{\"action\":\"place\",\"ticks\":1},"
                    + "{\"action\":\"select_hotbar\",\"slot\":1},"
                    + "{\"action\":\"select_item\",\"item\":\"minecraft:oak_planks\"},"
                    + "{\"action\":\"craft\"},"
                    + "{\"action\":\"command\",\"text\":\"time query daytime\"}"
                    + "]}");
            });

            server.start();
            System.out.println("[ChatGPT Controller] Local API listening at http://127.0.0.1:8765");
        } catch (IOException exception) {
            System.err.println("[ChatGPT Controller] Could not start local HTTP server: "
                + exception.getMessage());
        }
    }

    private boolean authorized(HttpExchange exchange) {
        return TOKEN.equals(exchange.getRequestHeaders().getFirst("X-Controller-Token"));
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private boolean isSupportedAction(String action) {
        return Set.of(
            "move", "stop", "jump", "sneak", "sprint", "look",
            "break", "place", "use_item", "interact", "drop", "swap_offhand",
            "inventory", "close_screen", "select_hotbar", "select_item",
            "click_slot", "craft", "chat", "command"
        ).contains(action);
    }

    private void tickBlockBreaking(Minecraft client) {
        if (breakingTicksRemaining <= 0 || breakingPos == null || client.gameMode == null) return;
        client.gameMode.continueDestroyBlock(breakingPos, breakingFace);
        breakingTicksRemaining--;
        if (breakingTicksRemaining == 0) {
            client.gameMode.stopDestroyBlock();
            breakingPos = null;
            breakingFace = null;
        }
    }

    private void startBlockBreaking(Minecraft client, int ticks) {
        releaseHeldKeys(client);
        if (client.gameMode == null || !(client.hitResult instanceof BlockHitResult hit)) return;
        breakingPos = hit.getBlockPos();
        breakingFace = hit.getDirection();
        breakingTicksRemaining = Math.max(1, Math.min(MAX_HOLD_TICKS, ticks));
        client.gameMode.startDestroyBlock(breakingPos, breakingFace);
    }

    private void tickHeldKeys(Minecraft client) {
        if (holdTicksRemaining > 0) {
            holdTicksRemaining--;
            if (holdTicksRemaining == 0) {
                releaseHeldKeys(client);
            }
        }
    }

    private void startHolding(Minecraft client, Set<String> keys, int ticks) {
        releaseHeldKeys(client);
        for (String key : keys) {
            setKey(client, key, true);
            heldKeys.add(key);
        }
        holdTicksRemaining = Math.max(1, Math.min(MAX_HOLD_TICKS, ticks));
    }

    private void releaseHeldKeys(Minecraft client) {
        if (breakingTicksRemaining > 0 && client.gameMode != null) {
            client.gameMode.stopDestroyBlock();
        }
        breakingTicksRemaining = 0;
        breakingPos = null;
        breakingFace = null;
        for (String key : heldKeys) {
            setKey(client, key, false);
        }
        heldKeys.clear();
        holdTicksRemaining = 0;
    }

    private void setKey(Minecraft client, String name, boolean down) {
        KeyMapping mapping = switch (name) {
            case "forward" -> client.options.keyUp;
            case "back" -> client.options.keyDown;
            case "left" -> client.options.keyLeft;
            case "right" -> client.options.keyRight;
            case "jump" -> client.options.keyJump;
            case "sneak" -> client.options.keyShift;
            case "sprint" -> client.options.keySprint;
            case "use" -> client.options.keyUse;
            case "drop" -> client.options.keyDrop;
            case "inventory" -> client.options.keyInventory;
            case "swap_offhand" -> client.options.keySwapOffhand;
            default -> null;
        };
        if (mapping != null) {
            mapping.setDown(down);
        }
    }

    private void executeAction(Minecraft client, JsonObject payload) {
        if (client.player == null || client.level == null) {
            return;
        }

        String action = stringValue(payload, "action", "");
        switch (action) {
            case "move" -> {
                Set<String> keys = new HashSet<>();
                addDirection(keys, stringValue(payload, "direction", ""));
                if (payload.has("directions") && payload.get("directions").isJsonArray()) {
                    for (JsonElement element : payload.getAsJsonArray("directions")) {
                        if (element.isJsonPrimitive()) addDirection(keys, element.getAsString());
                    }
                }
                if (booleanValue(payload, "sprint", false)) keys.add("sprint");
                if (booleanValue(payload, "sneak", false)) keys.add("sneak");
                if (booleanValue(payload, "jump", false)) keys.add("jump");
                if (keys.isEmpty()) {
                    releaseHeldKeys(client);
                } else {
                    startHolding(client, keys, intValue(payload, "ticks", 20));
                }
            }
            case "stop" -> releaseHeldKeys(client);
            case "jump" -> startHolding(client, Set.of("jump"), 1);
            case "sneak" -> startHolding(client,
                booleanValue(payload, "down", true) ? Set.of("sneak") : Set.of(), intValue(payload, "ticks", 20));
            case "sprint" -> startHolding(client,
                booleanValue(payload, "down", true) ? Set.of("sprint") : Set.of(), intValue(payload, "ticks", 20));
            case "break" -> startBlockBreaking(client, intValue(payload, "ticks", 40));
            case "place", "use_item", "interact" ->
                startHolding(client, Set.of("use"), intValue(payload, "ticks", 1));
            case "drop" -> {
                releaseHeldKeys(client);
                client.player.dropSelectedItem(false);
            }
            case "swap_offhand" -> startHolding(client, Set.of("swap_offhand"), 1);
            case "inventory" -> {
                releaseHeldKeys(client);
                if (client.screen == null) client.setScreen(new InventoryScreen(client.player));
                else client.setScreen(null);
            }
            case "close_screen" -> {
                releaseHeldKeys(client);
                client.player.closeContainer();
                client.setScreen(null);
            }
            case "look" -> {
                releaseHeldKeys(client);
                float yaw = floatValue(payload, "yaw", client.player.getYRot());
                float pitch = Math.max(-90.0f, Math.min(90.0f, floatValue(payload, "pitch", client.player.getXRot())));
                client.player.setYRot(yaw);
                client.player.setXRot(pitch);
            }
            case "select_hotbar" -> {
                int slot = intValue(payload, "slot", -1);
                if (slot >= 0 && slot <= 8) {
                    client.player.getInventory().setSelectedSlot(slot);
                }
            }
            case "select_item" -> selectItem(client, stringValue(payload, "item", ""));
            case "click_slot" -> clickSlot(client, payload);
            case "craft" -> {
                // Quick-move the current crafting result into the inventory.
                if (client.gameMode != null && client.player.containerMenu != null) {
                    client.gameMode.handleInventoryMouseClick(
                        client.player.containerMenu.containerId, 0, 0, ClickType.QUICK_MOVE, client.player
                    );
                }
            }
            case "chat" -> {
                String message = safeText(payload, "text", 256);
                if (!message.isBlank()) client.player.connection.sendChat(message);
            }
            case "command" -> {
                String command = safeText(payload, "text", 256).trim();
                if (command.startsWith("/")) command = command.substring(1);
                if (!command.isBlank() && !command.contains("\n") && !command.contains("\r")) {
                    client.player.connection.sendCommand(command);
                }
            }
            default -> {
                // Request validation rejects unknown action names before they reach this method.
            }
        }
    }

    private void addDirection(Set<String> keys, String direction) {
        if (Set.of("forward", "back", "left", "right").contains(direction)) {
            keys.add(direction);
        }
    }

    private void clickSlot(Minecraft client, JsonObject payload) {
        if (client.gameMode == null || client.player.containerMenu == null) return;

        int slot = intValue(payload, "slot", -1);
        int button = intValue(payload, "button", 0);
        if (slot < 0 || slot >= client.player.containerMenu.slots.size() || button < 0 || button > 2) return;

        ClickType type;
        try {
            type = ClickType.valueOf(stringValue(payload, "type", "PICKUP").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            return;
        }

        client.gameMode.handleInventoryMouseClick(
            client.player.containerMenu.containerId, slot, button, type, client.player
        );
    }

    private void selectItem(Minecraft client, String itemId) {
        if (itemId.isBlank()) return;
        var items = client.player.getInventory().getNonEquipmentItems();
        for (int slot = 0; slot < Math.min(9, items.size()); slot++) {
            ItemStack stack = items.get(slot);
            if (!stack.isEmpty()
                && itemId.equals(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())) {
                client.player.getInventory().setSelectedSlot(slot);
                return;
            }
        }
    }

    private void updateStatus(Minecraft client) {
        JsonObject root = new JsonObject();
        if (client.player == null || client.level == null) {
            root.addProperty("inWorld", false);
            statusJson = root.toString();
            return;
        }

        var player = client.player;
        root.addProperty("inWorld", true);
        root.addProperty("x", round(player.getX()));
        root.addProperty("y", round(player.getY()));
        root.addProperty("z", round(player.getZ()));
        root.addProperty("yaw", round(player.getYRot()));
        root.addProperty("pitch", round(player.getXRot()));
        root.addProperty("health", round(player.getHealth()));
        root.addProperty("food", player.getFoodData().getFoodLevel());
        root.addProperty("onGround", player.onGround());
        root.addProperty("dimension", client.level.dimension().toString());
        root.addProperty("selectedSlot", player.getInventory().getSelectedSlot());

        ItemStack hand = player.getMainHandItem();
        root.addProperty("mainHand", hand.isEmpty()
            ? "minecraft:air"
            : BuiltInRegistries.ITEM.getKey(hand.getItem()).toString());
        root.addProperty("mainHandCount", hand.getCount());

        JsonArray inventory = new JsonArray();
        var stacks = player.getInventory().getNonEquipmentItems();
        for (int i = 0; i < stacks.size(); i++) {
            ItemStack stack = stacks.get(i);
            if (!stack.isEmpty()) {
                JsonObject item = new JsonObject();
                item.addProperty("slot", i);
                item.addProperty("item", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                item.addProperty("count", stack.getCount());
                inventory.add(item);
            }
        }
        root.add("inventory", inventory);

        if (client.hitResult instanceof BlockHitResult blockHit) {
            BlockPos pos = blockHit.getBlockPos();
            BlockState state = client.level.getBlockState(pos);
            JsonObject target = new JsonObject();
            target.addProperty("x", pos.getX());
            target.addProperty("y", pos.getY());
            target.addProperty("z", pos.getZ());
            target.addProperty("block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
            root.add("targetBlock", target);
        }

        statusJson = root.toString();
    }

    private double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private String stringValue(JsonObject object, String key, String fallback) {
        try {
            return object.has(key) && !object.get(key).isJsonNull()
                ? object.get(key).getAsString()
                : fallback;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private String safeText(JsonObject object, String key, int maxLength) {
        String value = stringValue(object, key, "");
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    private int intValue(JsonObject object, String key, int fallback) {
        try {
            return object.has(key) ? object.get(key).getAsInt() : fallback;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private float floatValue(JsonObject object, String key, float fallback) {
        try {
            return object.has(key) ? object.get(key).getAsFloat() : fallback;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private boolean booleanValue(JsonObject object, String key, boolean fallback) {
        try {
            return object.has(key) ? object.get(key).getAsBoolean() : fallback;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
