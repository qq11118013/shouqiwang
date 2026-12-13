package com.shouqiwang.app.ui

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.shouqiwang.app.R
import com.shouqiwang.app.data.Message
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class SearchActivity : AppCompatActivity() {

    private lateinit var etSearch: EditText
    private lateinit var rvMessages: RecyclerView
    private lateinit var tvEmpty: TextView
    private lateinit var adapter: MessageAdapter

    private val dao get() = com.shouqiwang.app.App.instance.database.messageDao()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)

        etSearch = findViewById(R.id.etSearch)
        rvMessages = findViewById(R.id.rvMessages)
        tvEmpty = findViewById(R.id.tvEmpty)

        adapter = MessageAdapter(emptyList())
        rvMessages.layoutManager = LinearLayoutManager(this)
        rvMessages.adapter = adapter

        findViewById<Button>(R.id.btnSearchGo).setOnClickListener {
            doSearch()
        }
        etSearch.setOnEditorActionListener { _, _, _ ->
            doSearch()
            true
        }

        // 默认显示最近消息
        loadRecent()
    }

    private fun doSearch() {
        val kw = etSearch.text.toString().trim()
        if (kw.isEmpty()) {
            loadRecent()
            return
        }
        lifecycleScope.launch {
            dao.search(kw).collectLatest { list ->
                showResult(list)
            }
        }
    }

    private fun loadRecent() {
        lifecycleScope.launch {
            dao.recent(100).collectLatest { list ->
                showResult(list)
            }
        }
    }

    private fun showResult(list: List<Message>) {
        adapter.submit(list)
        tvEmpty.visibility = if (list.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        rvMessages.visibility = if (list.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }
}
