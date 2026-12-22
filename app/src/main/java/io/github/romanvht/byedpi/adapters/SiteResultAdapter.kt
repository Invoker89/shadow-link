package io.github.romanvht.byedpi.adapters

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.data.SiteResult

class SiteResultAdapter : RecyclerView.Adapter<SiteResultAdapter.SiteViewHolder>() {

    private val sites = mutableListOf<SiteResult>()

    class SiteViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val siteTextView: TextView = view.findViewById(R.id.siteTextView)
        val resultTextView: TextView = view.findViewById(R.id.siteResultTextView)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SiteViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_site_result, parent, false)
        return SiteViewHolder(view)
    }

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: SiteViewHolder, position: Int) {
        val site = sites[position]
        holder.siteTextView.text = site.site
        if (site.directBlocked) {
            holder.resultTextView.text = holder.itemView.context.getString(R.string.test_site_direct_blocked)
            return
        }
        val base = "${site.successCount}/${site.totalCount}"
        var out = if (site.avgTimeMs > 0) {
            holder.itemView.context.getString(R.string.test_ping_value, base, site.avgTimeMs)
        } else base
        if (site.ttfbMs > 0) {
            out += " · " + holder.itemView.context.getString(R.string.test_ttfb_value, site.ttfbMs)
        }
        holder.resultTextView.text = out
    }

    override fun getItemCount(): Int {
        return sites.size
    }

    @SuppressLint("NotifyDataSetChanged")
    fun updateSites(newSites: List<SiteResult>) {
        sites.clear()
        sites.addAll(newSites)
        notifyDataSetChanged()
    }
}
