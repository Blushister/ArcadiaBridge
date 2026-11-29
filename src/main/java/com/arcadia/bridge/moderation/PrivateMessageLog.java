package com.arcadia.bridge.moderation;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.arcadia.bridge.Bridge;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

/**
 * Journaux de moderation, a part du journal du serveur, dans son dossier logs/ :
 * <ul>
 *   <li>{@code Arcadia-BMP.log} : tous les messages prives (/msg, /tell, /w, /r, /teammsg), meme refuses ensuite (mute) ;</li>
 *   <li>{@code Arcadia-Triggers.log} : chaque message (prive ou public) qui contient un mot surveille, les sanctions
 *   automatiques qui en decoulent et les changements de la liste ou des reglages. Les detections apparaissent aussi dans
 *   Arcadia-BMP.log, pour tout lire au meme endroit.</li>
 * </ul>
 * L'ecriture se fait sur un fil a part : le jeu n'attend jamais le disque.
 */
public final class PrivateMessageLog {

    public static final String MESSAGES_FILE = "Arcadia-BMP.log";
    public static final String TRIGGERS_FILE = "Arcadia-Triggers.log";

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ArcadiaBridge-BMP");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile boolean warned;

    private PrivateMessageLog() {
    }

    /** Un message prive : qui ecrit, a qui ({@code target} vide pour un message d'equipe), et le texte tel que tape. */
    public static void message(String sender, String target, String text, String note) {
        String to = target.isEmpty() ? "(equipe)" : target;
        append(MESSAGES_FILE, "[" + Bridge.serverId() + "] " + sender + " -> " + to + (note.isEmpty() ? "" : " " + note) + " : " + oneLine(text));
    }

    /** Un mot surveille vient d'etre ecrit ({@code note} : "(bloque)", "(staff...)" ou vide). */
    public static void trigger(String where, String sender, String target, String word, String text, String note) {
        String to = target.isEmpty() ? "" : " -> " + target;
        String line = "[" + Bridge.serverId() + "] [" + where + "] mot \"" + word + "\" " + (note.isEmpty() ? "" : note + " ")
                + "| " + sender + to + " : " + oneLine(text);
        append(TRIGGERS_FILE, line);
        append(MESSAGES_FILE, "ALERTE " + line);
        LOGGER.warn("[ArcadiaBridge] Mot surveille \"{}\" ({}) {}: {}{} : {}", word, where, note.isEmpty() ? "" : note + " ", sender, to, oneLine(text));
    }

    /** Sanction automatique appliquee apres des detections. */
    public static void sanction(String player, String sanction, String summary) {
        String line = "[" + Bridge.serverId() + "] SANCTION " + sanction + " pour " + player + " (" + summary + ")";
        append(TRIGGERS_FILE, line);
        append(MESSAGES_FILE, line);
        LOGGER.warn("[ArcadiaBridge] {}", line);
    }

    /** Changement de la liste des mots ou des reglages, par un admin. */
    public static void config(String by, String change) {
        append(TRIGGERS_FILE, "[" + Bridge.serverId() + "] CONFIG par " + by + " : " + change);
    }

    /** Une ligne par message : un saut de ligne ne doit pas permettre de fabriquer une fausse entree. */
    private static String oneLine(String text) {
        return text.replace('\r', ' ').replace('\n', ' ');
    }

    private static void append(String file, String line) {
        Bridge bridge = Bridge.get();
        if (bridge == null) {
            return;
        }
        Path folder = bridge.server().getServerDirectory().resolve("logs");
        String entry = "[" + LocalDateTime.now().format(TIME) + "] " + line + System.lineSeparator();
        WRITER.execute(() -> {
            try {
                Files.createDirectories(folder);
                Files.writeString(folder.resolve(file), entry, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception e) {
                if (!warned) {
                    warned = true;
                    LOGGER.warn("[ArcadiaBridge] Ecriture impossible dans logs/{} : {}", file, e.toString());
                }
            }
        });
    }
}
