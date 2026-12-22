package com.example.examscan.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build

data class AppMetadataInfo(
    val appName: String,
    val versionName: String,
    val versionCode: Long
)

object AppMetadata {
    const val GITHUB_REPO_URL = "https://github.com/aminechraibi/exam-scan"
    const val GITHUB_RELEASES_URL = "https://github.com/aminechraibi/exam-scan/releases"
    const val SUPPORT_URL = "https://ko-fi.com/P5P21ZQGK2"

    fun read(context: Context): AppMetadataInfo {
        val pm = context.packageManager
        val appName = runCatching {
            context.applicationInfo.loadLabel(pm).toString()
        }.getOrDefault("ExamScan").ifBlank { "ExamScan" }

        val pkgInfo = runCatching {
            pm.getPackageInfo(context.packageName, 0)
        }.getOrNull()

        val versionName = pkgInfo?.versionName.orEmpty().ifBlank { "unknown" }
        val versionCode = if (pkgInfo != null) {
            if (Build.VERSION.SDK_INT >= 28) pkgInfo.longVersionCode
            else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
        } else 0L

        return AppMetadataInfo(
            appName = appName,
            versionName = versionName,
            versionCode = versionCode
        )
    }

    fun openExternalUrl(context: Context, url: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
