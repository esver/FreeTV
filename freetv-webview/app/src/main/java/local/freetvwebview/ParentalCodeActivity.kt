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
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.util.Log
import android.widget.TextView

/**
 * Saisie du code parental Free a la telecommande.
 *
 * Mesure du 07/12 sur la 801 : la licence repond `need_parental_code` tant que le code a 4
 * chiffres defini sur le compte n'a pas ete change contre le jeton `X-Fbx-Cat-5-Token`
 * (voir ParentalAccess). L'application officielle procede de meme : elle ouvre un ecran de
 * saisie avant de lire une chaine qui l'exige.
 *
 * Regles :
 *  - le code n'est JAMAIS journalise ni ecrit sur le disque ; le jeton ne vit que dans
 *    SessionBridge, donc jusqu'a la fermeture de l'application (une seule demande par session,
 *    comme le demande l'utilisateur) ;
 *  - la quatrieme case declenche la verification : rien a chercher sur une telecommande Sony
 *    qui n'a ni clavier ni bouton « valider » ;
 *  - un pavillon numerique complete la saisie, navigable au curseur pour les telecommandes
 *    sans touches chiffres (les chiffres passent bien sur la RMT-TX100D).
 */
class ParentalCodeActivity : Activity() {

    companion object {
        private const val TAG = "FreeTvWebView"

        /** Label de la chaine concernee, affiche au-dessus des cases (jamais un jeton). */
        const val EXTRA_CHANNEL = "parental_channel"

        /** Message pose par l'appelant quand la fenetre se ferme sans deverrouillage. */
        const val REFUS_SANS_SAISIE = "Code parental non saisi : la chaine reste indisponible"

        private const val CODE_LENGTH = 4
        private const val MAX_ATTEMPTS = 3
    }

    private val main = Handler(Looper.getMainLooper())
    private val cells = ArrayList<TextView>()

    /** Saisie en cours : videe des la verification, jamais recopiee ailleurs. */
    private var entry = ""
    private var attempts = 0
    private var busy = false
    /** Les 4 cases de saisie (une vraie case chacune : un seul TextView espace mal les points). */
    private val digitBoxes = ArrayList<TextView>()
    private lateinit var message: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val channel = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()

