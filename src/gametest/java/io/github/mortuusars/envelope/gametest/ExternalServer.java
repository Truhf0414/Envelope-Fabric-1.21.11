package io.github.mortuusars.envelope.gametest;

import io.github.mortuusars.envelope.Config;
import io.github.mortuusars.envelope.Envelope;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.recipe.v1.FabricRecipeManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Port tests (1.21.11, phase 5): the client joins a dedicated server that runs in ANOTHER process
 * ({@code gradlew prodServer}), so nothing is shared between the two sides except the network connection.
 * The script that starts this (see _notes/tools/two_process_test.py) prepares the server over RCON and tells the
 * client what to expect through files in the client's run directory:
 * <ul>
 *     <li>the client joins and waits for the world</li>
 *     <li>writes how many mailing recipes it received, and their ids ({@code external_recipes.txt})</li>
 *     <li>writes {@code external_joined.txt}, then waits for {@code external_go.txt} (the script has by then placed a
 *     mailbox in front of the player), right clicks and expects the mailbox screen</li>
 *     <li>loses the connection while a pigeon and a charred pigeon (placed by the script) are in the world</li>
 * </ul>
 */
final class ExternalServer {
    private ExternalServer() {
    }

    static void run(ClientGameTestContext context, String address, Path results, List<String> problems) {
        List<String> lines = new ArrayList<>();
        try {
            Files.createDirectories(results);
            Files.deleteIfExists(results.resolve("external_go.txt"));
            Files.deleteIfExists(results.resolve("external_joined.txt"));

            context.runOnClient(client -> ConnectScreen.startConnecting(new TitleScreen(), client, ServerAddress.parseString(address),
                  new ServerData("Envelope port test", address, ServerData.Type.OTHER), false, null));
            context.waitFor(client -> client.level != null && client.player != null && client.screen == null, 60 * 20);
            context.waitTicks(40);
            lines.add("OK    joined " + address);

            List<String> ids = context.computeOnClient(client ->
                  ((FabricRecipeManager) client.level.recipeAccess()).getSynchronizedRecipes()
                        .getAllOfType(Envelope.RecipeTypes.MAILING.get()).stream()
                        .map(holder -> holder.id().identifier().toString()).sorted().toList());
            EnvelopeClientGameTest.write(results.resolve("external_recipes.txt"), ids);
            lines.add((ids.isEmpty() ? "FAIL  " : "OK    ") + "mailing recipes received from the server: " + ids.size());
            if (ids.isEmpty()) {
                problems.add("external server: no mailing recipes were received");
            }

            String name = context.computeOnClient(client -> client.player.getGameProfile().name());
            EnvelopeClientGameTest.write(results.resolve("external_joined.txt"), List.of(name));
            context.waitFor(client -> Files.exists(results.resolve("external_go.txt")), 60 * 20);
            context.waitTicks(20);

            context.getInput().pressKey(options -> options.keyUse);
            // A mailbox placed by command has no address yet, so depending on that the server answers with the
            // mailbox menu or with one of Envelope's address screens; either way it is an Envelope screen that only
            // opens when the server's packet arrives and is understood.
            context.waitFor(client -> client.screen != null
                  && client.screen.getClass().getName().startsWith("io.github.mortuusars.envelope.client.gui.screen."), 20 * 20);
            context.waitTicks(10);
            String screen = context.computeOnClient(client -> client.screen.getClass().getSimpleName());
            context.takeScreenshot("external_server_" + screen);
            lines.add("OK    right click on the mailbox opened " + screen + " (sent by the other process's server)");
            context.runOnClient(client -> {
                if (client.screen != null) client.screen.onClose();
            });
            context.waitTicks(10);

            for (String failure : context.computeOnClient(ExternalServer::tickBirdsAfterConnectionLoss)) {
                lines.add("FAIL  " + failure);
                problems.add("external server: " + failure);
            }
            lines.add("      (connection loss with pigeons in the world: checked)");
        } catch (Throwable e) {
            lines.add("FAIL  " + e);
            problems.add("external server: " + e);
        } finally {
            try {
                context.runOnClient(client -> {
                    if (client.level != null) client.disconnectFromWorld(net.minecraft.network.chat.Component.literal("test finished"));
                });
                context.waitTicks(20);
                // The gametest runner requires every test to end on the title screen
                context.setScreen(TitleScreen::new);
                context.waitTicks(5);
            } catch (Throwable ignored) {
            }
        }
        EnvelopeClientGameTest.write(results.resolve("external_server.txt"), lines);
    }

    /**
     * When the connection closes, Forge Config API Port unloads the synced server config from the network thread, while
     * the client world stays until the client notices. Entities ticked in between must not need the server config.
     * Only a server in another process shows this: in one process both sides share the config.
     */
    private static List<String> tickBirdsAfterConnectionLoss(Minecraft client) throws InterruptedException {
        List<Entity> birds = new ArrayList<>();
        for (EntityType<?> type : List.of(Envelope.EntityTypes.PIGEON.get(), Envelope.EntityTypes.CHARRED_PIGEON.get())) {
            int before = birds.size();
            client.level.entitiesForRendering().forEach(entity -> {
                if (entity.getType() == type && entity instanceof Mob mob && !mob.isNoAi()) birds.add(entity);
            });
            if (birds.size() == before) {
                return List.of("connection loss: no " + type + " with AI in the client world, nothing was tested");
            }
        }
        if (!Config.Server.SPEC.isLoaded()) {
            return List.of("connection loss: the server config was not loaded while connected");
        }

        client.getConnection().getConnection().disconnect(Component.literal("connection loss test"));
        for (int i = 0; i < 500 && Config.Server.SPEC.isLoaded(); i++) {
            Thread.sleep(10);
        }
        if (Config.Server.SPEC.isLoaded()) {
            return List.of("connection loss: the server config was not unloaded, nothing was tested");
        }

        List<String> failures = new ArrayList<>();
        for (Entity bird : birds) {
            try {
                client.level.guardEntityTick(client.level::tickNonPassenger, bird);
            } catch (Throwable e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                String where = java.util.Arrays.stream(cause.getStackTrace())
                      .filter(frame -> frame.getClassName().startsWith("io.github.mortuusars.envelope."))
                      .findFirst().map(StackTraceElement::toString).orElse("?");
                failures.add("connection loss: ticking " + bird.getType() + " threw " + cause + " at " + where);
            }
        }
        return failures;
    }
}
