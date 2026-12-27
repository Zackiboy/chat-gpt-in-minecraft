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
    private static final String TOKEN = "change-this-local-token";
    private static volatile String lastResult = "Bridge starting";

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            String command;
            while ((command = COMMANDS.poll()) != null) execute(client, command);
        });
        Thread serverThread = new Thread(this::startServer, "ChatGPT-Controller-HTTP");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void startServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8765), 0);
            server.createContext("/status", exchange -> {
                if (!authorized(exchange)) { respond(exchange, 401, "Unauthorized"); return; }
                Minecraft mc = Minecraft.getInstance();
                String body = mc.player == null ? "{\\"inWorld\\":false}" :
                    String.format(Locale.ROOT,
                        "{\\"inWorld\\":true,\\"x\\":%.2f,\\"y\\":%.2f,\\"z\\":%.2f,\\"health\\":%.1f,\\"dimension\\":\\"%s\\"}",
                        mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                        mc.player.getHealth(), mc.level.dimension().location());
                respond(exchange, 200, body);
            });
            server.createContext("/command", exchange -> {
                if (!authorized(exchange)) { respond(exchange, 401, "Unauthorized"); return; }
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    respond(exchange, 405, "POST required"); return;
                }
                String command = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).trim();
                if (!command.matches("(forward|back|left|right|jump|stop)")) {
                    respond(exchange, 400, "Allowed: forward, back, left, right, jump, stop"); return;
                }
                COMMANDS.offer(command);
                respond(exchange, 202, "Queued: " + command);
            });
            server.start();
            lastResult = "Listening on 127.0.0.1:8765";
        } catch (IOException e) {
            lastResult = "Bridge failed: " + e.getMessage();
        }
    }

    private boolean authorized(HttpExchange exchange) {
        return TOKEN.equals(exchange.getRequestHeaders().getFirst("X-Controller-Token"));
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "null");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }

    private void execute(Minecraft mc, String command) {
        if (mc.player == null) return;
        Vec3 look = mc.player.getLookAngle();
        Vec3 flat = new Vec3(look.x, 0, look.z).normalize();
        Vec3 side = new Vec3(-flat.z, 0, flat.x);
        double speed = 0.12;
        switch (command) {
            case "forward" -> mc.player.setDeltaMovement(mc.player.getDeltaMovement().add(flat.scale(speed)));
            case "back" -> mc.player.setDeltaMovement(mc.player.getDeltaMovement().subtract(flat.scale(speed)));
            case "left" -> mc.player.setDeltaMovement(mc.player.getDeltaMovement().subtract(side.scale(speed)));
            case "right" -> mc.player.setDeltaMovement(mc.player.getDeltaMovement().add(side.scale(speed)));
            case "jump" -> { if (mc.player.onGround()) mc.player.jumpFromGround(); }
            case "stop" -> mc.player.setDeltaMovement(0, mc.player.getDeltaMovement().y, 0);
        }
    }
}
