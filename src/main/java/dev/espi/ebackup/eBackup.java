package dev.espi.ebackup;

import org.bstats.bukkit.Metrics;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.Listener;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/*
   Copyright 2020 EspiDev

   Licensed under the Apache License, Version 2.0 (the "License");
   you may not use this file except in compliance with the License.
   You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

   Unless required by applicable law or agreed to in writing, software
   distributed under the License is distributed on an "AS IS" BASIS,
   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   See the License for the specific language governing permissions and
   limitations under the License.

 */

public class eBackup extends JavaPlugin implements CommandExecutor, Listener {

    // lock
    AtomicBoolean isInBackup = new AtomicBoolean(false);
    AtomicBoolean isInUpload = new AtomicBoolean(false);
    final BackupStatus status = new BackupStatus();
    volatile boolean stopping;
    private volatile boolean configured;
    // Accessed only from main-thread tasks and onDisable.
    World paused;
    boolean wasAutoSave;

    /** Main-thread observation only. This does not authorize a stop or reserve an idle interval. */
    public String nutSnapshotV1() {
        return configured ? status.snapshot(stopping, isInBackup.get(), paused != null && wasAutoSave) : null;
    }

    // Share a short lock with reload; never hold it while waiting for the server thread.
    synchronized boolean tryStartBackup() {
        if (!configured || !isEnabled() || stopping || !isInBackup.compareAndSet(false, true)) return false;
        status.begin();
        return true;
    }

    void resumeWorld(boolean checkIdentity) {
        World previous = paused;
        if (previous == null) return;
        if (Bukkit.getWorld(previous.getName()) != previous) {
            paused = null;
            if (checkIdentity) throw new IllegalStateException("World changed during backup: " + previous.getName());
            return;
        }
        if (previous.isAutoSave() != wasAutoSave) previous.setAutoSave(wasAutoSave);
        paused = null;
    }

    // config options
    String crontask, backupFormat, backupDateFormat;
    File backupPath;
    int maxBackups;
    boolean onlyBackupIfPlayersWereOn;
    boolean deleteAfterUpload;
    int compressionLevel;

    String ftpType, ftpHost, ftpUser, ftpPass, ftpPath, sftpPrivateKeyPath, sftpPrivateKeyPassword;
    int ftpPort;
    boolean ftpEnable, useSftpKeyAuth;

    boolean backupPluginJars, backupPluginConfs;
    List<String> filesToIgnore;
    List<File> ignoredFiles = new ArrayList<>();

    BukkitTask bukkitCronTask = null;

    // track if players were on
    AtomicBoolean playersWereOnSinceLastBackup = new AtomicBoolean(false);

