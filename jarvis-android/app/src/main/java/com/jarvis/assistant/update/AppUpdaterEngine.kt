package com.jarvis.assistant.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

data class AppUpdateValidationResult(
    val success: Boolean,
    val message: String,
    val fileName: String = "",
    val fileSize: Long = 0L,
    val installedPackageId: String = "",
    val targetPackageId: String = "",
    val installedVersionCode: Long = 0L,
    val targetVersionCode: Long = 0L,
    val installedVersionName: String = "",
    val targetVersionName: String = "",
    val signatureCompatible: Boolean = true,
    val isZipArchive: Boolean = false,
    val apkFileFound: Boolean = false
)

/**
 * Validates downloaded JARVIS updates (APK or ZIP archives containing an APK),
 * compares package ID, signing signatures, and versionCode with the installed app,
 * validates FileProvider permissions, and launches the package installer with clear error reporting.
 */
object AppUpdaterEngine {

    fun validateAndPrepareUpdate(context: Context, sourceFile: File): AppUpdateValidationResult {
        val appContext = context.applicationContext
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return AppUpdateValidationResult(
                success = false,
                message = "Update file does not exist or is empty (${sourceFile.absolutePath})."
            )
        }

        val fileSize = sourceFile.length()
        val fileName = sourceFile.name
        val isZip = fileName.endsWith(".zip", ignoreCase = true) || isZipFile(sourceFile)

