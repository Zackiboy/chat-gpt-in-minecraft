package dev.zackiboy.controller;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;

public class ChatGPTControllerClient implements ClientModInitializer {
    private static final ConcurrentLinkedQueue<String> COMMANDS = new ConcurrentLinkedQueue<>();
    private static final String TOKEN = System.getProperty(
        "chatgptcontroller.token",
        "change-this-local-token"
    );

    // Written only on the Minecraft client tick; read by the HTTP server thread.
    private static volatile String statusJson = "{\"inWorld\":false}";

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            updateStatus(client);

            String command;
            while ((command = COMMANDS.poll()) != null) {
                execute(client, command);
            }
        });

        Thread serverThread = new Thread(this::startServer, "ChatGPT-Controller-HTTP");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void updateStatus(Minecraft client) {
        if (client.player == null || client.level == null) {
            statusJson = "{\"inWorld\":false}";
            return;
        }

        String dimension = client.level.dimension().location().toString();
        statusJson = String.format(
            Locale.ROOT,
            "{\"inWorld\":true,\"x\":%.2f,\"y\":%.2f,\"z\":%.2f,\"health\":%.1f,\"dimension\":\"%s\"}",
            client.player.getX(),
            client.player.getY(),
            client.player.getZ(),
            client.player.getHealth(),
            jsonEscape(dimension)
        );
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
                    exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8
                ).trim();

                if (!command.matches("(forward|back|left|right|jump|stop)")) {
                    respond(exchange, 400,
                        "{\"error\":\"Allowed commands: forward, back, left, right, jump, stop\"}");
                    return;
                }

                COMMANDS.offer(command);
                respond(exchange, 202, "{\"queued\":\"" + command + "\"}");
            });

            server.start();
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

    private String jsonEscape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void execute(Minecraft client, String command) {
        if (client.player == null) {
            return;
        }

        Vec3 look = client.player.getLookAngle();
        Vec3 flatLook = new Vec3(look.x, 0.0, look.z);
        if (flatLook.lengthSqr() > 1.0E-6) {
            flatLook = flatLook.normalize();
        }
        Vec3 side = new Vec3(-flatLook.z, 0.0, flatLook.x);
        double speed = 0.12;

        switch (command) {
            case "forward" ->
                client.player.setDeltaMovement(client.player.getDeltaMovement().add(flatLook.scale(speed)));
            case "back" ->
                client.player.setDeltaMovement(client.player.getDeltaMovement().subtract(flatLook.scale(speed)));
            case "left" ->
                client.player.setDeltaMovement(client.player.getDeltaMovement().subtract(side.scale(speed)));
            case "right" ->
                client.player.setDeltaMovement(client.player.getDeltaMovement().add(side.scale(speed)));
            case "jump" -> {
                if (client.player.onGround()) {
                    client.player.jumpFromGround();
                }
            }
            case "stop" -> client.player.setDeltaMovement(
                0.0,
                client.player.getDeltaMovement().y,
                0.0
            );
            default -> {
                // Commands are validated by the HTTP endpoint before being queued.
            }
        }
    }
}
