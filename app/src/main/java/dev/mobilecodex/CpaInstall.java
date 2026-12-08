package dev.mobilecodex;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.HttpsURLConnection;

/** Explicit-tap pinned download/private staging. No archive-controlled pathname reaches disk. */
final class CpaInstall {
    static final String VERSION = "8.1.18";
    static final String SOURCE = "https://github.com/router-for-me/CLIProxyAPI/releases/download/v8.1.18/CLIProxyAPI_8.1.18_linux_aarch64_no-plugin.tar.gz";
    static final long DOWNLOAD_BYTES = 25947315L, EXECUTABLE_BYTES = 76939426L;
    static final long REQUIRED_FREE_BYTES = CpaArchive.COMPRESSED_LIMIT + 2 * CpaArchive.BINARY_LIMIT + (8L << 20);
    interface Progress { void onProgress(long bytes, long expected); }
    static final class Job implements CpaArchive.Cancellation {
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile HttpURLConnection connection;
        volatile Process process;
        volatile boolean timedOut;
        void timeout() { timedOut = true; cancel(); }
        CpaArchive.Cancellation external = CpaArchive.NEVER;
        @Override public boolean cancelled() { return cancelled.get() || external.cancelled(); }
        void cancel() {
            cancelled.set(true);
            HttpURLConnection h = connection;
            if (h != null) h.disconnect();
            Process p = process;
            if (p != null) p.destroy(); // only the exact owned staging/installation handle
        }
    }
    static final class Stage implements AutoCloseable {
        final File directory, archive, binary;
        String binaryDigest;
        Stage(File directory) { this.directory = directory; archive = new File(directory, "archive.tar.gz"); binary = new File(directory, "cli-proxy-api"); }
        @Override public void close() throws IOException {
            // Only these constant files in this invocation's exclusively created directory.
            if (archive.exists() && !archive.delete()) throw new IOException("staging_cleanup");
            if (binary.exists() && !binary.delete()) throw new IOException("staging_cleanup");
            if (directory.exists() && !directory.delete()) throw new IOException("staging_cleanup");
        }
    }
    private CpaInstall() {}

