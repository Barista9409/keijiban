package io.github.barista9409.keijiban.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/**
 * 掲示物・ウィジェット設定・アプリ設定をまとめて 1 つの JSON（files/store.json）に保存する。
 * 書き込みは一時ファイル経由で置き換えるので、途中で落ちても壊れない。
 */
class Store private constructor(private val context: Context) {
    private val file = File(context.filesDir, "store.json")
    private val lock = Any()
    private val _state = MutableStateFlow(load())
    val state: StateFlow<StoreState> = _state.asStateFlow()

    val itemsDir: File get() = File(context.filesDir, "items").apply { mkdirs() }

    fun fileOf(item: Item): File = File(itemsDir, item.fileName)

    fun current(): StoreState = _state.value

    fun update(transform: (StoreState) -> StoreState): StoreState = synchronized(lock) {
        val next = transform(_state.value)
        if (next != _state.value) {
            save(next)
            _state.value = next
        }
        next
    }

    fun upsertItem(item: Item) = update { s ->
        val exists = s.items.any { it.id == item.id }
        s.copy(items = if (exists) s.items.map { if (it.id == item.id) item else it } else s.items + item)
    }

    fun updateItem(id: String, transform: (Item) -> Item) = update { s ->
        s.copy(items = s.items.map { if (it.id == id) transform(it) else it })
    }

    fun removeItem(id: String) {
        val item = current().item(id) ?: return
        update { s ->
            s.copy(
                items = s.items.filterNot { it.id == id },
                widgets = s.widgets.map { if (it.itemId == id) it.copy(itemId = null) else it },
            )
        }
        fileOf(item).delete()
    }

    fun upsertWidget(config: WidgetConfig) = update { s ->
        s.copy(widgets = s.widgets.filterNot { it.widgetId == config.widgetId } + config)
    }

    fun removeWidgets(ids: IntArray) = update { s ->
        s.copy(widgets = s.widgets.filterNot { it.widgetId in ids })
    }

    fun updateSettings(transform: (Settings) -> Settings) = update { s ->
        s.copy(settings = transform(s.settings))
    }

    private fun load(): StoreState = try {
        if (file.exists()) StoreState.fromJson(JSONObject(file.readText())) else StoreState()
    } catch (e: Exception) {
        StoreState()
    }

    private fun save(state: StoreState) {
        val tmp = File(file.parentFile, "store.json.tmp")
        tmp.writeText(state.toJson().toString(2))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        @Volatile private var instance: Store? = null
        fun get(context: Context): Store = instance ?: synchronized(this) {
            instance ?: Store(context.applicationContext).also { instance = it }
        }
    }
}
