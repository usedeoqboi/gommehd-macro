package dev.ordersell;

import java.util.HashSet;
import java.util.Set;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import org.lwjgl.glfw.GLFW;

public class OrderSell implements ClientModInitializer {
    private enum State { IDLE, ORDERS, MY_ORDERS, COLLECT, SELL, DONE, PAUSE }

    private static final int DELAY = 4;      // ticks between actions
    private static final int TIMEOUT = 100;  // ticks before giving up

    private State state = State.IDLE;
    private int wait, age;
    private AbstractContainerScreen<?> screen;
    private final Set<Integer> before = new HashSet<>(); // inventory slots used before claiming
    private Item item;
    private int last, stable, fewest; // used to verify progress

    @Override
    public void onInitializeClient() {
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.ordersell.start", GLFW.GLFW_KEY_G,
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("ordersell", "main"))));
        // phone: type /ordersell in chat instead of pressing G
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) ->
                dispatcher.register(ClientCommands.literal("ordersell").executes(c -> {
                    toggle(Minecraft.getInstance());
                    return 1;
                })));
        ScreenEvents.AFTER_INIT.register((mc, s, w, h) -> {
            if (s instanceof AbstractContainerScreen<?> c) screen = c;
        });
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick()) toggle(mc);
            tick(mc);
        });
    }

    private void toggle(Minecraft mc) {
        if (mc.player == null) return;
        if (state != State.IDLE) { stop(mc, "Stopped"); return; }
        mc.player.connection.sendCommand("order");
        go(State.ORDERS);
    }

    private void tick(Minecraft mc) {
        LocalPlayer p = mc.player;
        if (state == State.IDLE) return;
        if (p == null) { state = State.IDLE; return; }
        if (++age > TIMEOUT && state != State.PAUSE) { stop(mc, "Timeout at " + state); return; }
        if (wait > 0) { wait--; return; }

        AbstractContainerMenu menu = p.containerMenu;
        String title = screen != null && screen.getMenu() == menu ? screen.getTitle().getString() : "";
        boolean mine = title.contains("Deine Bestellungen");

        switch (state) {
            case ORDERS -> {
                if (mine) { go(State.MY_ORDERS); return; }
                if (!title.contains("Bestellungen")) {
                    if (age % 40 == 0) p.connection.sendCommand("order"); // retry
                    return;
                }
                Slot s = find(p, "Deine Bestellungen", false);
                if (s != null) { click(mc, s, ContainerInput.PICKUP); wait = 20; } // retried until it opens
            }
            case MY_ORDERS -> {
                if (!mine) return;
                Slot s = find(p, "Klicke zum Einzusammeln", true);
                if (s == null) {
                    if (age > 60) { // nothing delivered yet: check again in 10 s
                        p.closeContainer();
                        go(State.PAUSE);
                        wait = 200;
                    }
                    return;
                }
                if (p.getInventory().getFreeSlot() < 0) { stop(mc, "Inventory full"); return; }
                last = 0;
                stable = 0;
                fewest = Integer.MAX_VALUE;
                before.clear();
                for (int i = 0; i < 36; i++)
                    if (!p.getInventory().getItem(i).isEmpty()) before.add(i);
                item = s.getItem().getItem();
                click(mc, s, ContainerInput.PICKUP);
                go(State.COLLECT);
                wait = 3;
            }
            case COLLECT -> {
                int count = 0;
                for (int i = 0; i < 36; i++) {
                    ItemStack st = p.getInventory().getItem(i);
                    if (!before.contains(i) && st.is(item)) count += st.getCount();
                }
                // continue only when items arrived and the amount stopped changing
                stable = count == last ? stable + 1 : 0;
                last = count;
                if (count == 0 && mine && age % 30 == 0) { // claim click got lost
                    Slot s = find(p, "Klicke zum Einzusammeln", true);
                    if (s != null && s.getItem().is(item)) click(mc, s, ContainerInput.PICKUP);
                }
                if (count == 0 || stable < 10) return;
                p.closeContainer();
                p.connection.sendCommand("sell");
                go(State.SELL);
                stable = 0;
            }
            case SELL -> {
                if (!title.contains("Verkaufen")) {
                    if (age % 30 == 0) p.connection.sendCommand("sell"); // retry
                    return;
                }
                Slot next = null;
                int left = 0;
                for (Slot s : menu.slots) {
                    int i = s.getContainerSlot();
                    if (s.container == p.getInventory() && i < 36 && !before.contains(i) && s.getItem().is(item)) {
                        next = s;
                        left++;
                    }
                }
                if (left < fewest) { fewest = left; age = 0; } // timeout only without progress
                if (next != null) {
                    stable = 0;
                    click(mc, next, ContainerInput.QUICK_MOVE);
                    wait = 3;
                    return;
                }
                boolean inSellArea = false;
                for (Slot s : menu.slots)
                    if (s.container != p.getInventory() && s.index < 36 && s.getItem().is(item)) inSellArea = true;
                if (!inSellArea || ++stable < 6) return;
                Slot ok = find(p, "Verkauf bestätigen", false);
                if (ok != null) { click(mc, ok, ContainerInput.PICKUP); go(State.DONE); wait = 15; }
            }
            case DONE -> {
                p.closeContainer();
                go(State.PAUSE);
                wait = 20;
            }
            case PAUSE -> {
                p.connection.sendCommand("order");
                go(State.ORDERS);
            }
            default -> { }
        }
    }

    /** Searches only the server menu, not the player inventory. */
    private Slot find(LocalPlayer p, String text, boolean lore) {
        for (Slot s : p.containerMenu.slots) {
            ItemStack stack = s.getItem();
            if (s.container == p.getInventory() || stack.isEmpty()) continue;
            if (!lore && stack.getHoverName().getString().contains(text)) return s;
            if (lore) {
                for (Component line : stack.getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines())
                    if (line.getString().contains(text)) return s;
            }
        }
        return null;
    }

    private void click(Minecraft mc, Slot s, ContainerInput type) {
        mc.gameMode.handleContainerInput(mc.player.containerMenu.containerId, s.index, 0, type, mc.player);
    }

    private void go(State next) {
        state = next;
        wait = DELAY;
        age = 0;
    }

    private void stop(Minecraft mc, String msg) {
        state = State.IDLE;
        mc.player.sendSystemMessage(Component.literal("[OrderSell] " + msg));
    }
}
