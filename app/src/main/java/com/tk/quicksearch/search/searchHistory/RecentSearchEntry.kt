package com.tk.quicksearch.search.searchHistory

/** Minimal recency entries used by RecentResultRankingUtils (Quick Search, MIT). */
sealed class RecentSearchEntry {
    data class Contact(val contactId: Long) : RecentSearchEntry()
    data class File(val uri: String) : RecentSearchEntry()
    data class Setting(val id: String) : RecentSearchEntry()
    data class AppShortcut(val shortcutKey: String) : RecentSearchEntry()
    data class AppSetting(val id: String) : RecentSearchEntry()
    data class Note(val noteId: Long) : RecentSearchEntry()
    data class Query(val query: String) : RecentSearchEntry()
}