        // Voile sombre sur l'ecran en cours, puis une carte centree (mesure du 07/12 a l'ecran :
        // avec des enfants MATCH_PARENT la carte prenait toute la largeur et le pavillon se
        // collait a gauche). Tous les enfants sont WRAP_CONTENT + gravity CENTER_HORIZONTAL.
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#B3000000")) }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F210161D"))
                setCornerRadius(dp(14).toFloat())
                setStroke(dp(1), Color.parseColor("#4D64A6F6"))
            }
            setPadding(dp(40), dp(26), dp(40), dp(26))
        }
        panel.addView(label("Code parental Free", 26f, Color.WHITE, Typeface.DEFAULT_BOLD))
        panel.addView(label(
            if (channel.isEmpty()) "Cette chaine demande le code a 4 chiffres de votre compte Free."
            else "La chaine $channel demande le code a 4 chiffres de votre compte Free.",
            15f, Color.parseColor("#B3FFFFFF"), Typeface.DEFAULT, dp(760)), pile(8))

        panel.addView(digitRow(), pile(16, 6))

        message = label("Telecommande : tapez les 4 chiffres, ou fleches + OK sur le pavillon.",
            14f, Color.parseColor("#B3FFFFFF"), Typeface.DEFAULT, dp(760))
        panel.addView(message, pile(2, 16))
        // Sans parametres, addView met MATCH_PARENT : le pavillon se collait a gauche de la carte
        // (mesure de l'utilisateur a l'ecran du 07/12, corrigee et reverifiee en capture).
        panel.addView(keypad(), pile(0, 0))

        root.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER))
        setContentView(root)
        render()
        Log.i(TAG, "parental: fenetre de saisie ouverte (code ni journalise ni enregistre)")
    }

    // ---- telecommande ---------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val digit = keyCode - KeyEvent.KEYCODE_0
        if (digit in 0..9) {
            append(digit.toString())
            return true
        }
        // Sur le pavillon, OK/Entree active la case sous le curseur : la validation ne doit pas
        // partir deux fois, on laisse donc la navigation faire son travail dans ce cas.
        val focusOnKeypad = currentFocus != null && cells.contains(currentFocus)
        if (keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL) {
            dropLast()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (!focusOnKeypad && !busy && entry.length == CODE_LENGTH) {
                submit()
            } else {
                super.onKeyDown(keyCode, event)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- saisie ---------------------------------------------------------------------

    private fun append(digit: String) {
        if (busy || entry.length >= CODE_LENGTH) {
            return
        }
        entry += digit
        render()
        if (entry.length == CODE_LENGTH) {
            submit()
        }
    }

    private fun dropLast() {
        if (busy || entry.isEmpty()) {
            return
        }
        entry = entry.dropLast(1)
        render()
    }

    /** Les 4 cases sont toujours affichees : l'ecran ne doit pas danser pendant la saisie. */
    private fun render() {
        for (index in 0 until CODE_LENGTH) {
            val case = digitBoxes[index]
            if (index < entry.length) {
                case.text = entry[index].toString()
                case.setTextColor(Color.WHITE)
            } else {
                case.text = "·"
                case.setTextColor(Color.parseColor("#59FFFFFF"))
            }
        }
        if (!busy) {
            message.setTextColor(Color.parseColor("#B3FFFFFF"))
            message.text = if (entry.isEmpty())
                "Telecommande : tapez les 4 chiffres, ou fleches + OK sur le pavillon."
                else "$entry · " + (CODE_LENGTH - entry.length) + " chiffre(s) restant(s)"
        }
    }

    /** Echange le code contre le jeton. Fil arriere-plan obligatoire : sur le fil UI, la
     *  requete HTTPS levait une NetworkOnMainThreadException (mesure du 07/12 18:09). */
    private fun submit() {
        if (busy) {
            return
        }
        busy = true
        val code = entry
        entry = ""
        render()
        message.setTextColor(Color.parseColor("#B3FFFFFF"))
        message.text = "Verification du code aupres de Free..."
        Thread {
            val result = ParentalAccess.unlock(code)
            main.post {
                busy = false
                if (ParentalAccess.unlocked()) {
                    Log.i(TAG, "parental: deverrouillage obtenu a l'ecran ($result)")
                    setResult(RESULT_OK)
                    finish()
                    return@post
                }
                attempts++
                Log.w(TAG, "parental: echec a l'ecran ($result), tentative $attempts/$MAX_ATTEMPTS")
                message.setTextColor(Color.parseColor("#FFFF8080"))
                message.text = result
                if (attempts >= MAX_ATTEMPTS) {
                    message.text = "Code refuse $MAX_ATTEMPTS fois : la chaine reste indisponible"
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        }.apply { name = "parental-code"; start() }
    }

    // ---- habillage -------------------------------------------------------------------

    /** Les 4 cases de saisie, centrees dans la carte. */
    private fun digitRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        for (index in 0 until CODE_LENGTH) {
            val case = TextView(this@ParentalCodeActivity).apply {
                text = "·"
                setTextColor(Color.parseColor("#59FFFFFF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#14FFFFFF"))
                    setCornerRadius(dp(8).toFloat())
                    setStroke(dp(1), Color.parseColor("#3DFFFFFF"))
                }
            }
            digitBoxes.add(case)
            val place = LinearLayout.LayoutParams(dp(76), dp(92))
            place.setMargins(dp(6), 0, dp(6), 0)
            addView(case, place)
        }
    }

    private fun keypad(): GridLayout = GridLayout(this).apply {
        columnCount = 3
        for (digit in listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "Efface", "0", "OK")) {
            addView(cell(digit) {
                if (digit == "Efface") dropLast() else if (digit == "OK") {
                    if (!busy && entry.length == CODE_LENGTH) submit()
                } else append(digit)
            })
        }
    }

    private fun cell(label: String, onClick: () -> Unit): TextView {
        val view = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length > 2) 15f else 20f)
            gravity = Gravity.CENTER
            isFocusable = true
            isClickable = true
            setBackgroundColor(Color.parseColor("#26FFFFFF"))
            setOnClickListener { onClick() }
            setOnFocusChangeListener { cible, focale ->
                cible.setBackgroundColor(
                    if (focale) Color.parseColor("#4D64A6F6") else Color.parseColor("#26FFFFFF"))
            }
            layoutParams = GridLayout.LayoutParams().apply {
                width = dp(96)
                height = dp(54)
                setMargins(dp(5), dp(5), dp(5), dp(5))
            }
        }
        cells.add(view)
        return view
    }

    /** `largueurMax` sert aux phrases longues : elles tournent a la ligne au lieu d'elargir la carte. */
    private fun label(text: String, size: Float, color: Int, face: Typeface,
        largueurMax: Int = 0): TextView = TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            typeface = face
            gravity = Gravity.CENTER
            if (largueurMax > 0) {
                maxWidth = largueurMax
            }
        }

    /** Enfant centre dans la carte (jamais MATCH_PARENT : la carte se dilaterait tout du long). */
    private fun pile(top: Int, bottom: Int = 0): LinearLayout.LayoutParams {
        val place = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT)
        place.gravity = Gravity.CENTER_HORIZONTAL
        place.topMargin = dp(top)
        place.bottomMargin = dp(bottom)
        return place
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(),
            resources.displayMetrics).toInt()
}
