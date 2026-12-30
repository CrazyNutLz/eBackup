package dev.espi.ebackup;

import com.jcraft.jsch.*;
import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.bukkit.Bukkit;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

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

public class BackupUtil {

    // Retention runs only after a completed local backup. Restrict it to this filename pattern.
    static void prune(File latest, int maximum, String format, String dateFormat, java.util.logging.Logger log) {
        if (maximum <= 0 || !format.contains("{DATE}")) return;
        File[] list = latest.getParentFile().listFiles();
        if (list == null) return;
        String prefix = format.substring(0, format.indexOf("{DATE}"));
        String suffix = format.substring(format.indexOf("{DATE}") + 6) + ".zip";
        SimpleDateFormat parser = new SimpleDateFormat(dateFormat);
        parser.setLenient(false);
        List<File> older = new ArrayList<>();
        for (File file : list) {
            String name = file.getName();
            if (file.equals(latest) || !file.isFile() || !name.startsWith(prefix) ||
                    !name.endsWith(suffix) || name.length() <= prefix.length() + suffix.length()) continue;
            try {
                String text = name.substring(prefix.length(), name.length() - suffix.length());
                if (parser.format(parser.parse(text)).equals(text)) older.add(file);
            } catch (java.text.ParseException ignored) {
                // User archive, not managed by this backup pattern.
            }
        }
        older.sort(Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        for (int i = 0; i <= older.size() - maximum; i++) {
            File old = older.get(i);
            if (!old.delete()) log.warning("Could not remove expired backup " + old.getName());
        }
    }

    /** Async entry point. Returns false on failure so a scheduled run can be retried next time. */
    public static boolean doBackup(boolean uploadToServer) {
        eBackup plugin = eBackup.getPlugin();
        if (plugin == null || !plugin.tryStartBackup()) return false;
        long start = System.nanoTime();
        boolean localOk = false;
        try {
            plugin.getLogger().info("Starting backup...");
            WorldBackups worlds = new WorldBackups(plugin);
            List<File> ignore = new ArrayList<>(plugin.ignoredFiles);
            File[] plugins = new File("plugins").listFiles();
            if (plugins == null) throw new IOException("Cannot list plugins directory");
            for (File f : plugins) {
                if ((!plugin.backupPluginJars && f.getName().endsWith(".jar")) ||
                        (!plugin.backupPluginConfs && f.isDirectory())) ignore.add(f);
            }
            String date = new SimpleDateFormat(plugin.backupDateFormat).format(new Date());
            String name = plugin.backupFormat.replace("{DATE}", date) + ".zip";
            File dest = new File(plugin.backupPath, name).getAbsoluteFile();
            int skipped = BackupArchive.create(new File("."), dest, plugin.compressionLevel, ignore,
                    () -> !plugin.stopping, plugin.getLogger(), archive -> {
                        worlds.write(archive);
                        plugin.getLogger().info("Backing up other files...");
                        archive.addRemaining();
                    });
            plugin.getLogger().info("Local backup complete! " + name + " in " +
                    (System.nanoTime() - start) / 1_000_000 + " ms; skipped=" + skipped);
            prune(dest, plugin.maxBackups, plugin.backupFormat, plugin.backupDateFormat, plugin.getLogger());
            localOk = true;
            if (uploadToServer && plugin.ftpEnable) uploadTask(dest.getPath(), false);
            return true;
        } catch (Exception ex) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Backup failed", ex);
            return false;
        } finally {
            plugin.status.finish(localOk);
            plugin.isInBackup.set(false);
        }
    }

    public static void testUpload() {
        try {
            File temp = new File(eBackup.getPlugin().getDataFolder() + "/uploadtest.txt");
            temp.createNewFile();
            uploadTask(temp.toString(), true);
        } catch (Exception e) {
            e.printStackTrace();
            eBackup.getPlugin().getLogger().warning("Error creating temporary file.");
        }
    }

