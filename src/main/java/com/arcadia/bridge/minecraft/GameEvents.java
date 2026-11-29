package com.arcadia.bridge.minecraft;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.arcadia.bridge.Bridge;
import com.arcadia.bridge.compat.ChatFormatterCompat;
import com.arcadia.bridge.compat.LuckPermsHook;
import com.arcadia.bridge.config.BridgeConfig;
import com.arcadia.bridge.discord.ChatWebhook;
import com.arcadia.bridge.discord.DiscordLogs;
import com.arcadia.bridge.i18n.Lang;
import com.arcadia.bridge.permission.Permissions;
import com.arcadia.bridge.sanction.SanctionService;
import com.arcadia.bridge.chat.Ignores;
import com.arcadia.bridge.chat.Replies;
import com.arcadia.bridge.moderation.PrivateMessageLog;
import com.arcadia.bridge.moderation.StaffPanel;
import com.arcadia.bridge.moderation.TriggerWords;
import com.arcadia.bridge.share.ShareCommands;
import com.arcadia.bridge.share.Shares;
import com.arcadia.bridge.tabs.ChatTabs;
import com.arcadia.bridge.teleport.CrossServerTeleport;
import com.arcadia.bridge.util.Text;
import com.mojang.brigadier.context.ParsedCommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent;

/** Evenements du jeu (bus NeoForge). */
public final class GameEvents {

    /** Joueurs dont l'arrivee a ete annoncee sur Discord (pour annoncer leur depart de facon coherente). */
    private static final Set<UUID> ANNOUNCED = ConcurrentHashMap.newKeySet();
    private static int tickCounter;

    private GameEvents() {
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        BridgeCommands.register(event.getDispatcher());
        ShareCommands.register(event.getDispatcher());
    }

    @SubscribeEvent
    public static void onPermissionNodes(PermissionGatherEvent.Nodes event) {
        Permissions.register(event);
    }

    // ---------------------------------------------------------------- connexion

