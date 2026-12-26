package dev.octoshrimpy.quik.feature.compose

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import dev.octoshrimpy.quik.R

class EmojiGridAdapter(
    private val onPick: (String) -> Unit
) : RecyclerView.Adapter<EmojiGridAdapter.Holder>() {

    var items: List<EmojiSearchEntry> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_emoji_search, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val entry = items[position]
        holder.emoji.text = entry.emoji
        holder.emoji.contentDescription = entry.name
        holder.emoji.setOnClickListener { onPick(entry.emoji) }
    }

    override fun getItemCount(): Int = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val emoji: TextView = view.findViewById(R.id.emojiText)
    }
}

class GifGridAdapter(
    private val isFavorite: (GifResult) -> Boolean,
    private val onToggleFavorite: (GifResult) -> Unit,
    private val onPick: (GifResult) -> Unit,
) : RecyclerView.Adapter<GifGridAdapter.Holder>() {

    var items: List<GifResult> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_gif_search, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val gif = items[position]
        holder.image.contentDescription = gif.title
        Glide.with(holder.image)
            .load(gif.previewUrl)
            .override(360, 360)
            .centerCrop()
            .into(holder.image)
        holder.star.setOnClickListener {
            onToggleFavorite(gif)
            bindFavorite(holder, gif)
        }
        bindFavorite(holder, gif)
        holder.itemView.setOnClickListener { onPick(gif) }
    }

    private fun bindFavorite(holder: Holder, gif: GifResult) {
        val favorite = isFavorite(gif)
        holder.star.setColorFilter(if (favorite) Color.rgb(255, 193, 7) else Color.WHITE)
        holder.star.alpha = if (favorite) 1f else 0.85f
        holder.star.contentDescription = holder.star.context.getString(
            if (favorite) R.string.gif_favorite_remove else R.string.gif_favorite_add
        )
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        Glide.with(holder.image).clear(holder.image)
    }

    override fun getItemCount(): Int = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewById(R.id.gifImage)
        val star: ImageView = view.findViewById(R.id.gifFavorite)
    }
}
