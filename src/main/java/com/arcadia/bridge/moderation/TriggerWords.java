package com.arcadia.bridge.moderation;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.arcadia.bridge.Bridge;
import com.arcadia.bridge.data.Models.PlayerRef;
import com.arcadia.bridge.data.Models.SanctionType;
import com.arcadia.bridge.db.Database;
import com.arcadia.bridge.i18n.Lang;
import com.arcadia.bridge.permission.Permissions;
import com.arcadia.bridge.sanction.SanctionService;
import com.arcadia.bridge.util.Durations;
import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

/**
 * Mots surveilles (noms d'autres serveurs, adresses, "rejoins mon serveur"...), communs a tous les serveurs : la liste et
 * les reglages vivent en base et chaque serveur les relit toutes les minutes.
 *
 * <p>Chaque detection est notee (logs/Arcadia-Triggers.log, logs/Arcadia-BMP.log et en base). Selon les reglages, le
 * message est bloque, le staff connecte est prevenu, et au-dela d'un nombre de detections sur une periode, le joueur est
 * sanctionne (avertissement, mute, expulsion ou ban). Le staff est toujours note, jamais bloque ni sanctionne.
 *
 * <p>La comparaison ignore majuscules et accents, et repere aussi un mot coupe par des espaces ou des points
 * ("m o n s e r v e u r", "monserveur . fr").
 */
public final class TriggerWords {

    private static final Logger LOGGER = LogUtils.getLogger();
    public static final int MAX_LENGTH = 64;
    public static final String ACTOR = "Arcadia (mots surveilles)";

    public enum Action { NONE, WARN, MUTE, KICK, BAN }

    /** Reglages, modifiables par /arcadia_trigger set. */
    public record Settings(Action action, int threshold, int windowMinutes, String duration, boolean block, boolean alertStaff, String reason) {
        static final Settings DEFAULT = new Settings(Action.NONE, 3, 60, "1h", false, true, "");

        String reasonOrDefault() {
            return reason.isBlank() ? Lang.get("trigger.default_reason") : reason;
        }
    }

    private record Entry(String word, String plain, String compact) {
    }

    private static volatile List<Entry> words = List.of();
    private static volatile Settings settings = Settings.DEFAULT;
    private static volatile boolean ready;

    private TriggerWords() {
    }

    private static String plain(String text) {
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return decomposed.toLowerCase(Locale.ROOT);
    }