    static Stage prepare(Context c, Job job, Progress progress) throws IOException {
        CpaArchive.check(job);
        boolean arm64 = false;
        for (String abi : android.os.Build.SUPPORTED_ABIS) if ("arm64-v8a".equals(abi)) arm64 = true;
        if (!arm64) throw new IOException("unsupported_abi");
        File parent = new File(c.getNoBackupFilesDir(), "cpa-staging");
        privateDirectory(parent);
        if (parent.getUsableSpace() < REQUIRED_FREE_BYTES) throw new IOException("insufficient_storage");
        File directory = new File(parent, "stage-" + UUID.randomUUID());
        try { Os.mkdir(directory.getPath(), 0700); }
        catch (Exception failure) { throw new IOException("staging_create"); }
        Stage stage = new Stage(directory);
        boolean success = false;
        ScheduledExecutorService deadline = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cpa-download-deadline"); t.setDaemon(true); return t;
        });
        deadline.schedule(job::timeout, 120, TimeUnit.SECONDS);
        try {
            download(stage.archive, job, progress);
            CpaArchive.check(job);
            try (InputStream in = new FileInputStream(stage.archive); FileOutputStream out = exclusive(stage.binary, 0600)) {
                CpaArchive.extract(in, out, job);
                out.getFD().sync();
            }
            CpaArchive.check(job);
            stage.binaryDigest = binaryDigest(stage.binary, job);
            success = true;
            return stage;
        } finally {
            deadline.shutdownNow();
            job.connection = null;
            if (!success) stage.close();
        }
    }

    static void privateDirectory(File directory) throws IOException {
        try {
            if (!directory.exists()) Os.mkdir(directory.getPath(), 0700);
            StructStat stat = Os.lstat(directory.getPath());
            if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_uid != android.os.Process.myUid()
                    || !directory.getCanonicalFile().equals(directory.getAbsoluteFile())) throw new IOException("private_path");
            Os.chmod(directory.getPath(), 0700);
        } catch (IOException failure) { throw failure; }
        catch (Exception failure) { throw new IOException("private_path"); }
    }

    static FileOutputStream exclusive(File file, int mode) throws IOException {
        try {
            FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_WRONLY | OsConstants.O_CREAT
                    | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW, mode);
            return new FileOutputStream(fd);
        } catch (Exception failure) { throw new IOException("private_file"); }
    }

    private static void download(File file, Job job, Progress progress) throws IOException {
        URL url = new URL(SOURCE);
        for (int redirect = 0; redirect <= 5; redirect++) {
            CpaArchive.check(job);
            if (!allowed(url)) throw new IOException("download_origin");
            HttpsURLConnection h = (HttpsURLConnection) url.openConnection(Proxy.NO_PROXY);
            job.connection = h;
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(3000); h.setReadTimeout(15000);
            h.setUseCaches(false); h.setRequestProperty("Accept-Encoding", "identity");
            try {
                int status = h.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = h.getHeaderField("Location");
                    if (location == null || location.length() > 8192 || redirect == 5) throw new IOException("download_redirect");
                    url = new URL(url, location);
                    continue;
                }
                if (status != 200) throw new IOException("download_status");
                String encoding = h.getHeaderField("Content-Encoding");
                if (encoding != null && !encoding.equalsIgnoreCase("identity")) throw new IOException("download_encoding");
                long declared = h.getContentLengthLong();
                if (declared > CpaArchive.COMPRESSED_LIMIT || declared == 0) throw new IOException("download_size");
                MessageDigest digest;
                try { digest = MessageDigest.getInstance("SHA-256"); }
                catch (Exception failure) { throw new IOException("digest_unavailable"); }
                long total = 0, lastProgress = 0;
                try (InputStream in = h.getInputStream(); FileOutputStream out = exclusive(file, 0600)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        CpaArchive.check(job);
                        total += count;
                        if (total > CpaArchive.COMPRESSED_LIMIT) throw new IOException("download_size");
                        out.write(buffer, 0, count); digest.update(buffer, 0, count);
                        if (progress != null && total - lastProgress >= (256 << 10)) {
                            progress.onProgress(total, DOWNLOAD_BYTES); lastProgress = total;
                        }
                    }
                    out.getFD().sync();
                }
                if (declared >= 0 && declared != total) throw new IOException("download_truncated");
                if (!CpaArchive.hex(digest.digest()).equals(CpaArchive.SHA256)) throw new IOException("archive_digest");
                if (progress != null) progress.onProgress(total, DOWNLOAD_BYTES);
                return;
            } finally {
                h.disconnect();
                job.connection = null;
            }
        }
        throw new IOException("download_redirect");
    }

    static String binaryDigest(File file, CpaArchive.Cancellation cancel) throws IOException {
        try {
            StructStat st = Os.lstat(file.getPath());
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_size < 64 || st.st_size > CpaArchive.BINARY_LIMIT)
                throw new IOException("binary_file");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
            try (InputStream in = new FileInputStream(fd)) {
                byte[] buffer = new byte[8192]; long size = 0; int n;
                while ((n = in.read(buffer)) != -1) {
                    CpaArchive.check(cancel); size += n;
                    if (size > CpaArchive.BINARY_LIMIT) throw new IOException("binary_limit");
                    digest.update(buffer, 0, n);
                }
                if (size != st.st_size) throw new IOException("binary_changed");
            }
            return CpaArchive.hex(digest.digest());
        } catch (IOException failure) { throw failure; }
        catch (Exception failure) { throw new IOException("binary_file"); }
    }

    static boolean allowed(URL url) {
        String host = url.getHost();
        return "https".equalsIgnoreCase(url.getProtocol()) && (url.getPort() == -1 || url.getPort() == 443)
                && url.getUserInfo() == null && url.getRef() == null
                && ("github.com".equals(host) || "release-assets.githubusercontent.com".equals(host)
                || "objects.githubusercontent.com".equals(host));
    }
}
