package dev.espi.ebackup;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Hybrid servers may resolve a parent mod's config.yml before this plugin's. */
final class BackupConfig {
    private BackupConfig() {}

    static YamlConfiguration load(File pluginJar, File dataFolder, boolean firstEnable)
            throws IOException, InvalidConfigurationException {
        Path target = dataFolder.toPath().resolve("config.yml");
        if (firstEnable && Files.notExists(target)) {
            Files.createDirectories(dataFolder.toPath());
            // Only publish a complete copy. Never replace an administrator's file.
            Path staged = Files.createTempFile(dataFolder.toPath(), "ebackup-", ".tmp");
            try {
                try (JarFile jar = new JarFile(pluginJar)) {
                    JarEntry entry = jar.getJarEntry("config.yml");
                    if (entry == null) throw new IOException("Missing bundled eBackup defaults");
                    try (InputStream in = jar.getInputStream(entry)) {
                        Files.copy(in, staged, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
                parse(staged);
                Files.move(staged, target);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        return parse(target);
    }

    private static YamlConfiguration parse(Path path) throws IOException, InvalidConfigurationException {
        YamlConfiguration config = new YamlConfiguration();
        config.load(path.toFile());
        for (String key : new String[]{"crontask", "backup-path", "backup-format", "backup-date-format"}) {
            if (!config.isString(key) || config.getString(key).trim().isEmpty())
                throw new InvalidConfigurationException("Missing eBackup setting: " + key);
        }
        if (!config.isList("backup.ignore") || !config.isInt("max-backups"))
            throw new InvalidConfigurationException("Missing eBackup exclusions or retention");
        // YamlConfiguration otherwise returns false for a missing boolean. Retain
        // the three true defaults from our bundled configuration in memory only.
        for (String key : new String[]{"backup.pluginjars", "backup.pluginconfs", "only-backup-if-players-were-on"}) {
            if (!config.contains(key)) config.set(key, true);
            else if (!config.isBoolean(key))
                throw new InvalidConfigurationException("Invalid eBackup switch: " + key);
        }
        new SimpleDateFormat(config.getString("backup-date-format"));
        return config;
    }
}