    @SubscribeEvent
    public static void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        Bridge bridge = Bridge.get();
        if (bridge == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        // Filet de securite : normalement bloque avant l'entree en jeu (PlayerListMixin).
        var ban = bridge.cache().activeBan(player.getUUID());
        if (ban.isPresent()) {
            player.connection.disconnect(SanctionService.banScreen(ban.get()));
            return;
        }
        if (bridge.repository() != null) {
            bridge.repository().upsertPlayer(player.getUUID(), player.getGameProfile().getName(), Bridge.serverId());
        }
        bridge.cache().activeMute(player.getUUID())
                .ifPresent(mute -> player.sendSystemMessage(SanctionService.muteMessage(mute)));

        boolean mustVerify = BridgeConfig.VERIFICATION_ENABLED.get() && !bridge.cache().isLinked(player.getUUID());
        // En mode "kick", un joueur non verifie repart aussitot : inutile d'annoncer son arrivee.
        if (BridgeConfig.STATUS_JOIN_LEAVE.get() && !(mustVerify && BridgeConfig.isKickMode())) {
            ANNOUNCED.add(player.getUUID());
            announce(bridge, player, "discord.status.join", "name", player.getGameProfile().getName(),
                    DiscordLogs.Kind.JOIN);
        }
        bridge.verification().onJoin(player);
        bridge.crossChat().onJoin(player);
        bridge.channels().onJoin(player);
        Ignores.onJoin(player);
        CrossServerTeleport.onJoin(bridge, player);
        // Un peu apres l'arrivee : le client a eu le temps de s'annoncer (onglets d'ArcadiaChat).
        bridge.runOnMainLater(() -> {
            bridge.channels().deliverMail(player);
            // Sans ArcadiaChat, les messages epingles arrivent dans le chat (avec, en bandeau des la connexion).
            if (!ChatTabs.supports(player) && !player.hasDisconnected()) {
                bridge.moderation().sendPins(player);
            }
        }, 3000);
        bridge.ipGuard().onJoin(player);
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        Bridge bridge = Bridge.get();
        if (bridge == null || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        bridge.verification().onLeave(player);
        bridge.crossChat().onLeave(player);
        bridge.channels().onLeave(player);
        bridge.moderation().onLeave(player);
        Ignores.onLeave(player);
        CrossServerTeleport.onLeave(player);
        Replies.onLeave(player);
        StaffPanel.onLeave(player);
        ChatTabs.onLogout(player);
        if (ANNOUNCED.remove(player.getUUID()) && BridgeConfig.STATUS_JOIN_LEAVE.get() && !bridge.isStopping()) {
            announce(bridge, player, "discord.status.leave", "name", player.getGameProfile().getName(),
                    DiscordLogs.Kind.LEAVE);
        }
    }

    // ---------------------------------------------------------------- chat

    /**
     * Relais vers Discord et vers les autres serveurs, en dernier.
     *
     * <p>Les joueurs muets ou en attente de verification n'arrivent jamais jusqu'ici : ils sont bloques
     * avant la creation de l'evenement (ChatGuard). Sans mod de mise en forme, un message annule a ete
     * bloque par un autre mod (zone protegee, saisie en cours...) : on ne le relaie pas. Avec LPC,
     * l'annulation est la norme, puisque LPC a deja diffuse le message lui-meme : on le relaie.
     */
    /** Sans mod de mise en forme, le message diffuse est celui de l'evenement : on y met les partages. */
    @SubscribeEvent(priority = EventPriority.HIGH)
    public static void onChatShares(ServerChatEvent event) {
        if (!ChatFormatterCompat.rebroadcastsChat() && Shares.hasToken(event.getRawText())) {
            event.setMessage(Shares.apply(event.getMessage(), event.getPlayer()));
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onChatRelay(ServerChatEvent event) {
        Bridge bridge = Bridge.get();
        if (bridge == null) {
            return;
        }
        if (event.isCanceled() && !ChatFormatterCompat.rebroadcastsChat()) {
            return;
        }
        ServerPlayer player = event.getPlayer();
        var moderation = bridge.moderation();
        moderation.onPublicChat(player, event.getRawText());
        // Mots masques et @everyone desamorce, partout ou le message part (autres serveurs, Discord).
        String raw = moderation.clean(player, event.getRawText());
        if (!BridgeConfig.CHAT_TO_DISCORD.get() || !bridge.discord().isReady()) {
            String prefixOnly = BridgeConfig.CHAT_LUCKPERMS_PREFIX.get() ? LuckPermsHook.prefix(player.getUUID()) : "";
            bridge.crossChat().publish(player, prefixOnly, raw, ChatFormatterCompat.format(player, event.getMessage())
                    .map(line -> moderation.clean(player, Shares.apply(line, player))));
            return;
        }
        String rawPrefix = BridgeConfig.CHAT_LUCKPERMS_PREFIX.get() ? LuckPermsHook.prefix(player.getUUID()) : "";
        String prefix = Text.forDiscord(rawPrefix);
        String name = Text.forDiscord(player.getGameProfile().getName());
        String message = Text.forDiscord(Shares.forDiscord(raw, player));

        // Les autres serveurs recoivent le message ; leur propre salon Discord s'en charge de leur cote.
        bridge.crossChat().publish(player, rawPrefix, raw, ChatFormatterCompat.format(player, event.getMessage())
                .map(line -> moderation.clean(player, Shares.apply(line, player))));

        if (ChatWebhook.isConfigured()) {
            // Avec un webhook, le pseudo et la tete du joueur portent l'information : pas de mise en forme.
            String display = (Text.stripFormatting(rawPrefix).trim() + " " + player.getGameProfile().getName()).trim();
            if (ChatWebhook.send(player.getUUID(), display, message)) {
                return;
            }
        }
        String serverName = BridgeConfig.SERVER_NAME.get();
        String line = Text.fill(BridgeConfig.CHAT_DISCORD_FORMAT.get(),
                "prefix", prefix.isBlank() ? "" : prefix.trim() + " ",
                "name", name,
                "server", serverName.isBlank() ? "" : Text.forDiscord(serverName),
                "message", message);
        bridge.discord().sendChat(line);
    }

    private static final Set<String> MSG_COMMANDS = Set.of("msg", "tell", "w");

    // ---------------------------------------------------------------- journal des messages prives

    private static final Set<String> PRIVATE_COMMANDS = Set.of("msg", "tell", "w", "teammsg", "tm");
    private static final Set<String> REPLY_COMMANDS = Set.of("r", "reply");
    /** Joueur qui vient de taper /r : le /msg qu'elle relance juste apres est note "(via /r)". */
    private static final java.util.Map<UUID, Long> REPLYING = new ConcurrentHashMap<>();
    private static int triggerReloadSeconds;

    /**
     * Chaque message prive, tel qu'il est tape, part dans logs/Arcadia-BMP.log : avant tout traitement, donc meme s'il est
     * ensuite refuse (mute) ou relaye vers un autre serveur. S'il contient un mot surveille, une ligne part aussi dans
     * logs/Arcadia-Triggers.log.
     */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onPrivateMessageLog(CommandEvent event) {
        CommandSourceStack source = event.getParseResults().getContext().getSource();
        String input = event.getParseResults().getReader().getString().trim();
        if (input.startsWith("/")) {
            input = input.substring(1);
        }
        String[] parts = input.split(" ", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        if (command.startsWith("minecraft:")) {
            command = command.substring("minecraft:".length());
        }
        ServerPlayer player = source.getPlayer();
        if (REPLY_COMMANDS.contains(command)) {
            if (player != null) {
                REPLYING.put(player.getUUID(), System.currentTimeMillis());
            }
            return;
        }
        if (!PRIVATE_COMMANDS.contains(command) || parts.length < 2 || parts[1].isBlank()) {
            return;
        }
        String sender = player != null ? player.getGameProfile().getName() : source.getTextName();
        String target = "";
        String text = parts[1];
        if (!command.equals("teammsg") && !command.equals("tm")) {
            String[] rest = parts[1].split(" ", 2);
            if (rest.length < 2 || rest[1].isBlank()) {
                return;
            }
            target = rest[0];
            text = rest[1];
        }
        Long replied = player == null ? null : REPLYING.remove(player.getUUID());
        String note = replied != null && System.currentTimeMillis() - replied < 2000 ? "(via /r)" : "";
        boolean blocked = TriggerWords.handle(player, target.isEmpty() ? "equipe" : "mp", sender, target, text);
        PrivateMessageLog.message(sender, target, text, (note + (blocked ? " (bloque)" : "")).trim());
        if (blocked) {
            event.setCanceled(true);
        }
    }

    /** Le chat public aussi : un mot surveille y laisse une ligne dans logs/Arcadia-Triggers.log. */
    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onChatTriggers(ServerChatEvent event) {
        if (TriggerWords.handle(event.getPlayer(), "chat", event.getPlayer().getGameProfile().getName(), "", event.getRawText())) {
            event.setCanceled(true);
        }
    }
    private static final Set<String> WORD_CHECKED_COMMANDS = Set.of("msg", "tell", "w", "me", "teammsg", "tm");

    /**
     * /msg a un joueur qui n'est pas sur ce serveur mais connecte a un autre serveur Arcadia : le message lui
     * est transmis par la base (Minecraft repondrait "aucun joueur trouve"). Apres le controle des mutes.
     */
    @SubscribeEvent(priority = EventPriority.LOW)
    public static void onCrossServerMessage(CommandEvent event) {
        Bridge bridge = Bridge.get();
        ServerPlayer player = event.getParseResults().getContext().getSource().getPlayer();
        if (bridge == null || player == null || bridge.repository() == null) {
            return;
        }
        String input = event.getParseResults().getReader().getString().trim();
        if (input.startsWith("/")) {
            input = input.substring(1);
        }
        String[] parts = input.split(" ", 3);
        if (parts.length < 3 || !MSG_COMMANDS.contains(parts[0].toLowerCase(Locale.ROOT))
                || parts[1].startsWith("@") || parts[2].isBlank()) {
            return;
        }
        if (bridge.server().getPlayerList().getPlayerByName(parts[1]) != null) {
            return; // joueur sur ce serveur : /msg normal
        }
        String target = bridge.channels().remotePlayer(parts[1]);
        if (target != null) {
            event.setCanceled(true);
            bridge.channels().sendPrivate(player, target, parts[2]);
            return;
        }
        // Connecte nulle part : on garde le message, s'il s'agit bien d'un joueur deja venu sur le reseau.
        if (!BridgeConfig.CHAT_OFFLINE_MESSAGES.get() || !parts[1].matches("[A-Za-z0-9_]{3,16}")) {
            return;
        }
        event.setCanceled(true);
        String name = parts[1];
        String text = parts[2];
        bridge.resolvePlayer(name).thenAccept(ref -> bridge.runOnMain(() -> {
            if (ref == null) {
                player.sendSystemMessage(Lang.mc("cmd.player_unknown", "name", name));
            } else {
                bridge.channels().sendOffline(player, ref, text);
            }
        }));
    }

    /**
     * /tp vers un joueur connecte a un autre serveur (Minecraft repondrait "aucune entite trouvee"). La permission reste
     * celle du /tp : sans elle, l'analyse de la commande s'arrete avant, et il n'y a aucun noeud.
     */
    @SubscribeEvent(priority = EventPriority.LOW)
    public static void onCrossServerTeleport(CommandEvent event) {
        Bridge bridge = Bridge.get();
        ServerPlayer player = event.getParseResults().getContext().getSource().getPlayer();
        if (bridge == null || player == null || !CrossServerTeleport.enabled()
                || CrossServerTeleport.excluded(Bridge.serverId())) {
            return;
        }
        List<ParsedCommandNode<CommandSourceStack>> nodes = event.getParseResults().getContext().getNodes();
        if (nodes.isEmpty() || !CrossServerTeleport.isTeleportCommand(nodes.get(0).getNode().getName())
                || !event.getParseResults().getExceptions().isEmpty()) {
            return;
        }
        String input = event.getParseResults().getReader().getString();
        String target = CrossServerTeleport.remoteTarget(bridge, player, input.startsWith("/") ? input.substring(1) : input);
        if (target != null) {
            event.setCanceled(true);
            CrossServerTeleport.request(bridge, player, target);
        }
    }

    /** Commandes de message privees interdites aux joueurs mutes (/msg, /tell, /me...). */
    @SubscribeEvent
    public static void onCommand(CommandEvent event) {
        Bridge bridge = Bridge.get();
        if (bridge == null) {
            return;
        }
        CommandSourceStack source = event.getParseResults().getContext().getSource();
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            return;
        }
        List<ParsedCommandNode<CommandSourceStack>> nodes = event.getParseResults().getContext().getNodes();
        if (nodes.isEmpty()) {
            return;
        }
        String root = nodes.get(0).getNode().getName().toLowerCase(Locale.ROOT);
        // Messages prives et /me : les mots bloques du panel staff s'y appliquent aussi.
        if (WORD_CHECKED_COMMANDS.contains(root)) {
            Component refused = bridge.moderation().checkWords(player, event.getParseResults().getReader().getString());
            if (refused != null) {
                event.setCanceled(true);
                player.sendSystemMessage(refused);
                return;
            }
        }
        var mute = bridge.cache().activeMute(player.getUUID());
        if (mute.isEmpty()) {
            return;
        }
        if (BridgeConfig.SANCTIONS_MUTE_BLOCKED_COMMANDS.get().contains(root)) {
            event.setCanceled(true);
            player.sendSystemMessage(SanctionService.muteMessage(mute.get()));
        }
    }

    // ---------------------------------------------------------------- divers

    @SubscribeEvent
    public static void onDeath(LivingDeathEvent event) {
        Bridge bridge = Bridge.get();
        if (bridge == null || !BridgeConfig.STATUS_DEATHS.get() || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        String message = event.getSource().getLocalizedDeathMessage(player).getString();
        announce(bridge, player, "discord.status.death", "message", message, DiscordLogs.Kind.DEATH);
    }

    /**
     * Annonce liee a un joueur : encart avec sa tete, ou simple ligne si les encarts sont desactives.
     *
     * <p>Seule la variable est nettoyee, jamais le modele : celui-ci contient volontairement du markdown
     * (le pseudo en gras), qui serait affiche tel quel s'il etait echappe.
     */
    private static void announce(Bridge bridge, ServerPlayer player, String key, String variable, String value,
                                 DiscordLogs.Kind kind) {
        if (BridgeConfig.isRichPresentation()) {
            // Dans un encart, le markdown n'a pas cours : on affiche le texte brut.
            bridge.discord().sendChatEmbed(DiscordLogs.playerStatus(
                    Lang.get(key, variable, Text.stripFormatting(value)), player.getUUID(),
                    player.getGameProfile().getName(), kind));
        } else {
            bridge.discord().sendChat(Lang.get(key, variable, Text.forDiscord(value)));
        }
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        Bridge bridge = Bridge.get();
        if (bridge == null || ++tickCounter < 20) {
            return;
        }
        tickCounter = 0;
        bridge.verification().tick();
        bridge.moderation().tick();
        bridge.updateOnlineSnapshot();
        // Les mots surveilles sont communs a tous les serveurs : chacun relit la liste toutes les minutes.
        if (++triggerReloadSeconds >= 60) {
            triggerReloadSeconds = 0;
            TriggerWords.reload(bridge.database());
        }
    }
}
