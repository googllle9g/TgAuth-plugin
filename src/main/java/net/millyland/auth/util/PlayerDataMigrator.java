package net.millyland.auth.util;

import net.millyland.auth.TgAuthPlugin;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

public final class PlayerDataMigrator {

    private PlayerDataMigrator() {
    }

    public static boolean migrate(TgAuthPlugin plugin, UUID oldUuid, UUID newUuid) {
        File worldContainer = plugin.primaryWorldContainer();
        if (worldContainer == null) {
            plugin.getLogger().warning("Could not migrate player data for " + oldUuid + " -> " + newUuid
                    + ": no world was loaded at plugin startup.");
            return false;
        }
        plugin.getLogger().info("Migrating player data for " + oldUuid + " -> " + newUuid
                + " under world folder " + worldContainer.getAbsolutePath());

        boolean overwrite = plugin.cfg().migrationOverwriteExistingData();

        boolean migratedAny = false;
        migratedAny |= migrateKind(plugin, "playerdata (inventory/position)", worldContainer, oldUuid, newUuid,
                overwrite, ".dat", "playerdata", "players/data");
        migratedAny |= migrateKind(plugin, "advancements", worldContainer, oldUuid, newUuid,
                overwrite, ".json", "advancements", "players/advancements");
        migratedAny |= migrateKind(plugin, "stats", worldContainer, oldUuid, newUuid,
                overwrite, ".json", "stats", "players/stats");

        Bukkit.getScheduler().runTask(plugin, () -> {
            OfflinePlayer oldPlayer = Bukkit.getOfflinePlayer(oldUuid);
            if (oldPlayer.isOp()) {
                Bukkit.getOfflinePlayer(newUuid).setOp(true);
                oldPlayer.setOp(false);
                plugin.getLogger().info("Migrated OP status for " + newUuid + " (was " + oldUuid + ").");
            } else {
                plugin.getLogger().info("OP migration: old UUID " + oldUuid + " was not OP, nothing to migrate.");
            }
        });

        return migratedAny;
    }

    /**
     * The layout differs between versions: older servers keep {@code <world>/playerdata}, newer ones keep
     * {@code <world>/players/data} and getWorldFolder() may even return the dimension folder
     * ({@code world/dimensions/minecraft/overworld}). So the source file is searched in the world folder and in its
     * parents, under every known sub-path; the target goes next to the source.
     */
    private static boolean migrateKind(TgAuthPlugin plugin, String label, File worldContainer, UUID oldUuid,
                                       UUID newUuid, boolean overwrite, String ext, String... subPaths) {
        File root = worldContainer;
        for (int depth = 0; root != null && depth < 5; depth++, root = root.getParentFile()) {
            for (String sub : subPaths) {
                File source = new File(root, sub + "/" + oldUuid + ext);
                if (source.exists()) {
                    return migrateFile(plugin, label, source, new File(root, sub + "/" + newUuid + ext), overwrite);
                }
            }
        }
        plugin.getLogger().info("Player data migration (" + label + "): no source file for " + oldUuid + ext
                + " found under " + worldContainer.getAbsolutePath() + " or its parent folders - nothing to migrate.");
        return false;
    }

    private static boolean migrateFile(TgAuthPlugin plugin, String label, File source, File target, boolean overwrite) {
        if (!source.exists()) {
            plugin.getLogger().info("Player data migration (" + label + "): no source file at "
                    + source.getAbsolutePath() + " - nothing to migrate.");
            return false;
        }
        if (target.exists() && !overwrite) {
            plugin.getLogger().warning("Player data migration (" + label + "): target file already exists at "
                    + target.getAbsolutePath() + " - refusing to overwrite it, skipping. "
                    + "(This is expected/safe if that UUID has connected to the server before - e.g. during "
                    + "earlier testing. Delete that file first, or set "
                    + "auth.migration-overwrite-existing-data: true in config.yml, if you want migrations to "
                    + "always win over whatever is already there.)");
            return false;
        }
        if (target.exists()) {
            plugin.getLogger().warning("Player data migration (" + label + "): target file at "
                    + target.getAbsolutePath() + " already existed and is being OVERWRITTEN "
                    + "(auth.migration-overwrite-existing-data is enabled).");
        }
        try {
            if (!target.getParentFile().exists()) {
                target.getParentFile().mkdirs();
            }
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            plugin.getLogger().info("Player data migration (" + label + "): moved "
                    + source.getAbsolutePath() + " -> " + target.getAbsolutePath());
            return true;
        } catch (IOException e) {
            plugin.getLogger().warning("Player data migration (" + label + ") FAILED: " + source.getPath()
                    + " -> " + target.getPath() + ": " + e);
            return false;
        }
    }
}
