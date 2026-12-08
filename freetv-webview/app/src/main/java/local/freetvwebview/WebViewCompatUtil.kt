/**
 * Ce fichier fait partie de Free TV, lecteur du direct pour teleiseurs Android anciens.
 * Copyright (C) 2026 esver
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Ce programme est un logiciel libre : vous pouvez le redistribuer et/ou le modifier
 * selon les termes de la licence Publique Generale GNU (version 3 ou, au choix,
 * version posterieure). Le texte integral est dans le fichier LICENSE.
 */
package local.freetvwebview

import android.os.Build
import android.util.Log
import android.webkit.WebView

/** Version du WebView actif (celui charge par le systeme, pas celle declaree dans l'APK). */
object WebViewCompatUtil {

    private const val TAG = "FreeTvWebView"

    fun version(): String {
        if (Build.VERSION.SDK_INT < 26) {
            // WebView.getCurrentWebViewPackage() n'existe qu'a partir d'Android 8.0.
            return "package WebView indisponible avant API 26 (voir logcat WebViewFactory)"
        }
        return try {
            WebView.getCurrentWebViewPackage()?.versionName ?: "inconnue"
        } catch (t: Throwable) {
            Log.w(TAG, "Impossible de lire la version du WebView : $t")
            "inconnue"
        }
    }
}
