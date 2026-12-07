package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.core.PlayerTrail;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * What each player did in the last few minutes, for the incident when they crash, disconnect or send a bug report:
 * blocks placed and broken, blocks and entities used, items used, dropped and crafted, containers opened, entities
 * attacked, commands (in full, except those whose arguments hold passwords or private messages), chat messages
 * (only that one was sent, never the text), dimension changes, deaths and respawns. Only what the server sees anyway; it
 * runs on the server thread and only adds a short line to the player's trail. Off when actionLogMinutes is 0.
 */
public final class ActionWatch {
    private final Function<UUID, PlayerTrail> trails;
    private final LongSupplier keepMs;

    public ActionWatch(Function<UUID, PlayerTrail> trails, LongSupplier keepMs) {
        this.trails = trails;
        this.keepMs = keepMs;
    }

    private void add(Object who, String text) {
        if (!(who instanceof ServerPlayer p)) return;
        long keep = keepMs.getAsLong();
        if (keep <= 0) return;
        PlayerTrail t = trails.apply(p.getUUID());
        if (t != null) t.addAction(System.currentTimeMillis(), text, keep);
    }

    private static String at(BlockPos p) {
        return " at " + p.getX() + ", " + p.getY() + ", " + p.getZ();
    }

    private static String block(BlockState s) {
        return BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString();
    }

    private static String item(ItemStack s) {
        return BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
    }

    private static String entity(Entity e) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
    }

    // results as they really happened: a cancelled event (protection mods, spawn protection) is not recorded
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onPlace(BlockEvent.EntityPlaceEvent e) {
        if (!e.isCanceled()) add(e.getEntity(), "placed " + block(e.getPlacedBlock()) + at(e.getPos()));
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onBreak(BlockEvent.BreakEvent e) {
        if (!e.isCanceled()) add(e.getPlayer(), "broke " + block(e.getState()) + at(e.getPos()));
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onUseBlock(PlayerInteractEvent.RightClickBlock e) {
        if (e.isCanceled() || e.getLevel().isClientSide()) return;
        ItemStack held = e.getItemStack();
        if (e.getHand() != InteractionHand.MAIN_HAND && held.isEmpty()) return;   // the empty off hand is asked too
        String with = held.isEmpty() ? "" : " with " + item(held);
        add(e.getEntity(), "used " + block(e.getLevel().getBlockState(e.getPos())) + at(e.getPos()) + with);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onUseItem(PlayerInteractEvent.RightClickItem e) {
        if (!e.isCanceled() && !e.getLevel().isClientSide() && !e.getItemStack().isEmpty())
            add(e.getEntity(), "used " + item(e.getItemStack()));
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onUseEntity(PlayerInteractEvent.EntityInteract e) {
        if (e.isCanceled() || e.getLevel().isClientSide() || e.getHand() != InteractionHand.MAIN_HAND) return;
        add(e.getEntity(), "used " + entity(e.getTarget()) + (e.getItemStack().isEmpty() ? "" : " with " + item(e.getItemStack())));
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onAttack(AttackEntityEvent e) {
        if (!e.isCanceled()) add(e.getEntity(), "attacked " + entity(e.getTarget()));
    }

    @SubscribeEvent
    public void onOpen(PlayerContainerEvent.Open e) {
        add(e.getEntity(), "opened " + menu(e.getContainer()));
    }

    @SubscribeEvent
    public void onClose(PlayerContainerEvent.Close e) {
        add(e.getEntity(), "closed " + menu(e.getContainer()));
    }

    private static String menu(AbstractContainerMenu m) {
        try {
            var key = BuiltInRegistries.MENU.getKey(m.getType());
            if (key != null) return key.toString();
        } catch (UnsupportedOperationException ignored) {
            // the player's own inventory has no menu type
        }
        return "inventory";
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onToss(ItemTossEvent e) {
        if (!e.isCanceled()) add(e.getPlayer(), "dropped " + item(e.getEntity().getItem()) + " x" + e.getEntity().getItem().getCount());
    }

    @SubscribeEvent
    public void onCraft(PlayerEvent.ItemCraftedEvent e) {
        add(e.getEntity(), "crafted " + item(e.getCrafting()) + " x" + e.getCrafting().getCount());
    }

    /** Commands whose arguments are private (messages, passwords): only their name is kept. */
    private static final java.util.Set<String> PRIVATE_COMMANDS = java.util.Set.of(
            "msg", "tell", "w", "whisper", "r", "reply", "m", "pm", "dm", "me", "say", "teammsg", "tm", "mail",
            "login", "l", "log", "register", "reg", "changepassword", "changepass", "cp", "password", "pw", "passwd",
            "unregister", "auth", "2fa", "totp", "email", "setemail", "recover");

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onCommand(CommandEvent e) {
        if (e.isCanceled()) return;
        var src = e.getParseResults().getContext().getSource();
        String cmd = e.getParseResults().getReader().getString().strip();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        int sp = cmd.indexOf(' ');
        String name = sp < 0 ? cmd : cmd.substring(0, sp);
        if (name.length() > 40) name = name.substring(0, 40);
        String bare = name.contains(":") ? name.substring(name.indexOf(':') + 1) : name;   // "minecraft:msg" too
        if (sp < 0) add(src.getEntity(), "ran /" + name);
        else if (PRIVATE_COMMANDS.contains(bare.toLowerCase(java.util.Locale.ROOT))) add(src.getEntity(), "ran /" + name + " ...");
        else {
            String full = cmd.replaceAll("\\s+", " ");
            add(src.getEntity(), "ran /" + (full.length() > 120 ? full.substring(0, 120) + "..." : full));
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onChat(ServerChatEvent e) {
        if (!e.isCanceled()) add(e.getPlayer(), "sent a chat message");
    }

    @SubscribeEvent
    public void onDimension(PlayerEvent.PlayerChangedDimensionEvent e) {
        add(e.getEntity(), "went to " + e.getTo().location());
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onDeath(LivingDeathEvent e) {
        if (!e.isCanceled()) add(e.getEntity(), "died (" + e.getSource().getMsgId() + ")" + at(e.getEntity().blockPosition()));
    }

    @SubscribeEvent
    public void onRespawn(PlayerEvent.PlayerRespawnEvent e) {
        add(e.getEntity(), e.isEndConquered() ? "came back from the End" : "respawned" + at(e.getEntity().blockPosition()));
    }
}
