package com.example.wolremote

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

// Onglet « Listes » : Achats, Calories, Alcool et Poids, avec un sélecteur en haut.
class ListTab(private val a: Activity, private val st: Settings) {
    val view = LinearLayout(a)
    val shop = ShopTab(a, st)
    val cal = CalTab(a, st)
    val alc = AlcTab(a, st)
    val wt = WeightTab(a, st)
    val bud = BudgetTab(a, st)
    init { cal.alc = alc; alc.onChanged = { cal.refresh() } }
    private val chips = ArrayList<TextView>()
    private var sel = (st.get("listSub").toIntOrNull() ?: 0).coerceIn(0, 4)

    init {
        view.orientation = LinearLayout.VERTICAL
        val seg = LinearLayout(a)
        seg.setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(0))
        for ((i, l) in listOf("Achats", "Calories", "Alcool", "Poids", "Budget").withIndex()) {
            val c = a.tv(l, 14f, Pal.MUTED)
            c.gravity = Gravity.CENTER
            c.setPadding(a.dp(16), a.dp(9), a.dp(16), a.dp(9))
            c.setOnClickListener { pick(i) }
            val lp = LinearLayout.LayoutParams(WRAP, WRAP)
            lp.rightMargin = if (i < 4) a.dp(8) else 0
            seg.addView(c, lp)
            chips.add(c)
        }
        val hs = android.widget.HorizontalScrollView(a)
        hs.isHorizontalScrollBarEnabled = false
        hs.addView(seg)
        view.addView(hs, LinearLayout.LayoutParams(MATCH, WRAP))
        val frame = android.widget.FrameLayout(a)
        frame.addView(shop.view, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(cal.view, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(alc.view, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(wt.view, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        frame.addView(bud.view, android.widget.FrameLayout.LayoutParams(MATCH, MATCH))
        view.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))
        pick(sel)
    }

    private fun pick(i: Int) {
        sel = i
        st.put("listSub", i.toString())
        shop.view.visibility = if (i == 0) android.view.View.VISIBLE else android.view.View.GONE
        cal.view.visibility = if (i == 1) android.view.View.VISIBLE else android.view.View.GONE
        alc.view.visibility = if (i == 2) android.view.View.VISIBLE else android.view.View.GONE
        wt.view.visibility = if (i == 3) android.view.View.VISIBLE else android.view.View.GONE
        bud.view.visibility = if (i == 4) android.view.View.VISIBLE else android.view.View.GONE
        for ((k, c) in chips.withIndex()) {
            c.setTextColor(if (k == i) Color.WHITE else Pal.MUTED)
            c.background = a.rounded(if (k == i) Pal.BLUE else Pal.CARD, 18, if (k == i) Pal.BLUE else Pal.BORDER)
        }
        refresh()
    }

    fun refresh() { when (sel) { 0 -> shop.refresh(); 1 -> cal.refresh(); 2 -> alc.refresh(); 3 -> wt.refresh(); else -> bud.refresh() } }

    fun onResult(req: Int, res: Int, data: android.content.Intent?) = bud.onResult(req, res, data)
    fun openBudget() = pick(4)
    fun importUri(uri: android.net.Uri) = bud.importUri(uri)
}
