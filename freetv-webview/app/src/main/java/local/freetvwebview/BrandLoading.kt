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

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Ecran d'attente de l'application : le mot « Free TV », une progression, et les secondes
 * ecoulees. Il remplace l'ancien voile noir : au demarrage par l'icone, la page de Free
 * met plusieurs secondes a chauffer la session de licence, et rien n'etait affiche
 * (mesure : ecran noir ~30 s, puis la grille). L'utilisateur doit voir que ca travaille.
 *
 * L'ecran est pose PAR-DESSUS la WebView, jamais a sa place : la page doit continuer a
 * jouer en dessous pour que les en-tetes de licence soient recuperes.
 */
class BrandLoading(private val activity: Activity) {

    companion object {
        private const val TAG = "FreeTvWebView"
        private const val COLOR_BACKGROUND = "#0B1116"
        private const val COLOR_ACCENT = "#0FCCCE"
        private const val COLOR_TITLE = "#FFFFFF"
        private const val COLOR_DETAIL = "#9FB2C4"
        private const val COLOR_FAINT = "#6C7A89"

        /** Rappel periodique : les secondes qui defilent prouvent que ce n'est pas fige. */
        private const val TICK_MS = 500L

        /** Disparition en fondu : rien ne doit cligner quand la grille ou le direct prend la main. */
        private const val HIDE_MS = 400L
    }

    private val handler = Handler(Looper.getMainLooper())

    private val panel = FrameLayout(activity).apply {
        setBackgroundColor(Color.parseColor(COLOR_BACKGROUND))
    }
    // Le mot est ecrit par la police du systeme, dans la meme fonte que le titre de la grille
    // (`Typeface.create("sans-serif-light", Typeface.BOLD)`, 22f, blanc) : aucun PNG, donc le mot
    // reste net a toutes les resolutions, et il ressemble exactement a l'interface de l'application.
    private val marque = TextView(activity).apply {
        text = "Free TV"
        setTextColor(Color.parseColor(COLOR_TITLE))
        textSize = 46f
        typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(Color.parseColor(COLOR_ACCENT))
    }
    private val title = TextView(activity).apply {
        setTextColor(Color.parseColor(COLOR_TITLE))
        textSize = 28f
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        gravity = Gravity.CENTER
    }
    private val detail = TextView(activity).apply {
        setTextColor(Color.parseColor(COLOR_DETAIL))
        textSize = 17f
        gravity = Gravity.CENTER
    }
    private val elapsed = TextView(activity).apply {
        setTextColor(Color.parseColor(COLOR_FAINT))
        textSize = 15f
    }

    /**
     * Coin bas gauche : la version en clair des l'ecran de chargement. Elle etait déjà
     * dans le journal et dans le bandeau du lecteur, mais invisible au demarrage — impossible
     * de dire, devant l'ecran, quelle construction tourne (confusion vecue entre deux APK).
     */
    private val version = TextView(activity).apply {
        setTextColor(Color.parseColor(COLOR_DETAIL))
        textSize = 18f
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        text = "v${BuildConfig.VERSION_NAME}  ·  build ${BuildConfig.BUILD_STAMP}"
    }

    private var startedAt = 0L
    private var attached = false
    private var message = ""

    /** Le bandeau du haut : ce que l'application est en train de faire. */
    private val ticker = object : Runnable {
        override fun run() {
            if (!attached) {
                return
            }
            elapsed.text = "${(SystemClock.elapsedRealtime() - startedAt) / 1000L} s"
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** Pose l'ecran d'attente (reappelable : il ne se superpose jamais deux fois). */
    fun show(parent: FrameLayout, message: String) {
        if (!attached) {
            build()
            parent.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
            attached = true
            startedAt = SystemClock.elapsedRealtime()
            panel.alpha = 1f
            panel.visibility = View.VISIBLE
            handler.post(ticker)
            Log.i(TAG, "chargement: ecran d'attente pose")
        }
        setMessage(message)
    }

    private fun build() {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val dp = { value: Int ->
            (value * activity.resources.displayMetrics.density).toInt()
        }
        column.addView(marque, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, 0, dp(10)) })
        progress.max = 100
        column.addView(progress, LinearLayout.LayoutParams(dp(320), ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, dp(26), 0, dp(18)) })
        column.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(detail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(8), 0, 0) })
        panel.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        panel.addView(elapsed, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(24), dp(18))
        })
        // Marge large : l'ecran de la BRAVIA rogne les bords (overscan). A 24 dp le texte etait
        // pose dans la zone coupee, et a 13 sp dans un gris pale il ne se lisait pas depuis le
        // canape — l'utilisateur n'a pas vu le numero de version (retour du 05/12).
        panel.addView(version, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(64), 0, 0, dp(44))
        })
    }

    fun setMessage(message: String): Unit {
        this.message = message
        title.text = message
    }

    /** Ligne du bas : etape atteinte (manifeste vu, en-tetes de licence...), sans jeton. */
    fun setDetail(text: String) {
        detail.text = text
    }

    /** Rappel a l'appui sur OK : « on n'a pas oublie votre touche », sans couper le chargement. */
    fun acknowledge(keys: String): Unit {
        setMessage("Chargement en cours… $keys")
        setDetail("$message  ·  $(elapsedText())")
        Log.i(TAG, "chargement: touche $keys recue pendant l'attente")
    }

    fun elapsedText(): String = "${(SystemClock.elapsedRealtime() - startedAt) / 1000L} s"

    fun visible(): Boolean = attached

    /**
     * Retire l'ecran d'attente : la page, la grille ou le direct prennent la main.
     *
     * `animate` = fondu (quand la page Free reste a l'ecran en dessous). Sans animation quand
     * une autre activite s'ouvre juste devant : le retrait laisse sinon voir quelques instants
     * le lecteur de la page Free et son gros bouton « play » (mesure de l'utilisateur).
     */
    fun hide(reason: String, animate: Boolean = true): Unit {
        if (!attached) {
            return
        }
        attached = false
        handler.removeCallbacks(ticker)
        Log.i(TAG, "chargement: ecran d'attente retire ($reason, ${elapsedText()})")
        if (!animate) {
            panel.animate().cancel()
            panel.visibility = View.GONE
            panel.alpha = 1f
            return
        }
        panel.animate().alpha(0f).setDuration(HIDE_MS)
            .withEndAction { panel.visibility = View.GONE; panel.alpha = 1f }.start()
    }
}
