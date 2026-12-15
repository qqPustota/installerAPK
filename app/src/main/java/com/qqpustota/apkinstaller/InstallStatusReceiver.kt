package com.qqpustota.apkinstaller

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

class InstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_COMMIT) return

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                prefs.edit().putString(KEY_RESULT, "Ожидается подтверждение установки Android.").apply()
                val confirmation = if (android.os.Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirmation?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let {
                    runCatching { context.startActivity(it) }
                        .onFailure {
                            prefs.edit().putString(
                                KEY_RESULT,
                                "Android запросил подтверждение. Откройте системное окно установки вручную."
                            ).apply()
                        }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                prefs.edit().putString(KEY_RESULT, "Установка успешно завершена.").apply()
                Toast.makeText(context, "Приложение успешно установлено", Toast.LENGTH_LONG).show()
            }
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?: "Android отклонил установку"
                prefs.edit().putString(KEY_RESULT, "Ошибка установки: $detail").apply()
                Toast.makeText(context, "Ошибка установки: $detail", Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_COMMIT = "com.qqpustota.apkinstaller.INSTALL_COMMIT"
        const val PREFS = "installer_preferences"
        const val KEY_RESULT = "last_install_result"
    }
}