    private static void uploadTask(String fileName, boolean testing) {
        if (eBackup.getPlugin().isInUpload.get()) {
            eBackup.getPlugin().getLogger().warning("A upload was scheduled to happen now, but an upload was detected to be in progress. Skipping...");
            return;
        }

        boolean isSFTP = eBackup.getPlugin().ftpType.equals("sftp"), isFTP = eBackup.getPlugin().ftpType.equals("ftp");
        if (!isSFTP && !isFTP) {
            eBackup.getPlugin().getLogger().warning("Invalid upload type specified (only ftp/sftp accepted). Skipping upload...");
            return;
        }

        eBackup.getPlugin().getLogger().info(String.format("Starting upload of %s to %s server...", fileName, isSFTP ? "SFTP" : "FTP"));
        eBackup owner = eBackup.getPlugin();
        owner.status.submit(true, action -> Bukkit.getScheduler().runTaskAsynchronously(owner, action), () -> {
            try {
                owner.isInUpload.set(true);

                File f = new File(fileName);
                if (isSFTP) {
                    uploadSFTP(f, testing);
                } else {
                    uploadFTP(f, testing);
                }

                // delete testing file
                if (testing) {
                    f.delete();
                    eBackup.getPlugin().getLogger().info("Test upload successful!");
                } else {
                    eBackup.getPlugin().getLogger().info("Upload of " + fileName + " has succeeded!");
                }
            } catch (Exception e) {
                e.printStackTrace();
                eBackup.getPlugin().getLogger().info("Upload of " + fileName + " has failed.");
            } finally {
                owner.isInUpload.set(false);
            }
        });
    }

    private static void uploadSFTP(File f, boolean testing) throws JSchException, SftpException {
        JSch jsch = new JSch();

        // ssh key auth if enabled
        if (eBackup.getPlugin().useSftpKeyAuth) {
            if (eBackup.getPlugin().sftpPrivateKeyPassword.equals("")) {
                jsch.addIdentity(eBackup.getPlugin().sftpPrivateKeyPath);
            } else {
                jsch.addIdentity(eBackup.getPlugin().sftpPrivateKeyPath, eBackup.getPlugin().sftpPrivateKeyPassword);
            }
        }

        Session session = jsch.getSession(eBackup.getPlugin().ftpUser, eBackup.getPlugin().ftpHost, eBackup.getPlugin().ftpPort);
        // password auth if using password
        if (!eBackup.getPlugin().useSftpKeyAuth) {
            session.setPassword(eBackup.getPlugin().ftpPass);
        }
        session.setConfig("StrictHostKeyChecking", "no");
        session.connect();

        Channel channel = session.openChannel("sftp");
        channel.connect();
        ChannelSftp sftpChannel = (ChannelSftp) channel;
        sftpChannel.put(f.getAbsolutePath(), eBackup.getPlugin().ftpPath);

        if (testing) {
            // delete testing file
            sftpChannel.rm(eBackup.getPlugin().ftpPath + "/" + f.getName());
        }

        sftpChannel.exit();
        session.disconnect();

        if (!testing) {
            deleteAfterUpload(f);
        }
    }

    private static void uploadFTP(File f, boolean testing) throws IOException {
        FTPClient ftpClient = new FTPClient();
        ftpClient.setAutodetectUTF8(true);
        try (FileInputStream fio = new FileInputStream(f)) {
            ftpClient.setDataTimeout(180 * 1000);
            ftpClient.setConnectTimeout(180 * 1000);
            ftpClient.setDefaultTimeout(180 * 1000);
            ftpClient.setControlKeepAliveTimeout(60);

            ftpClient.connect(eBackup.getPlugin().ftpHost, eBackup.getPlugin().ftpPort);
            ftpClient.enterLocalPassiveMode();

            ftpClient.login(eBackup.getPlugin().ftpUser, eBackup.getPlugin().ftpPass);
            ftpClient.setUseEPSVwithIPv4(true);

            ftpClient.changeWorkingDirectory(eBackup.getPlugin().ftpPath);
            ftpClient.setFileType(FTP.BINARY_FILE_TYPE);
            ftpClient.setBufferSize(1024 * 1024 * 16);

            if (ftpClient.storeFile(f.getName(), fio)) {
                if (testing) {
                    // delete testing file
                    ftpClient.deleteFile(f.getName());
                } else {
                    deleteAfterUpload(f);
                }
            } else {
                // ensure that an error message is printed if the file cannot be stored
                throw new IOException();
            }
        } finally {
            try {
                ftpClient.disconnect();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    private static void deleteAfterUpload(File f) {
        if (eBackup.getPlugin().deleteAfterUpload) {
            Bukkit.getScheduler().runTaskAsynchronously(eBackup.getPlugin(), () -> {
                if (f.delete()) {
                    eBackup.getPlugin().getLogger().info("Successfully deleted " + f.getName() + " after upload.");
                } else {
                    eBackup.getPlugin().getLogger().warning("Unable to delete " + f.getName() + " after upload.");
                }
            });
        }
    }

}