    // called on reload and when the plugin first loads
    public synchronized void loadPlugin() {
        final YamlConfiguration config;
        try {
            config = BackupConfig.load(getFile(), getDataFolder(), !configured);
            File destination = new File(config.getString("backup-path"));
            if (!destination.isDirectory() && !destination.mkdir() && !destination.isDirectory())
                throw new IOException("Invalid backup directory");
            CronUtil.checkCron(config.getString("crontask"));
        } catch (IOException | InvalidConfigurationException | RuntimeException e) {
            // Never log YAML fragments or credentials.
            throw new IllegalStateException("Check eBackup config.yml, backup directory and cron schedule");
        }

        ignoredFiles.clear();
        // load config data
        crontask = config.getString("crontask");
        backupFormat = config.getString("backup-format");
        backupDateFormat = config.getString("backup-date-format");
        backupPath = new File(config.getString("backup-path"));
        maxBackups = config.getInt("max-backups");
        onlyBackupIfPlayersWereOn = config.getBoolean("only-backup-if-players-were-on");
        deleteAfterUpload = config.getBoolean("delete-after-upload");
        compressionLevel = config.getInt("compression-level");
        if (!config.contains("compression-level") || compressionLevel > 9 || compressionLevel < 0) {
            if (compressionLevel > 9 || compressionLevel < 0) {
                getLogger().warning("Invalid compression level set! Must be between 0-9. Defaulting to 4.");
            }
            compressionLevel = 4;
        }

        ftpEnable = config.getBoolean("ftp.enable");
        ftpType = config.getString("ftp.type");
        ftpHost = config.getString("ftp.host");
        ftpPort = config.getInt("ftp.port");
        ftpUser = config.getString("ftp.user");
        ftpPass = config.getString("ftp.pass");
        useSftpKeyAuth = config.getBoolean("ftp.use-key-auth");
        sftpPrivateKeyPath = config.getString("ftp.private-key");
        sftpPrivateKeyPassword = config.getString("ftp.private-key-password");
        ftpPath = config.getString("ftp.path");
        backupPluginJars = config.getBoolean("backup.pluginjars");
        backupPluginConfs = config.getBoolean("backup.pluginconfs");
        filesToIgnore = config.getStringList("backup.ignore");
        for (String s : filesToIgnore) {
            ignoredFiles.add(new File(s));
        }

        // The existing timer consults CronUtil on each pass. Do not replace a working
        // timer on reload or create two callbacks for the same scheduled instant.
        if (bukkitCronTask != null) return;
        bukkitCronTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            if (scheduledBackupDue() && BackupUtil.doBackup(true) && !stopping) {
                Bukkit.getScheduler().runTask(this, () -> {
                    if (Bukkit.getServer().getOnlinePlayers().isEmpty())
                        playersWereOnSinceLastBackup.set(false);
                });
            }
        }, 20, 20);
    }

    // A reload must publish the schedule and player policy together. Never
    // hold this lock over the backup itself or any waits for the main thread.
    private synchronized boolean scheduledBackupDue() {
        if (!configured || stopping || !CronUtil.run()) return false;
        if (isInBackup.get()) {
            getLogger().warning("A backup was scheduled to happen now, but a backup was detected to be in progress. Skipping...");
            return false;
        }
        if (onlyBackupIfPlayersWereOn && !playersWereOnSinceLastBackup.get()) {
            getLogger().info("No players were detected to have joined since the last backup or server start, skipping backup...");
            return false;
        }
        return true;
    }

    @Override
    public void onEnable() {
        stopping = false;
        configured = false;
        getLogger().info("Initializing eBackup...");
        try {
            loadPlugin();
            getServer().getPluginManager().registerEvents(this, this);
            this.getCommand("ebackup").setExecutor(this);
            try {
                new Metrics(this);
            } catch (NoClassDefFoundError ignored) {
                // Metrics are optional on legacy servers.
            }
            configured = true;
        } catch (RuntimeException | LinkageError e) {
            configured = false;
            getLogger().severe("Could not initialize eBackup. Check config.yml, backup directory and cron schedule. Disabling backups.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        getLogger().info("Plugin initialized!");
    }

    @Override
    public void onDisable() {
        stopping = true;
        resumeWorld(false);
        if (isInBackup.get() || isInUpload.get()) {
            getLogger().info("Any running tasks (uploads or backups) will now be cancelled due to the server shutdown.");
        }
        Bukkit.getScheduler().cancelTasks(this);
        bukkitCronTask = null;

        getLogger().info("Disabled eBackup!");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerJoin(PlayerJoinEvent e) {
        playersWereOnSinceLastBackup.set(true);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!configured || stopping) {
            sender.sendMessage(ChatColor.RED + "eBackup unavailable.");
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage(ChatColor.AQUA + "Do /ebackup help for help!");
            return true;
        }

        switch (args[0]) {
            case "help":
                sender.sendMessage(ChatColor.GRAY + "" + ChatColor.STRIKETHROUGH + "=====" + ChatColor.RESET + ChatColor.DARK_AQUA + " eBackup v" + getPlugin().getDescription().getVersion() + " Help " + ChatColor.RESET + ChatColor.GRAY + ChatColor.STRIKETHROUGH + "=====");
                sender.sendMessage(ChatColor.AQUA + "> " + ChatColor.GRAY + "/ebackup backup - Starts a backup of the server.");
                sender.sendMessage(ChatColor.AQUA + "> " + ChatColor.GRAY + "/ebackup backuplocal - Starts a backup of the server, but does not upload to FTP/SFTP.");
                sender.sendMessage(ChatColor.AQUA + "> " + ChatColor.GRAY + "/ebackup list - Lists the backups in the folder.");
                sender.sendMessage(ChatColor.AQUA + "> " + ChatColor.GRAY + "/ebackup stats - Shows disk space.");
                sender.sendMessage(ChatColor.AQUA + "> " + ChatColor.GRAY + "/ebackup testupload - Test uploading a file to FTP/SFTP without creating a backup.");
                sender.sendMessage(ChatColor.AQUA + "> " + ChatColor.GRAY + "/ebackup reload - Reloads the plugin settings from the config.");
                break;
            case "backup":
            case "backuplocal":
                if (isInBackup.get()) {
                    sender.sendMessage(ChatColor.RED + "A backup is currently in progress!");
                } else {
                    final boolean upload = "backup".equals(args[0]);
                    sender.sendMessage(ChatColor.GRAY + "Starting backup (check console logs for details)...");
                    status.submit(false, action -> Bukkit.getScheduler().runTaskAsynchronously(this, action), () -> {
                        boolean ok = BackupUtil.doBackup(upload);
                        if (!stopping) Bukkit.getScheduler().runTask(this, () -> sender.sendMessage(ok
                                ? ChatColor.GRAY + "Local backup complete. Check console for skipped files."
                                : ChatColor.RED + "Backup failed or already running. Check console."));
                    });
                }
                break;
            case "list":
                sender.sendMessage(ChatColor.AQUA + "Local Backups:");
                for (File f : getPlugin().backupPath.listFiles()) {
                    sender.sendMessage(ChatColor.GRAY + "- " + f.getName());
                }
                break;
            case "stats":
                sender.sendMessage(ChatColor.GRAY + "" + ChatColor.STRIKETHROUGH + "=====" + ChatColor.RESET + ChatColor.DARK_AQUA + " Disk Stats " + ChatColor.RESET + ChatColor.GRAY + ChatColor.STRIKETHROUGH + "=====");
                sender.sendMessage(ChatColor.AQUA + "Total size: " + ChatColor.GRAY + (getPlugin().backupPath.getTotalSpace()/1024/1024/1024) + "GB");
                sender.sendMessage(ChatColor.AQUA + "Space usable: " + ChatColor.GRAY + (getPlugin().backupPath.getUsableSpace()/1024/1024/1024) + "GB");
                sender.sendMessage(ChatColor.AQUA + "Space free: " + ChatColor.GRAY + (getPlugin().backupPath.getFreeSpace()/1024/1024/1024) + "GB");
                break;
            case "testupload":
                sender.sendMessage(ChatColor.GRAY + "Starting upload test...");
                if (sender instanceof Player) {
                    sender.sendMessage(ChatColor.AQUA + "Please check the console for the upload status!");
                }
                BackupUtil.testUpload();
                break;
            case "reload":
                synchronized (this) {
                    if (isInBackup.get() || isInUpload.get()) {
                        sender.sendMessage(ChatColor.RED + "Wait for the current backup or upload before reloading.");
                        return true;
                    }
                    sender.sendMessage(ChatColor.GRAY + "Starting plugin reload...");
                    try {
                        loadPlugin();
                    } catch (IllegalStateException e) {
                        sender.sendMessage(ChatColor.RED + "Reload failed. Check config.yml, backup directory and cron schedule.");
                        return true;
                    }
                    sender.sendMessage(ChatColor.GRAY + "Reloaded eBackup!");
                }
                break;
            default:
                sender.sendMessage(ChatColor.AQUA + "Do /ebackup help for help!");
                break;
        }
        return true;
    }

    public static eBackup getPlugin() {
        return (eBackup) Bukkit.getPluginManager().getPlugin("eBackup");
    }

}
