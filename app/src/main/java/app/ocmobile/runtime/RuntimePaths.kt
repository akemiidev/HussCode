package app.ocmobile.runtime

import android.content.Context
import java.io.File

/** Where things live: proot from jniLibs (executable), rootfs and temp files in filesDir. */
class RuntimePaths(ctx: Context) {
    val nativeDir: String = ctx.applicationInfo.nativeLibraryDir
    val proot = File(nativeDir, "libproot.so")
    val prootLoader = File(nativeDir, "libproot-loader.so")
    /** False on 32-bit phones (the armeabi-v7a build has no proot): OpenCode exists only for arm64, so only a computer can be used. */
    val localSupported get() = proot.exists() && "arm64-v8a" in android.os.Build.SUPPORTED_64_BIT_ABIS

    companion object {
        const val WORKSPACE = "/workspace"
        const val LEGACY_WORKSPACE = "/root/work"
        const val READY_MARKER = ".husscode-debian12-node22.23.5-opencode2.4.5"
    }

    private val base: File = ctx.filesDir
    val rootfs = File(base, "rootfs")
    val staging = File(base, "husscode-rootfs-staging")
    val previousRootfs = File(ctx.noBackupFilesDir, "husscode-previous-rootfs")
    val workspace = File(base, "workspace")
    /** A copy of libtalloc.so named libtalloc.so.2: jniLibs can't hold such names. */
    val libDir = File(base, "lib")
    val tmp = File(base, "tmp")
    val fake = File(base, "fake")
    val downloads = File(base, "dl")
    val exports = File(base, "export")

    val opencodeBin = File(rootfs, "usr/local/bin/opencode")
    val globalAgentsMd = File(rootfs, "root/.config/opencode/AGENTS.md")
    val rootfsReady get() = File(rootfs, READY_MARKER).isFile && opencodeBin.isFile &&
        File(rootfs, "opt/${RuntimeArtifacts.NODE_DIR}/bin/node").isFile

    fun host(guestPath: String): File {
        for (alias in listOf(WORKSPACE, LEGACY_WORKSPACE)) {
            if (guestPath == alias) return workspace
            if (guestPath.startsWith("$alias/")) return File(workspace, guestPath.removePrefix("$alias/"))
        }
        return File(rootfs, guestPath.trimStart('/'))
    }
}