    private static String compact(String text) {
        return plain(text).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static void ensureTables(Database db, java.sql.Connection c) throws java.sql.SQLException {
        if (ready) {
            return;
        }
        try (Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS " + db.t("trigger_words") + " ("
                    + "word VARCHAR(" + MAX_LENGTH + ") NOT NULL PRIMARY KEY,"
                    + "added_by VARCHAR(64) NOT NULL,"
                    + "added_at BIGINT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS " + db.t("trigger_settings") + " ("
                    + "name VARCHAR(32) NOT NULL PRIMARY KEY,"
                    + "value VARCHAR(512) NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS " + db.t("trigger_hits") + " ("
                    + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,"
                    + "uuid CHAR(36) NOT NULL,"
                    + "name VARCHAR(16) NOT NULL,"
                    + "word VARCHAR(" + MAX_LENGTH + ") NOT NULL,"
                    + "place VARCHAR(16) NOT NULL,"
                    + "text VARCHAR(512) NOT NULL,"
                    + "server_id VARCHAR(64) NOT NULL,"
                    + "created_at BIGINT NOT NULL,"
                    + "counted TINYINT(1) NOT NULL DEFAULT 1,"
                    + "INDEX (uuid, created_at))");
        }
        ready = true;
    }

    // ---------------------------------------------------------------- liste et reglages

    /** Relit la liste et les reglages en base (au demarrage, puis toutes les minutes, et apres chaque changement). */
    public static CompletableFuture<Void> reload(Database db) {
        if (db == null) {
            return CompletableFuture.completedFuture(null);
        }
        return db.async(c -> {
            ensureTables(db, c);
            List<Entry> loaded = new ArrayList<>();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT word FROM " + db.t("trigger_words") + " ORDER BY word")) {
                while (rs.next()) {
                    String word = rs.getString(1);
                    loaded.add(new Entry(word, plain(word), compact(word)));
                }
            }
            Map<String, String> values = new HashMap<>();
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT name, value FROM " + db.t("trigger_settings"))) {
                while (rs.next()) {
                    values.put(rs.getString(1), rs.getString(2));
                }
            }
            words = List.copyOf(loaded);
            settings = parse(values);
            return (Void) null;
        }).exceptionally(error -> {
            LOGGER.warn("[ArcadiaBridge] Mots surveilles illisibles : {}", error.toString());
            return null;
        });
    }

    private static Settings parse(Map<String, String> values) {
        Settings d = Settings.DEFAULT;
        Action action = d.action();
        try {
            action = Action.valueOf(values.getOrDefault("action", d.action().name()).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            // valeur inconnue : on garde la valeur par defaut
        }
        return new Settings(action, intOf(values.get("threshold"), d.threshold()), intOf(values.get("window"), d.windowMinutes()),
                values.getOrDefault("duration", d.duration()), Boolean.parseBoolean(values.getOrDefault("block", Boolean.toString(d.block()))),
                Boolean.parseBoolean(values.getOrDefault("notify", Boolean.toString(d.alertStaff()))), values.getOrDefault("reason", d.reason()));
    }

    private static int intOf(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static Settings settings() {
        return settings;
    }

    public static List<String> list() {
        return words.stream().map(Entry::word).toList();
    }

    /** @return true si le mot a ete ajoute (false s'il y etait deja) */
    public static CompletableFuture<Boolean> add(Database db, String word, String by) {
        String cleaned = word.strip();
        return db.async(c -> {
            ensureTables(db, c);
            try (PreparedStatement ps = c.prepareStatement("INSERT IGNORE INTO " + db.t("trigger_words") + " (word, added_by, added_at) VALUES (?, ?, ?)")) {
                ps.setString(1, cleaned.length() > MAX_LENGTH ? cleaned.substring(0, MAX_LENGTH) : cleaned);
                ps.setString(2, by);
                ps.setLong(3, System.currentTimeMillis());
                return ps.executeUpdate() > 0;
            }
        }).thenCompose(added -> reload(db).thenApply(done -> {
            if (added) {
                PrivateMessageLog.config(by, "ajout du mot \"" + cleaned + "\"");
            }
            return added;
        }));
    }

    /** @return true si le mot a ete retire (false s'il n'y etait pas) */
    public static CompletableFuture<Boolean> remove(Database db, String word, String by) {
        String cleaned = word.strip();
        return db.async(c -> {
            ensureTables(db, c);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + db.t("trigger_words") + " WHERE word = ?")) {
                ps.setString(1, cleaned);
                return ps.executeUpdate() > 0;
            }
        }).thenCompose(removed -> reload(db).thenApply(done -> {
            if (removed) {
                PrivateMessageLog.config(by, "retrait du mot \"" + cleaned + "\"");
            }
            return removed;
        }));
    }

    /** Change un reglage (deja valide par la commande) pour tous les serveurs. */
    public static CompletableFuture<Void> set(Database db, String name, String value, String by) {
        return db.async(c -> {
            ensureTables(db, c);
            try (PreparedStatement ps = c.prepareStatement("REPLACE INTO " + db.t("trigger_settings") + " (name, value) VALUES (?, ?)")) {
                ps.setString(1, name);
                ps.setString(2, value);
                ps.executeUpdate();
            }
            return (Void) null;
        }).thenCompose(done -> reload(db)).thenRun(() -> PrivateMessageLog.config(by, "reglage " + name + " = " + value));
    }

    // ---------------------------------------------------------------- detection

    /** Le premier mot surveille present dans ce texte, ou null. */
    public static String find(String text) {
        List<Entry> current = words;
        if (current.isEmpty() || text == null || text.isBlank()) {
            return null;
        }
        String plain = plain(text);
        String compact = compact(text);
        for (Entry entry : current) {
            if ((!entry.plain().isBlank() && plain.contains(entry.plain()))
                    || (entry.compact().length() >= 3 && compact.contains(entry.compact()))) {
                return entry.word();
            }
        }
        return null;
    }

    private static boolean isStaff(ServerPlayer player) {
        return Permissions.has(player, Permissions.CHAT_MODERATE) || Permissions.has(player, Permissions.ADMIN);
    }

    /**
     * Thread principal : verifie un message. S'il contient un mot surveille, tout est note, le staff est prevenu, et la
     * sanction tombe si le seuil est atteint.
     *
     * @param player l'auteur, ou null (console)
     * @return true si le message doit etre bloque
     */
    public static boolean handle(ServerPlayer player, String where, String sender, String target, String text) {
        String word = find(text);
        if (word == null) {
            return false;
        }
        Settings current = settings;
        boolean staff = player != null && isStaff(player);
        boolean block = current.block() && player != null && !staff;
        PrivateMessageLog.trigger(where, sender, target, word, text, staff ? "(staff, ni bloque ni sanctionne)" : block ? "(bloque)" : "");
        if (player == null) {
            return false;
        }
        Bridge bridge = Bridge.get();
        if (current.alertStaff() && bridge != null) {
            var alert = Lang.mc("trigger.staff_alert", "name", sender, "word", word, "where", where);
            for (ServerPlayer online : bridge.server().getPlayerList().getPlayers()) {
                if (online != player && isStaff(online)) {
                    online.sendSystemMessage(alert);
                }
            }
        }
        if (block) {
            player.sendSystemMessage(Lang.mc("trigger.blocked"));
        }
        if (!staff && bridge != null && bridge.database() != null) {
            record(bridge, player, where, word, text, current);
        }
        return block;
    }

    /** Note la detection en base, compte celles de la periode et sanctionne si le seuil est atteint. */
    private static void record(Bridge bridge, ServerPlayer player, String where, String word, String text, Settings current) {
        Database db = bridge.database();
        String uuid = player.getUUID().toString();
        String name = player.getGameProfile().getName();
        long now = System.currentTimeMillis();
        db.async(c -> {
            ensureTables(db, c);
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + db.t("trigger_hits")
                    + " (uuid, name, word, place, text, server_id, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, uuid);
                ps.setString(2, name);
                ps.setString(3, word);
                ps.setString(4, where);
                ps.setString(5, text.length() > 512 ? text.substring(0, 512) : text);
                ps.setString(6, Bridge.serverId());
                ps.setLong(7, now);
                ps.executeUpdate();
            }
            if (current.action() == Action.NONE) {
                return 0;
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM " + db.t("trigger_hits")
                    + " WHERE uuid = ? AND counted = 1 AND created_at >= ?")) {
                ps.setString(1, uuid);
                ps.setLong(2, now - current.windowMinutes() * 60_000L);
                try (ResultSet rs = ps.executeQuery()) {
                    int count = rs.next() ? rs.getInt(1) : 0;
                    if (count < current.threshold()) {
                        return 0;
                    }
                }
            }
            // Seuil atteint : ces detections sont "consommees", le compteur repart de zero pour la suite.
            try (PreparedStatement ps = c.prepareStatement("UPDATE " + db.t("trigger_hits") + " SET counted = 0 WHERE uuid = ? AND counted = 1")) {
                ps.setString(1, uuid);
                return ps.executeUpdate();
            }
        }).thenAccept(consumed -> {
            if (consumed > 0) {
                bridge.runOnMain(() -> sanction(bridge, player.getUUID(), name, consumed, current));
            }
        }).exceptionally(error -> {
            LOGGER.warn("[ArcadiaBridge] Detection non enregistree : {}", error.toString());
            return null;
        });
    }

    private static void sanction(Bridge bridge, java.util.UUID uuid, String name, int count, Settings current) {
        String reason = current.reasonOrDefault();
        String summary = count + " detection(s) en " + current.windowMinutes() + " min";
        if (current.action() == Action.KICK) {
            ServerPlayer online = bridge.server().getPlayerList().getPlayer(uuid);
            if (online != null) {
                online.connection.disconnect(Lang.mc("trigger.kicked", "reason", reason));
            }
            PrivateMessageLog.sanction(name, "expulsion", summary);
            return;
        }
        SanctionType type = switch (current.action()) {
            case WARN -> SanctionType.WARN;
            case MUTE -> SanctionType.MUTE;
            default -> SanctionType.BAN;
        };
        Long duration = null;
        if (type != SanctionType.WARN && !"perm".equalsIgnoreCase(current.duration())) {
            long parsed = Durations.parse(current.duration());
            duration = parsed > 0 ? parsed : null;
        }
        String label = type.name().toLowerCase(Locale.ROOT) + (type == SanctionType.WARN ? "" : " " + (duration == null ? "definitif" : current.duration()));
        bridge.sanctions().apply(new SanctionService.Request(type, new PlayerRef(uuid, name), duration, reason, ACTOR,
                        SanctionService.ORIGIN_MINECRAFT, true))
                .thenRun(() -> PrivateMessageLog.sanction(name, label, summary))
                .exceptionally(error -> {
                    LOGGER.warn("[ArcadiaBridge] Sanction automatique impossible pour {} : {}", name, error.toString());
                    return null;
                });
    }
}
