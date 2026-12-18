package com.jeep.claudecode

import android.content.Context
import android.content.res.AssetManager
import android.net.ConnectivityManager
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlin.math.max
import kotlin.math.min
import org.tukaani.xz.XZInputStream

/**
 * The Linux userland Claude Code runs in, inside this app: Debian (with Claude Code, Python and
 * git) run directly in the phone's Linux kernel via root chroot (no proot / ptrace); Claude Code
 * itself is downloaded into it by claude-update. Built by scripts in code/runtime in CI; the userland
 * (rootfs.tar.xz) is downloaded from where CI published it (assets/runtime/rootfs.url), once per
 * userland, unless the APK carries it (a build of its own).
 */
class Userland(context: Context) {
    private val context: Context = context.applicationContext
    @JvmField val base: File = this.context.filesDir
    @JvmField val rootfs = File(base, "rootfs")
    @JvmField val tmp = File(base, "tmp")
    @JvmField val log = File(base, "runtime.log")
    private val chrootExec = File(base, CHROOT_EXEC)

    /** The id of the userland in this APK; null when the APK carries none (a local build). */
    fun bundled(): String? = try {
        read(context.assets.open("runtime/id")).trim()
    } catch (e: IOException) {
        null
    }

    private fun marker() = File(rootfs, ".ccapp-runtime")

    /** The userland in this APK is unpacked, and Claude Code is in it. */
    fun ready(): Boolean = unpacked() && hasClaude()

    private fun unpacked(): Boolean {
        val id = bundled() ?: return false
        return try {
            id == read(FileInputStream(marker())).trim()
        } catch (e: IOException) {
            false
        }
    }

    /** /usr/local/bin/claude is there (a link followed inside the userland). */
    private fun hasClaude(): Boolean {
        var f = File(rootfs, "usr/local/bin/claude")
        try {
            val to = Os.readlink(f.path)
            f = if (to.startsWith("/")) File(rootfs, to.substring(1)) else File(f.parentFile, to)
        } catch (notLink: ErrnoException) {
            // the file itself
        }
        return f.isFile
    }

