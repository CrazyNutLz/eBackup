package dev.espi.ebackup;

import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.jar.JarFile;
import java.nio.charset.StandardCharsets;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.InvalidConfigurationException;

public final class BackupConfigTest {
    static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        File jar = new File(args[0]);
        Path root = Paths.get(args[1]);
        Path cfg = root.resolve("config.yml");
        byte[] defaults;
        try(JarFile plugin = new JarFile(jar);
            InputStream in = plugin.getInputStream(plugin.getJarEntry("config.yml"))) {
            defaults = in.readAllBytes();
        }
        try(InputStream in = BackupConfig.class.getClassLoader().getResourceAsStream("config.yml")){
            require(new String(in.readAllBytes(), StandardCharsets.UTF_8).contains("wrong-source"));
        }
        YamlConfiguration c = BackupConfig.load(jar, root.toFile(), true);
        require(Arrays.equals(defaults, Files.readAllBytes(cfg)));
        require("plugins/eBackup/backups".equals(c.getString("backup-path")) && !c.getBoolean("ftp.enable"));
        byte[] custom = new String(defaults, StandardCharsets.UTF_8).replace("max-backups: 20", "max-backups: 51")
                .replace("plugins/eBackup/backups", "private-fixture").getBytes(StandardCharsets.UTF_8);
        Files.write(cfg,custom);
        for(boolean enable : new boolean[]{false,true}) {
            c = BackupConfig.load(jar, root.toFile(), enable);
            require(c.getInt("max-backups")==51 && c.getString("backup-path").equals("private-fixture")
                    && c.getStringList("backup.ignore").contains("private-fixture") && Arrays.equals(custom, Files.readAllBytes(cfg)));
        }
        String[] coverage = {"backup.pluginjars", "backup.pluginconfs", "only-backup-if-players-were-on"};
        for (String key : coverage) {
            require(c.isBoolean(key) && c.getBoolean(key));
            String path = key.substring(key.lastIndexOf('.') + 1);
            String full = new String(custom, StandardCharsets.UTF_8);
            String shortForm = full.replaceFirst("(?m)^ *" + path + ": true[^\\r\\n]*", "");
            require(!shortForm.equals(full));
            for (boolean enable : new boolean[]{false, true}) {
                for (String form : new String[]{shortForm, full.replace(path + ": true", path + ": false")}) {
                    byte[] bytes = form.getBytes(StandardCharsets.UTF_8);
                    Files.write(cfg, bytes);
                    c = BackupConfig.load(jar, root.toFile(), enable);
                    if (c.getBoolean(key) != form.equals(shortForm)) throw new AssertionError("Wrong default " + key);
                    require(Arrays.equals(bytes, Files.readAllBytes(cfg)));
                }
            }
            Files.write(cfg, custom);
            c = BackupConfig.load(jar, root.toFile(), false);
        }
        for(String bad : new String[]{"", "wrong-source: true", "invalid: [",
                new String(custom, StandardCharsets.UTF_8).replace("pluginconfs: true", "pluginconfs: 'false'"),
                new String(custom, StandardCharsets.UTF_8)
                 .replace("max-backups: 51","max-backups: no")}) {
            byte[] before=bad.getBytes(StandardCharsets.UTF_8);
            Files.write(cfg,before);
            for(boolean enable : new boolean[]{false,true}) {
                try { BackupConfig.load(jar, root.toFile(), enable); throw new AssertionError(); }
                catch(InvalidConfigurationException expected) {}
                require(Arrays.equals(before,Files.readAllBytes(cfg)));
            }
        }
        Files.delete(cfg);
        try { BackupConfig.load(jar, root.toFile(), false); throw new AssertionError(); }
        catch(IOException expected) {}
        require(!Files.exists(cfg));
        try { BackupConfig.load(root.resolve("missing.jar").toFile(),root.toFile(),true); throw new AssertionError(); }
        catch(IOException expected) {}
        try(java.util.stream.Stream<Path> left=Files.list(root)){require(left.count()==0);}
        System.out.println("PASS own JAR defaults, parent collision, coverage defaults, explicit overrides, bad/empty YAML, reload and missing JAR");
    }
}
