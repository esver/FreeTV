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

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ecran de test de la voie "decodage securise" (MediaDrm systeme + decodeur .secure).
 * Lance par adb seulement :
 *
 *   adb -s <tv> shell am start -n local.freetvwebview/.SecureDecodeTestActivity
 *
 * Les resultats sont dans logcat (tag FreeTvWebView, prefixe "secure:").
 */
class SecureDecodeTestActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "FreeTvWebView"
    }

    private val started = AtomicBoolean(false)
    private lateinit var status: TextView
    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val surfaceView = android.view.SurfaceView(this)
        status = TextView(this).apply {
            text = "Test decodage securise (MediaDrm L1 + decodeur .secure) : voir logcat"
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(24, 24, 24, 12)
        }
        column.addView(status)
        column.addView(
            surfaceView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        surfaceView.holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!started.compareAndSet(false, true)) {
            return
        }
        Log.i(TAG, "secure: surface prete, test lance")
        Thread {
            try {
                SecureDecodeProbe.run(holder.surface)
            } catch (t: Throwable) {
                Log.e(TAG, "secure: test en echec : ${t::class.java.simpleName} ${t.message}")
            } finally {
                mainHandler.post { status.text = "Test termine : consulter logcat (tag FreeTvWebView, prefixe secure:)" }
            }
        }.start()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {}
}