    /**
     * Installs Claude Code from Anthropic's releases with the userland's claude-update (the
     * latest, checked against its manifest), telling how far the download is.
     */
    @Throws(IOException::class)
    private fun installClaude(status: (String) -> Unit) {
        status("下载 Claude Code")
        val pb = ProcessBuilder(command("/usr/local/bin/claude-update"))
        env(pb)
        pb.directory(base)
        pb.redirectErrorStream(true)
        val p = pb.start()
        val line = StringBuilder()
        val tail = StringBuilder()
        val percent = Pattern.compile("^\\s*(\\d{1,3})\\s+\\S+\\s+\\d")
        try {
            InputStreamReader(p.inputStream, Charsets.UTF_8).use { input ->
                while (true) {
                    val c = input.read()
                    if (c < 0) break
                    if (c != '\r'.code && c != '\n'.code) {
                        line.append(c.toChar())
                        continue
                    }
                    // curl's progress: "  45  180M   45 81.2M ..." on one line, rewritten with \r
                    val m = percent.matcher(line)
                    if (m.find()) status("下载 Claude Code " + m.group(1) + "%")
                    else if (line.isNotEmpty()) tail.append(line).append('\n')
                    line.setLength(0)
                }
            }
            try {
                if (p.waitFor() != 0 || !hasClaude()) {
                    val t = tail.toString().trim()
                    throw IOException("没能装上 Claude Code" + if (t.isEmpty()) "" else "：" + t.substring(max(0, t.length - 300)))
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("被打断了")
            }
        } finally {
            if (p.isAlive) p.destroyForcibly()
        }
    }

    /**
     * Unpacks the userland over what is there (files in /root and installed packages stay),
     * downloading the userland first when the APK does not carry it. Tells how far it is.
     */
    @Throws(IOException::class)
    fun install(status: (String) -> Unit) {
        val id = bundled() ?: throw IOException("这个安装包里没有运行环境")
        if (!unpacked()) unpack(id, status)
        if (!hasClaude()) installClaude(status)
    }

    @Throws(IOException::class)
    private fun unpack(id: String, status: (String) -> Unit) {
        val assets = context.assets
        val inApk = try {
            assets.open("runtime/rootfs.tar.xz").close()
            true
        } catch (e: IOException) {
            false
        }
        val download = File(base, "rootfs-$id.tar.xz")
        if (!inApk) fetch(read(assets.open("runtime/rootfs.url")).trim(), read(assets.open("runtime/rootfs.sha256")).trim(), download, status)
        mkdirs(tmp)
        marker().delete()
        if (rootfs.isDirectory) {
            // Existing rootfs OS directories can contain uid=0 files created inside chroot
            // (apk/apt) or non-symlink /bin,/lib from Alpine that the app UID cannot overwrite
            // directly; clean OS directories first while preserving user data (/root, /home, /tmp).
            status("清理旧运行环境…")
            cleanOsDirs()
        }
        val total = if (inApk) assetLength(assets, "runtime/rootfs.tar.xz") else download.length()
        val source = if (inApk) assets.open("runtime/rootfs.tar.xz", AssetManager.ACCESS_STREAMING) else FileInputStream(download)
        val raw = object : FilterInputStream(source) {
            private var done = 0L
            private var shown = -1

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) {
                    done += n
                    val p = (done * 100 / max(1, total)).toInt()
                    if (p != shown) {
                        shown = p
                        status("解压 $p%")
                    }
                }
                return n
            }
        }
        BufferedInputStream(XZInputStream(BufferedInputStream(raw, 1 shl 16)), 1 shl 16).use { untar(it, rootfs) }
        download.delete()
        ensureDir(File(rootfs, "root/work"))
        ensureDir(File(rootfs, "opt/ccapp"))
        FileOutputStream(marker()).use { it.write(id.toByteArray()) }
    }

    @Throws(IOException::class)
    private fun cleanOsDirs() {
        val root = rootfs.canonicalPath
        val uid = android.os.Process.myUid()
        val sb = StringBuilder()
        sb.append("ROOTFS=").append(shellQuote(root)).append('\n')
        sb.append("rm -f \"\$ROOTFS/.ccapp-runtime\"\n")
        sb.append("for d in bin sbin lib lib64 usr etc var opt run boot media mnt srv; do\n")
        sb.append("  rm -rf \"\$ROOTFS/\$d\"\n")
        sb.append("done\n")
        sb.append("chown ").append(uid).append(':').append(uid).append(" \"\$ROOTFS\" 2>/dev/null || true\n")
        sb.append("[ -d \"\$ROOTFS/root\" ] && chown ").append(uid).append(':').append(uid).append(" \"\$ROOTFS/root\" 2>/dev/null || true\n")
        if (suCapture(sb.toString(), 30) == null) {
            throw IOException("清理旧运行环境失败：请授予 Root 权限")
        }
    }

    /**
     * Downloads the userland to the file, going on from what an earlier try left there, and checks
     * it against its SHA-256; a file that does not match is deleted, to start over next time.
     */
    @Throws(IOException::class)
    private fun fetch(url: String, sha256: String, to: File, status: (String) -> Unit) {
        // Another userland's download, left from before, is of no use now.
        base.listFiles { _, n -> n.startsWith("rootfs-") && n.endsWith(".tar.xz") && n != to.name }?.forEach { it.delete() }
        // A connection that drops is taken up again where it stopped, a few times before giving up.
        var attempt = 1
        while (true) {
            try {
                if (fetchRest(url, to, status)) break
                throw IOException("下载中断")
            } catch (e: IOException) {
                if (attempt >= 5) throw IOException("下载运行环境失败：" + e.message, e)
                status("网络断了，正在重连…")
                try {
                    Thread.sleep(2000L * attempt)
                } catch (i: InterruptedException) {
                    throw IOException("已取消")
                }
            }
            attempt++
        }
        status("校验…")
        if (!sha256.equals(sha256(to), ignoreCase = true)) {
            to.delete()
            throw IOException("下载的运行环境不完整，请重试")
        }
    }

    // ---- running ----

    @Throws(IOException::class)
    fun command(vararg args: String): List<String> = command(false, *args)

    /**
     * The native root chroot command running args (inside the userland, as real uid=0 in /root,
     * with no proot/ptrace); the host environment for it is in [env].
     */
    @Throws(IOException::class)
    fun command(checkRoot: Boolean, vararg args: String): List<String> {
        prepare()
        if (checkRoot && !hasRoot()) {
            throw IOException("未获得 Root 权限：请在 KernelSU / SukiSU / Magisk 中授予本应用 Root 权限")
        }
        val inner = StringBuilder()
        inner.append("/system/bin/sh ")
            .append(shellQuote(chrootExec.path))
            .append(' ')
            .append(shellQuote(rootfs.path))
            .append(' ')
            .append(android.os.Process.myUid())
        for (a in args) inner.append(' ').append(shellQuote(a))
        return listOf("/system/bin/sh", "-c", "exec su -c " + shellQuote(inner.toString()))
    }

    fun env(pb: ProcessBuilder) {
        pb.environment().clear()
        for (kv in env()) {
            val eq = kv.indexOf('=')
            pb.environment()[kv.substring(0, eq)] = kv.substring(eq + 1)
        }
    }

    /** Host environment for launching su + chroot, as KEY=value. */
    fun env(): Array<String> = arrayOf("PATH=$HOST_PATH", "HOME=" + base.path)

    /**
     * Writes the host helper script that enters an isolated mount namespace (unshare -m),
     * bind-mounts Linux virtual filesystems and Android host directories with real root
     * permissions, and execs into the Debian rootfs via kernel chroot.
     */
    @Throws(IOException::class)
    private fun writeChrootExec() {
        val script = "#!/system/bin/sh\n" +
            "set -eu\n" +
            "ROOTFS=\"\$1\"\n" +
            "APP_UID=\"\$2\"\n" +
            "shift 2\n" +
            "\n" +
            "if [ \"\${1:-}\" != \"--in-ns\" ]; then\n" +
            "  if command -v unshare >/dev/null 2>&1 && unshare -m true 2>/dev/null; then\n" +
            "    exec unshare -m /system/bin/sh \"\$0\" \"\$ROOTFS\" \"\$APP_UID\" --in-ns \"\$@\"\n" +
            "  elif command -v toybox >/dev/null 2>&1 && toybox unshare -m true 2>/dev/null; then\n" +
            "    exec toybox unshare -m /system/bin/sh \"\$0\" \"\$ROOTFS\" \"\$APP_UID\" --in-ns \"\$@\"\n" +
            "  else\n" +
            "    echo 'chroot-exec: unshare -m not available; refusing to mount in shared host namespace' >&2\n" +
            "    exit 1\n" +
            "  fi\n" +
            "else\n" +
            "  shift\n" +
            "fi\n" +
            "\n" +
            "# Fail-closed mount namespace isolation: Android's /data is a shared mount group,\n" +
            "# and toybox's mount does NOT recursively apply rslave/rprivate. Use static busybox\n" +
            "# (or KSU/APatch/Magisk busybox, or legacy musl busybox) for real MS_REC|MS_SLAVE + MS_REC|MS_PRIVATE\n" +
            "# before creating any bind mounts under \$ROOTFS.\n" +
            "BB=\"\"\n" +
            "for cand in \"\$ROOTFS/usr/bin/busybox\" \"\$ROOTFS/bin/busybox\" /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do\n" +
            "  if [ -x \"\$cand\" ] && \"\$cand\" true 2>/dev/null; then\n" +
            "    BB=\"\$cand\"\n" +
            "    break\n" +
            "  fi\n" +
            "done\n" +
            "if [ -n \"\$BB\" ]; then\n" +
            "  \"\$BB\" mount --make-rslave /\n" +
            "  \"\$BB\" mount --make-rprivate /\n" +
            "else\n" +
            "  LD=\"\$ROOTFS/lib/ld-musl-aarch64.so.1\"\n" +
            "  [ -x \"\$LD\" ] || LD=\"\$ROOTFS/lib/ld-musl-x86_64.so.1\"\n" +
            "  if [ -x \"\$LD\" ] && [ -x \"\$ROOTFS/bin/busybox\" ]; then\n" +
            "    \"\$LD\" \"\$ROOTFS/bin/busybox\" mount --make-rslave /\n" +
            "    \"\$LD\" \"\$ROOTFS/bin/busybox\" mount --make-rprivate /\n" +
            "  else\n" +
            "    echo 'chroot-exec: no busybox available for recursive mount isolation' >&2\n" +
            "    exit 1\n" +
            "  fi\n" +
            "fi\n" +
            "\n" +
            "bind_dir() {\n" +
            "  src=\"\$1\"\n" +
            "  dst=\"\$ROOTFS\$2\"\n" +
            "  [ -d \"\$src\" ] || return 0\n" +
            "  mkdir -p \"\$dst\" 2>/dev/null || true\n" +
            "  mount --bind \"\$src\" \"\$dst\" 2>/dev/null || mount -o bind \"\$src\" \"\$dst\" 2>/dev/null || true\n" +
            "}\n" +
            "\n" +
            "rbind_dir() {\n" +
            "  src=\"\$1\"\n" +
            "  dst=\"\$ROOTFS\$2\"\n" +
            "  [ -d \"\$src\" ] || return 0\n" +
            "  mkdir -p \"\$dst\" 2>/dev/null || true\n" +
            "  mount --rbind \"\$src\" \"\$dst\" 2>/dev/null || mount -o rbind \"\$src\" \"\$dst\" 2>/dev/null || bind_dir \"\$src\" \"\$2\"\n" +
            "}\n" +
            "\n" +
            "bind_dir /dev /dev\n" +
            "bind_dir /dev/pts /dev/pts\n" +
            "bind_dir /dev/binderfs /dev/binderfs\n" +
            "bind_dir /proc /proc\n" +
            "bind_dir /sys /sys\n" +
            "mkdir -p \"\$ROOTFS/dev/shm\" 2>/dev/null || true\n" +
            "mount -t tmpfs tmpfs \"\$ROOTFS/dev/shm\" 2>/dev/null || bind_dir \"\$ROOTFS/tmp\" /dev/shm\n" +
            "\n" +
            "bind_dir /system /system\n" +
            "rbind_dir /apex /apex\n" +
            "bind_dir /linkerconfig /linkerconfig\n" +
            "bind_dir /vendor /vendor\n" +
            "bind_dir /product /product\n" +
            "bind_dir /system_ext /system_ext\n" +
            "bind_dir /odm /odm\n" +
            "bind_dir /data /data\n" +
            "rbind_dir /storage /storage\n" +
            "if [ -d /storage/emulated/0 ]; then\n" +
            "  bind_dir /storage/emulated/0 /sdcard\n" +
            "elif [ -d /sdcard ]; then\n" +
            "  bind_dir /sdcard /sdcard\n" +
            "fi\n" +
            "\n" +
            "mkdir -p \"\$ROOTFS/root/.ccapp\" \"\$ROOTFS/root/.claude\" \"\$ROOTFS/root/work\" \"\$ROOTFS/tmp\" 2>/dev/null || true\n" +
            "chmod 1777 \"\$ROOTFS/tmp\" 2>/dev/null || true\n" +
            "if [ -n \"\$APP_UID\" ] && [ \"\$APP_UID\" != \"0\" ]; then\n" +
            "  chown \"\$APP_UID:\$APP_UID\" \"\$ROOTFS/root\" \"\$ROOTFS/root/.ccapp\" \"\$ROOTFS/root/.claude\" 2>/dev/null || true\n" +
            "  [ -e \"\$ROOTFS/root/.claude.json\" ] && chown \"\$APP_UID:\$APP_UID\" \"\$ROOTFS/root/.claude.json\" 2>/dev/null || true\n" +
            "  for p in \"\$ROOTFS/etc\" \"\$ROOTFS/etc/resolv.conf\" \"\$ROOTFS/etc/hosts\" \"\$ROOTFS/opt/ccapp\" \"\$ROOTFS/usr/local/bin\"; do\n" +
            "    [ -e \"\$p\" ] && chown \"\$APP_UID:\$APP_UID\" \"\$p\" 2>/dev/null || true\n" +
            "  done\n" +
            "fi\n" +
            "if [ ! -e \"\$ROOTFS/etc/tmpfiles.d/provision.conf\" ] && [ ! -L \"\$ROOTFS/etc/tmpfiles.d/provision.conf\" ]; then\n" +
            "  mkdir -p \"\$ROOTFS/etc/tmpfiles.d\" 2>/dev/null || true\n" +
            "  ln -sf /dev/null \"\$ROOTFS/etc/tmpfiles.d/provision.conf\" 2>/dev/null || true\n" +
            "fi\n" +
            "\n" +
            "CHROOT_BIN=\"\"\n" +
            "for cand in /system/bin/chroot /sbin/chroot /vendor/bin/chroot; do\n" +
            "  if [ -x \"\$cand\" ]; then CHROOT_BIN=\"\$cand\"; break; fi\n" +
            "done\n" +
            "if [ -z \"\$CHROOT_BIN\" ]; then\n" +
            "  CHROOT_BIN=\"\$(command -v chroot 2>/dev/null || true)\"\n" +
            "fi\n" +
            "\n" +
            "ENV_PATH=\"/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin:/system/bin:/system/xbin:/data/adb/ksu/bin:/data/adb/ap/bin\"\n" +
            "if [ -n \"\$CHROOT_BIN\" ]; then\n" +
            "  exec \"\$CHROOT_BIN\" \"\$ROOTFS\" /usr/bin/env -i \\\n" +
            "    HOME=/root USER=root LOGNAME=root PATH=\"\$ENV_PATH\" \\\n" +
            "    SHELL=/bin/bash LANG=C.UTF-8 TERM=xterm-256color TMPDIR=/tmp \\\n" +
            "    IS_SANDBOX=1 GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*' \\\n" +
            "    DISABLE_AUTOUPDATER=1 USE_BUILTIN_RIPGREP=0 \\\n" +
            "    CCAPP_UID=\"\$APP_UID\" CCAPP_GID=\"\$APP_UID\" CCAPP_RUNTIME=chroot \\\n" +
            "    /bin/sh -c 'cd /root && exec \"\$@\"' -- \"\$@\"\n" +
            "else\n" +
            "  exec toybox chroot \"\$ROOTFS\" /usr/bin/env -i \\\n" +
            "    HOME=/root USER=root LOGNAME=root PATH=\"\$ENV_PATH\" \\\n" +
            "    SHELL=/bin/bash LANG=C.UTF-8 TERM=xterm-256color TMPDIR=/tmp \\\n" +
            "    IS_SANDBOX=1 GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*' \\\n" +
            "    DISABLE_AUTOUPDATER=1 USE_BUILTIN_RIPGREP=0 \\\n" +
            "    CCAPP_UID=\"\$APP_UID\" CCAPP_GID=\"\$APP_UID\" CCAPP_RUNTIME=chroot \\\n" +
            "    /bin/sh -c 'cd /root && exec \"\$@\"' -- \"\$@\"\n" +
            "fi\n"
        if (replace(chrootExec, script)) chmod(chrootExec, 493) // 0755
    }

    /**
     * Convenience wrapper for scripts expecting `rish`: inside root chroot we already have real
     * uid=0 and direct access to /system, /apex and /linkerconfig, so run via /system/bin/sh.
     */
    @Throws(IOException::class)
    private fun writeRish() {
        val dir = File(rootfs, "opt/ccapp")
        ensureDir(dir)
        val env = StringBuilder()
        for ((k, v) in System.getenv()) {
            if (k.startsWith("ANDROID_") || k.endsWith("CLASSPATH") || k == "EXTERNAL_STORAGE") {
                env.append("export ").append(k).append("='").append(v.replace("'", "'\\''")).append("'\n")
            }
        }
        replace(File(dir, "android.env"), env.toString())
        installExecutable(File(rootfs, "usr/local/bin/rish"), "#!/bin/sh\n" +
            ". /opt/ccapp/android.env\n" +
            "export PATH=\"/system/bin:/system/xbin:/vendor/bin:/data/adb/ksu/bin:/data/adb/ap/bin:\$PATH\"\n" +
            "exec /system/bin/sh \"\$@\"\n")
    }

    /**
     * Per-start files: chroot launcher, DNS servers of the current network, hosts, and rish.
     * Each is replaced whole: programs running meanwhile read them.
     */
    @Throws(IOException::class)
    private fun prepare() {
        synchronized(PREPARING) { prepareFiles() }
    }

    @Throws(IOException::class)
    private fun prepareFiles() {
        mkdirs(tmp)
        writeChrootExec()
        writeRish()
        val dns = LinkedHashSet<String>()
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val n = cm.activeNetwork
            val lp = if (n == null) null else cm.getLinkProperties(n)
            lp?.dnsServers?.forEach { a -> a.hostAddress?.let { dns.add(it) } }
        } catch (ignored: RuntimeException) {
            // fallbacks below
        }
        dns.add("8.8.8.8")
        val resolv = StringBuilder()
        for (d in dns) if (!d.contains("%")) resolv.append("nameserver ").append(d).append('\n')
        replace(File(rootfs, "etc/resolv.conf"), resolv.toString())
        replace(File(rootfs, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
    }

    @Throws(IOException::class)
    fun writeBridge() {
        replace(File(rootfs, "opt/ccapp/bridge.py"), read(context.assets.open("bridge.py")))
    }

    /** A file inside the userland, by its path there (including bind-mounted /sdcard and /storage). */
    fun file(path: String?): File {
        if (path == null) return rootfs
        if (path == "/sdcard" || path.startsWith("/sdcard/")) {
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null) {
                val rel = if (path.length > 8) path.substring(8) else ""
                return if (rel.isEmpty()) ext else File(ext, rel)
            }
        }
        if (path == "/storage" || path.startsWith("/storage/")) {
            return File(path)
        }
        val f = File(rootfs, if (path.startsWith("/")) path.substring(1) else path)
        try {
            val basePath = rootfs.canonicalPath
            val resolved = f.canonicalPath
            if (resolved != basePath && !resolved.startsWith(basePath + File.separator)) return rootfs
        } catch (ignored: IOException) {
            if (path.contains("..")) return rootfs
        }
        return f
    }

    private fun readBridgePid(): Int = try {
        val pid = read(FileInputStream(file("$HOME/.ccapp/bridge.pid"))).trim().toInt()
        if (pid > 0) pid else 0
    } catch (e: IOException) {
        0
    } catch (e: NumberFormatException) {
        0
    }

    /** The running bridge's pid (it writes it), or 0: none, or a process that got its pid since. */
    fun bridgePid(): Int {
        val pid = readBridgePid()
        if (pid <= 0) return 0
        // Under root chroot the bridge runs as uid=0, so app uid cannot read /proc/<pid>/cmdline directly.
        val out = suCapture("grep -a -q bridge.py /proc/$pid/cmdline 2>/dev/null && echo ok", 3)
        if (out != null && out.contains("ok")) return pid
        return try {
            val cmd = read(FileInputStream("/proc/$pid/cmdline"))
            if (cmd.contains("bridge.py")) pid else 0
        } catch (e: IOException) {
            0
        }
    }

    /**
     * Stops the running bridge process (if bridge.pid still belongs to bridge.py) in one su call,
     * returning its pid or 0 when none was running. When waitForExit is true, waits up to 6 s for
     * SIGTERM before escalating to SIGKILL and waiting up to 2 s.
     */
    fun stopBridge(waitForExit: Boolean): Int {
        val pid = readBridgePid()
        if (pid <= 0) return 0
        val check = "grep -a -q bridge.py /proc/$pid/cmdline 2>/dev/null"
        var script = "$check || exit 0; echo running; kill -15 $pid 2>/dev/null || exit 0"
        if (waitForExit) {
            script += "; i=0; while [ \$i -lt 60 ]; do $check || exit 0; sleep 0.1; i=\$((i+1)); done; " +
                "kill -9 $pid 2>/dev/null || true; " +
                "i=0; while [ \$i -lt 20 ]; do $check || exit 0; sleep 0.1; i=\$((i+1)); done"
        }
        val out = suCapture(script, if (waitForExit) 12 else 4)
        return if (out != null && out.contains("running")) pid else 0
    }

    /** Sends a POSIX signal to the running root bridge process. */
    fun signalBridge(pid: Int, sig: Int) {
        if (pid <= 0) return
        suCapture("kill -$sig $pid 2>/dev/null || true", 3)
    }

    companion object {
        const val HOME = "/root"
        private const val CHROOT_EXEC = "chroot-exec.sh"
        private const val HOST_PATH = "/system/bin:/system/xbin:/vendor/bin:/sbin:/debug_ramdisk:/data/adb/ksu/bin:/data/adb/ap/bin"
        /** One at a time: the bridge's start and the terminal's may run together. */
        private val PREPARING = Any()

        /** Quotes a single argument for POSIX sh. */
        @JvmStatic
        fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

        /** Runs a short command as real root via su; returns stdout or null on error/timeout. */
        @JvmStatic
        fun suCapture(script: String, timeoutSec: Int): String? {
            var p: Process? = null
            return try {
                val pb = ProcessBuilder("/system/bin/sh", "-c", "exec su -c " + shellQuote(script))
                pb.environment()["PATH"] = HOST_PATH
                pb.redirectErrorStream(true)
                val proc = pb.start()
                p = proc
                val out = ByteArrayOutputStream()
                val reader = Thread({
                    try {
                        proc.inputStream.use { input -> copy(input, out) }
                    } catch (ignored: IOException) {
                        // process ended
                    }
                }, "su-capture")
                reader.isDaemon = true
                reader.start()
                if (!proc.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    return null
                }
                reader.join(1000)
                if (proc.exitValue() == 0) out.toString("UTF-8") else null
            } catch (e: IOException) {
                null
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } finally {
                if (p != null && p.isAlive) p.destroyForcibly()
            }
        }

        /** True when su grants real uid=0 root to this app. */
        @JvmStatic
        fun hasRoot(): Boolean {
            val out = suCapture("id -u", 5)
            return out != null && "0" == out.trim()
        }

        /** Downloads what the file lacks; true when it is all there. */
        @Throws(IOException::class)
        private fun fetchRest(from: String, to: File, status: (String) -> Unit): Boolean {
            var url = from
            var redirects = 0
            while (true) {
                val have = to.length()
                val http = URL(url).openConnection() as HttpURLConnection
                http.connectTimeout = 20_000
                http.readTimeout = 30_000
                http.instanceFollowRedirects = false
                if (have > 0) http.setRequestProperty("Range", "bytes=$have-")
                try {
                    val code = http.responseCode
                    if (code / 100 == 3 && redirects < 5) {
                        // GitHub sends release files from another host; followed here, keeping the range.
                        url = URL(URL(url), http.getHeaderField("Location")).toString()
                        redirects++
                        continue
                    }
                    if (code == 416) return true // all of it is here already
                    if (code != 200 && code != 206) throw IOException("HTTP $code")
                    val resumed = code == 206
                    val length = http.contentLengthLong
                    val total = if (length < 0) -1 else (if (resumed) have else 0) + length
                    var done = if (resumed) have else 0
                    var shown = -1
                    http.inputStream.use { input ->
                        FileOutputStream(to, resumed).use { out ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                done += n
                                val p = if (total > 0) (done * 100 / total).toInt() else 0
                                if (p != shown) {
                                    shown = p
                                    status(String.format(Locale.ROOT, "下载 %d%% · %.0f / %.0f MB", p, done / 1048576.0, total / 1048576.0))
                                }
                            }
                        }
                    }
                    return total < 0 || done >= total
                } finally {
                    http.disconnect()
                }
            }
        }

        @Throws(IOException::class)
        private fun sha256(f: File): String = try {
            FileInputStream(f).use { input ->
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
                md.digest().joinToString("") { String.format("%02x", it) }
            }
        } catch (e: NoSuchAlgorithmException) {
            throw IOException(e)
        }

        // ---- tar ----

        @Throws(IOException::class)
        private fun untar(input: InputStream, into: File) {
            val root = into.canonicalPath
            // Folders checked to be inside (a symbolic link made later may lead out: checked again).
            val inside = HashSet<String>()
            val restrictedDirs = LinkedHashMap<File, Int>()
            val header = ByteArray(512)
            var longName: String? = null
            var longLink: String? = null
            while (true) {
                if (!readFully(input, header)) break
                if (header[0].toInt() == 0) break // end of archive
                var name = field(header, 0, 100)
                val prefix = field(header, 345, 155)
                if (prefix.isNotEmpty()) name = "$prefix/$name"
                val mode = octal(header, 100, 8).toInt()
                val size = octal(header, 124, 12)
                val type = (header[156].toInt() and 0xFF).toChar()
                var link = field(header, 157, 100)
                if (type == 'L' || type == 'K' || type == 'x') {
                    val data = readData(input, size)
                    when (type) {
                        'L' -> longName = cstring(data)
                        'K' -> longLink = cstring(data)
                        else -> {
                            pax(data, "path")?.let { longName = it }
                            pax(data, "linkpath")?.let { longLink = it }
                        }
                    }
                    continue
                }
                longName?.let { name = it; longName = null }
                longLink?.let { link = it; longLink = null }
                while (name.startsWith("./")) name = name.substring(2)
                while (name.endsWith("/")) name = name.substring(0, name.length - 1)
                val target = File(into, name)
                // Only inside the userland: no "..", and no folder that a symbolic link leads elsewhere.
                if (!relative(name) || !within(target.parentFile!!, root, inside)) {
                    skip(input, (size + 511) / 512 * 512)
                    continue
                }
                val perm = mode and "7777".toInt(8)
                when (type) {
                    '5' -> {
                        if (!target.isDirectory || Files.isSymbolicLink(target.toPath())) {
                            remove(target)
                            mkdirs(target)
                        }
                        chmod(target, perm or 448) // perm | 0700 while extracting children
                        if ((perm and 448) != 448) restrictedDirs[target] = perm
                        else restrictedDirs.remove(target)
                    }
                    '2' -> {
                        if (isRealDir(target)) {
                            delete(target)
                            inside.clear()
                        } else {
                            remove(target)
                        }
                        mkdirs(target.parentFile)
                        try {
                            Os.symlink(link, target.path)
                        } catch (e: ErrnoException) {
                            throw IOException("symlink " + name + ": " + e.message)
                        }
                        inside.clear()
                    }
                    '1' -> {
                        // Hard links become copies (the archive is made without them anyway), of a file inside.
                        var from = link
                        while (from.startsWith("./")) from = from.substring(2)
                        val source = File(into, from)
                        if (relative(from) && within(source, root, inside)) {
                            if (isRealDir(target)) {
                                delete(target)
                                inside.clear()
                            } else {
                                remove(target)
                            }
                            mkdirs(target.parentFile)
                            FileInputStream(source).use { src -> FileOutputStream(target).use { out -> copy(src, out) } }
                            chmod(target, perm)
                        }
                    }
                    '0', '\u0000', '7' -> {
                        if (isRealDir(target)) {
                            delete(target)
                            inside.clear()
                        } else {
                            remove(target) // never write into a running binary or through an old symlink
                        }
                        mkdirs(target.parentFile)
                        FileOutputStream(target).use { out ->
                            val buf = ByteArray(1 shl 16)
                            var left = size
                            while (left > 0) {
                                val n = input.read(buf, 0, min(buf.size.toLong(), left).toInt())
                                if (n < 0) throw IOException("archive ends early")
                                out.write(buf, 0, n)
                                left -= n
                            }
                        }
                        skip(input, (512 - size % 512) % 512)
                        chmod(target, perm)
                        continue
                    }
                    else -> {} // devices and fifos: not needed
                }
                skip(input, (size + 511) / 512 * 512)
            }
            if (restrictedDirs.isNotEmpty()) {
                restrictedDirs.entries.sortedByDescending { it.key.path.length }.forEach { (dir, mode) ->
                    chmod(dir, mode)
                }
            }
        }

        /** A path in the archive that stays where it is put: not absolute, no ".", "..", or empty segments. */
        private fun relative(name: String): Boolean {
            if (name.isEmpty() || name.startsWith("/")) return false
            for (part in name.split("/")) if (part.isEmpty() || part == "." || part == "..") return false
            return true
        }

        /** f, with every link on its way followed, is in root; real folders found inside are remembered. */
        @Throws(IOException::class)
        private fun within(f: File, root: String, inside: MutableSet<String>): Boolean {
            if (inside.contains(f.path)) return true
            val real = f.canonicalPath
            val isIn = real == root || real.startsWith("$root/")
            if (isIn && f.isDirectory && !Files.isSymbolicLink(f.toPath())) inside.add(f.path)
            return isIn
        }

        @Throws(IOException::class)
        private fun readFully(input: InputStream, buf: ByteArray): Boolean {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) {
                    if (off == 0) return false
                    throw IOException("archive ends early")
                }
                off += n
            }
            return true
        }

        @Throws(IOException::class)
        private fun readData(input: InputStream, size: Long): ByteArray {
            val data = ByteArray(size.toInt())
            if (size > 0 && !readFully(input, data)) throw IOException("archive ends early")
            skip(input, (512 - size % 512) % 512)
            return data
        }

        @Throws(IOException::class)
        private fun skip(input: InputStream, count: Long) {
            val buf = ByteArray(8192)
            var n = count
            while (n > 0) {
                val r = input.read(buf, 0, min(buf.size.toLong(), n).toInt())
                if (r < 0) throw IOException("archive ends early")
                n -= r
            }
        }

        private fun field(h: ByteArray, off: Int, len: Int): String {
            var end = off
            while (end < off + len && h[end].toInt() != 0) end++
            return String(h, off, end - off, Charsets.UTF_8)
        }

        private fun cstring(data: ByteArray): String {
            var end = 0
            while (end < data.size && data[end].toInt() != 0) end++
            return String(data, 0, end, Charsets.UTF_8)
        }

        private fun octal(h: ByteArray, off: Int, len: Int): Long {
            var v = 0L
            for (i in off until off + len) {
                val b = h[i].toInt()
                if (b == 0 || b == ' '.code) {
                    if (v != 0L) break else continue
                }
                if (b < '0'.code || b > '7'.code) break
                v = v * 8 + (b - '0'.code)
            }
            return v
        }

        /** A key from pax extended header records ("<len> key=value\n"). */
        private fun pax(data: ByteArray, key: String): String? {
            var i = 0
            while (i < data.size) {
                var sp = i
                while (sp < data.size && data[sp] != ' '.code.toByte()) sp++
                val len = String(data, i, sp - i, Charsets.US_ASCII).toIntOrNull() ?: return null
                if (sp >= data.size || len <= sp - i + 1 || i + len > data.size) return null
                val rec = String(data, sp + 1, i + len - sp - 2, Charsets.UTF_8)
                if (rec.startsWith("$key=")) return rec.substring(key.length + 1)
                i += len
            }
            return null
        }

        /** Removes what is there unless it is a real folder: a file, or a symbolic link (to a folder too). */
        private fun remove(f: File) {
            try {
                val mode = Os.lstat(f.path).st_mode
                if (OsConstants.S_ISLNK(mode) || !OsConstants.S_ISDIR(mode)) Os.remove(f.path)
            } catch (ignored: ErrnoException) {
                // nothing there
            }
        }

        private fun isRealDir(f: File): Boolean = try {
            val mode = Os.lstat(f.path).st_mode
            OsConstants.S_ISDIR(mode) && !OsConstants.S_ISLNK(mode)
        } catch (e: ErrnoException) {
            false
        }

        private fun existsNoFollow(f: File?): Boolean {
            if (f == null) return false
            return try {
                Os.lstat(f.path)
                true
            } catch (e: ErrnoException) {
                false
            }
        }

        private fun isSafeAppDataPath(f: File?): Boolean {
            if (f == null) return false
            val abs = f.absolutePath
            if (!abs.startsWith("/data/")) return false
            for (seg in abs.split("/")) if (seg == "..") return false
            val parent = f.parentFile ?: return false
            return try {
                val cp = parent.canonicalPath
                when {
                    cp.startsWith("/data/user/") -> cp.split("/").size >= 5
                    cp.startsWith("/data/data/") -> cp.split("/").size >= 4
                    else -> false
                }
            } catch (e: IOException) {
                false
            }
        }

        /** Bytes under a file or folder, links not followed. */
        @JvmStatic
        fun size(f: File): Long {
            var total = 0L
            try {
                Files.walkFileTree(f.toPath(), object : SimpleFileVisitor<Path>() {
                    override fun visitFile(p: Path, a: BasicFileAttributes): FileVisitResult {
                        total += a.size()
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(p: Path, e: IOException): FileVisitResult = FileVisitResult.CONTINUE
                })
            } catch (ignored: IOException) {
                // what was counted
            }
            return total
        }

        /** Deletes a file, or a folder and all in it; a link, not what it points to. */
        @JvmStatic
        fun delete(f: File?) {
            if (f == null) return
            deleteLocal(f)
            if (existsNoFollow(f) && isSafeAppDataPath(f)) {
                suCapture("rm -rf -- " + shellQuote(f.absolutePath), 10)
            }
        }

        private fun deleteLocal(f: File) {
            try {
                if (OsConstants.S_ISDIR(Os.lstat(f.path).st_mode)) f.listFiles()?.forEach { deleteLocal(it) }
                Os.remove(f.path)
            } catch (ignored: ErrnoException) {
                // gone already, or not ours to delete
            }
        }

        @Throws(IOException::class)
        private fun mkdirs(dir: File?) {
            if (dir != null && !dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("mkdir $dir")
        }

        @Throws(IOException::class)
        private fun ensureDir(dir: File) {
            try {
                mkdirs(dir)
            } catch (e: IOException) {
                if (!reclaimDirOwnership(dir)) throw e
                mkdirs(dir)
            }
        }

        private fun reclaimDirOwnership(dir: File?): Boolean {
            if (dir == null || !isSafeAppDataPath(dir)) return false
            val uid = android.os.Process.myUid()
            if (uid == 0) return false
            val q = shellQuote(dir.absolutePath)
            val script = "mkdir -p $q 2>/dev/null || true\nchown $uid:$uid $q 2>/dev/null || true\n"
            return suCapture(script, 5) != null
        }

        private fun reclaimOwnership(f: File?): Boolean {
            if (f == null || !isSafeAppDataPath(f)) return false
            val uid = android.os.Process.myUid()
            if (uid == 0) return false
            val parent = f.parentFile
            val sb = StringBuilder()
            if (parent != null && isSafeAppDataPath(parent)) {
                val pq = shellQuote(parent.absolutePath)
                sb.append("mkdir -p ").append(pq).append(" 2>/dev/null || true\n")
                sb.append("chown ").append(uid).append(':').append(uid).append(' ').append(pq).append(" 2>/dev/null || true\n")
            }
            val fq = shellQuote(f.absolutePath)
            sb.append("[ -e ").append(fq).append(" ] && chown ").append(uid).append(':').append(uid).append(' ').append(fq).append(" 2>/dev/null || true\n")
            sb.append("rm -f ").append(shellQuote(f.absolutePath + ".part")).append(" 2>/dev/null || true\n")
            return suCapture(sb.toString(), 5) != null
        }

        private fun chmod(f: File, mode: Int) {
            try {
                Os.chmod(f.path, mode)
            } catch (ignored: ErrnoException) {
                // keeps the default mode
            }
        }

        /** Atomically installs an executable script, skipping disk writes when already identical. */
        @Throws(IOException::class)
        private fun installExecutable(dest: File, text: String) {
            try {
                installExecutableOnce(dest, text)
            } catch (e: IOException) {
                if (!reclaimOwnership(dest)) throw e
                installExecutableOnce(dest, text)
            }
        }

        @Throws(IOException::class)
        private fun installExecutableOnce(dest: File, text: String) {
            if (!Files.isSymbolicLink(dest.toPath()) && dest.isFile && dest.canExecute() && sameContent(dest, text)) {
                return
            }
            val part = File(dest.path + ".part")
            write(part, text)
            try {
                Os.chmod(part.path, 493) // 0755
            } catch (e: ErrnoException) {
                part.delete()
                throw IOException(e)
            }
            if (!part.renameTo(dest)) {
                part.delete()
                throw IOException("could not move $part in")
            }
        }

        private fun sameContent(f: File, text: String): Boolean {
            val want = text.toByteArray(Charsets.UTF_8)
            if (f.length() != want.size.toLong()) return false
            return try {
                FileInputStream(f).use { input ->
                    val buf = ByteArray(want.size)
                    var off = 0
                    while (off < buf.size) {
                        val n = input.read(buf, off, buf.size - off)
                        if (n < 0) return false
                        off += n
                    }
                    input.read() < 0 && Arrays.equals(buf, want)
                }
            } catch (e: IOException) {
                false
            }
        }

        // ---- files ----

        @JvmStatic
        @Throws(IOException::class)
        fun write(f: File, text: String) {
            mkdirs(f.parentFile)
            FileOutputStream(f).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }

        @Throws(IOException::class)
        private fun assetLength(assets: AssetManager, name: String): Long = assets.openFd(name).use { it.length }

        /**
         * Writes a file others read meanwhile (Claude Code's settings): aside, then moved in, so it is
         * never seen half written. A symbolic link is written through, as it was.
         * Returns true when the file was written, false when identical content was already present.
         */
        @JvmStatic
        @Throws(IOException::class)
        fun replace(f: File, text: String): Boolean {
            return try {
                replaceOnce(f, text)
            } catch (e: IOException) {
                if (!reclaimOwnership(f)) throw e
                replaceOnce(f, text)
            }
        }

        @Throws(IOException::class)
        private fun replaceOnce(f: File, text: String): Boolean {
            if (Files.isSymbolicLink(f.toPath())) {
                write(f, text)
                return true
            }
            if (f.isFile && sameContent(f, text)) return false
            val part = File(f.path + ".part")
            write(part, text)
            if (!part.renameTo(f)) {
                part.delete()
                throw IOException("could not replace $f")
            }
            return true
        }

        @JvmStatic
        @Throws(IOException::class)
        fun read(input: InputStream): String = input.use {
            val out = ByteArrayOutputStream()
            copy(it, out)
            out.toString("UTF-8")
        }

        @JvmStatic
        @Throws(IOException::class)
        fun copy(input: InputStream, out: OutputStream) {
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }

        /** The last bytes of a file, whole lines. */
        @JvmStatic
        fun tail(f: File, bytes: Int): String = try {
            RandomAccessFile(f, "r").use { r ->
                val start = max(0, r.length() - bytes)
                r.seek(start)
                val b = ByteArray((r.length() - start).toInt())
                r.readFully(b)
                val s = String(b, Charsets.UTF_8)
                if (start > 0 && s.indexOf('\n') >= 0) s.substring(s.indexOf('\n') + 1) else s
            }
        } catch (e: IOException) {
            ""
        }
    }
}
