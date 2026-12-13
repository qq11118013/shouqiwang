package com.shouqiwang.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.shouqiwang.app.R
import com.shouqiwang.app.data.Message
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MessageAdapter(
    private val messages: List<Message>
) : RecyclerView.Adapter<MessageAdapter.VH>() {

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvTime: TextView = view.findViewById(R.id.tvTime)
        val tvContent: TextView = view.findViewById(R.id.tvContent)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_message, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val msg = messages[position]
        holder.tvTitle.text = msg.title ?: "微信消息"
        holder.tvTime.text = timeFormat.format(Date(msg.timestamp))
        holder.tvContent.text = msg.content.ifBlank { msg.fullText }
    }

    override fun getItemCount(): Int = messages.size

    fun submit(newList: List<Message>) {
        // 简单适配器，直接全量刷新
        (messages as? MutableList<Message>)?.let {
            it.clear()
            it.addAll(newList)
        }
        notifyDataSetChanged()
    }
}
