package me.bounser.nascraft;

import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * Paper is an Adventure platform itself (Player and Server are Audiences), so this stands in for
 * adventure-platform-bukkit's BukkitAudiences / BukkitComponentSerializer, which don't run on 26.x.
 */
public final class PaperAudiences {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.builder()
            .character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build();

    /** The legacy (section-sign) serializer PaperAudiences.legacy() gave. */
    public static LegacyComponentSerializer legacy() {
        return LEGACY;
    }

    public Audience player(Player player) {
        return player;
    }

    public Audience all() {
        return Bukkit.getServer();
    }

    public void close() {
    }
}
