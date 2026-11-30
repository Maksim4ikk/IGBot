package com.maks.igbot.ui.accounts

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

/** Відкриває профіль у застосунку Instagram (а якщо його немає — у браузері). */
internal fun openInstagramProfile(context: Context, username: String) {
    val name = username.trim().trimStart('@')
    if (name.isEmpty()) return
    // «/_u/<нік>» — посилання, яке застосунок Instagram відкриває одразу як профіль
    openInstagram(context, "https://instagram.com/_u/$name", "https://www.instagram.com/$name/")
}

/** Відкриває пост (а з [commentId] — і конкретний коментар) у застосунку Instagram. */
internal fun openInstagramPost(context: Context, code: String, kind: String, commentId: String = "") {
    val seg = if (kind == "reel") "reel" else "p"
    val url = "https://www.instagram.com/$seg/$code/" + if (commentId.isNotEmpty()) "c/$commentId/" else ""
    openInstagram(context, url, url)
}

private fun openInstagram(context: Context, appUrl: String, webUrl: String) {
    val app = Intent(Intent.ACTION_VIEW, Uri.parse(appUrl)).apply {
        setPackage("com.instagram.android")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(app)
        return
    } catch (e: ActivityNotFoundException) {
        // застосунку Instagram немає — відкриємо в браузері
    } catch (e: SecurityException) {
        // те саме
    }
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        Toast.makeText(context, "Не вдалося відкрити Instagram", Toast.LENGTH_SHORT).show()
    }
}