        val apkFile = if (isZip) {
            extractApkFromZip(appContext, sourceFile) ?: return AppUpdateValidationResult(
                success = false,
                message = "The downloaded ZIP archive did not contain a valid installable .apk file.",
                fileName = fileName,
                fileSize = fileSize,
                isZipArchive = true
            )
        } else {
            sourceFile
        }

        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return AppUpdateValidationResult(
                success = false,
                message = "Resolved APK file is missing or empty.",
                fileName = fileName,
                fileSize = fileSize,
                isZipArchive = isZip,
                apkFileFound = false
            )
        }

        val pm = appContext.packageManager
        val installedPkg = appContext.packageName

        // Parse target APK package info
        val targetPkgInfo = runCatching {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_ACTIVITIES or PackageManager.GET_SIGNING_CERTIFICATES
            )
        }.getOrNull() ?: runCatching {
            pm.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_ACTIVITIES or PackageManager.GET_SIGNATURES
            )
        }.getOrNull()

        if (targetPkgInfo == null || targetPkgInfo.packageName.isNullOrBlank()) {
            return AppUpdateValidationResult(
                success = false,
                message = "APK package parsing failed. The file is corrupt or not a valid Android APK.",
                fileName = fileName,
                fileSize = fileSize,
                isZipArchive = isZip,
                apkFileFound = true
            )
        }

        val targetPackageId = targetPkgInfo.packageName ?: ""
        val targetVersionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            targetPkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            targetPkgInfo.versionCode.toLong()
        }
        val targetVersionName = targetPkgInfo.versionName ?: "unknown"

        // Installed app info
        val installedPkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(installedPkg, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(installedPkg, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull()

        val installedVersionCode = if (installedPkgInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) installedPkgInfo.longVersionCode
            else {
                @Suppress("DEPRECATION")
                installedPkgInfo.versionCode.toLong()
            }
        } else 0L
        val installedVersionName = installedPkgInfo?.versionName ?: "1.0.0"

        // 1. Package ID check
        if (targetPackageId != installedPkg) {
            return AppUpdateValidationResult(
                success = false,
                message = "Package ID mismatch: installed app is '$installedPkg' but new APK is '$targetPackageId'. Ensure debug and release build variants match.",
                fileName = fileName,
                fileSize = fileSize,
                installedPackageId = installedPkg,
                targetPackageId = targetPackageId,
                installedVersionCode = installedVersionCode,
                targetVersionCode = targetVersionCode,
                installedVersionName = installedVersionName,
                targetVersionName = targetVersionName,
                isZipArchive = isZip,
                apkFileFound = true
            )
        }

        // 2. Version Code check
        if (targetVersionCode < installedVersionCode) {
            return AppUpdateValidationResult(
                success = false,
                message = "Version downgrade blocked: installed version code is $installedVersionCode ($installedVersionName) but target APK version code is $targetVersionCode ($targetVersionName). Android blocks downgrades over existing data.",
                fileName = fileName,
                fileSize = fileSize,
                installedPackageId = installedPkg,
                targetPackageId = targetPackageId,
                installedVersionCode = installedVersionCode,
                targetVersionCode = targetVersionCode,
                installedVersionName = installedVersionName,
                targetVersionName = targetVersionName,
                isZipArchive = isZip,
                apkFileFound = true
            )
        }

        // 3. Signature compatibility check (if installed pkg info available)
        val signaturesMatch = if (installedPkgInfo != null && targetPkgInfo != null) {
            areSignaturesCompatible(installedPkgInfo, targetPkgInfo)
        } else {
            true
        }

        if (!signaturesMatch) {
            return AppUpdateValidationResult(
                success = false,
                message = "Signature mismatch: the new APK is signed with a different key than the installed app. Android will report 'App not installed'. To update without losing user data, build with the same signing keystore.",
                fileName = fileName,
                fileSize = fileSize,
                installedPackageId = installedPkg,
                targetPackageId = targetPackageId,
                installedVersionCode = installedVersionCode,
                targetVersionCode = targetVersionCode,
                installedVersionName = installedVersionName,
                targetVersionName = targetVersionName,
                signatureCompatible = false,
                isZipArchive = isZip,
                apkFileFound = true
            )
        }

        return AppUpdateValidationResult(
            success = true,
            message = "APK validated successfully. Package: $targetPackageId, Version: $targetVersionName ($targetVersionCode), Size: ${fileSize / 1024} KB. Ready to install.",
            fileName = fileName,
            fileSize = fileSize,
            installedPackageId = installedPkg,
            targetPackageId = targetPackageId,
            installedVersionCode = installedVersionCode,
            targetVersionCode = targetVersionCode,
            installedVersionName = installedVersionName,
            targetVersionName = targetVersionName,
            signatureCompatible = true,
            isZipArchive = isZip,
            apkFileFound = true
        )
    }

    fun launchInstallation(context: Context, apkFile: File): Result<String> {
        val appContext = context.applicationContext
        try {
            val authority = "${appContext.packageName}.fileprovider"
            val apkUri: Uri = FileProvider.getUriForFile(appContext, authority, apkFile)

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            // Verify intent resolution
            val resolvedActivities = appContext.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            if (resolvedActivities.isEmpty()) {
                return Result.failure(IllegalStateException("No package installer activity found to handle APK installation URI."))
            }

            appContext.startActivity(intent)
            return Result.success("Package installer launched successfully.")
        } catch (e: Exception) {
            return Result.failure(e)
        }
    }

    private fun isZipFile(file: File): Boolean {
        return runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(4)
                if (input.read(buffer) == 4) {
                    buffer[0] == 0x50.toByte() &&
                        buffer[1] == 0x4B.toByte() &&
                        buffer[2] == 0x03.toByte() &&
                        buffer[3] == 0x04.toByte()
                } else false
            }
        }.getOrDefault(false)
    }

    private fun extractApkFromZip(context: Context, zipFile: File): File? {
        return runCatching {
            val outputDir = File(context.cacheDir, "unpacked_update")
            if (outputDir.exists()) outputDir.deleteRecursively()
            outputDir.mkdirs()

            var extractedApk: File? = null
            ZipInputStream(zipFile.inputStream()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                        val outFile = File(outputDir, File(entry.name).name)
                        FileOutputStream(outFile).use { fos ->
                            zis.copyTo(fos)
                        }
                        if (extractedApk == null || outFile.length() > extractedApk!!.length()) {
                            extractedApk = outFile
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            extractedApk
        }.getOrNull()
    }

    private fun areSignaturesCompatible(installed: PackageInfo, target: PackageInfo): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val installedSigners = installed.signingInfo?.apkContentsSigners
                val targetSigners = target.signingInfo?.apkContentsSigners
                if (installedSigners.isNullOrEmpty() || targetSigners.isNullOrEmpty()) return true
                installedSigners.any { inst -> targetSigners.any { tgt -> inst == tgt } }
            } else {
                @Suppress("DEPRECATION")
                val installedSigs = installed.signatures
                @Suppress("DEPRECATION")
                val targetSigs = target.signatures
                if (installedSigs.isNullOrEmpty() || targetSigs.isNullOrEmpty()) return true
                installedSigs.any { inst -> targetSigs.any { tgt -> inst == tgt } }
            }
        }.getOrDefault(true)
    }
}
