package com.kaixinguo.pc

import com.hongguotv.pad.ShelfKind
import com.hongguotv.pad.ShelfRepository

object FavoriteActions {
    suspend fun set(seriesId: String, on: Boolean): Boolean {
        if (!PcStore.loggedIn) {
            PcStore.setLocal("favorite", seriesId, on)
            PageMemo.favoriteCards = if (on) {
                if (PageMemo.favoriteCards.none { it.seriesId == seriesId }) PageMemo.favoriteCards
                else PageMemo.favoriteCards
            } else PageMemo.favoriteCards.filterNot { it.seriesId == seriesId }
            return true
        }
        val ok = runCatching { ShelfRepository.toggle(ShelfKind.Favorite, seriesId, on) }.getOrDefault(false)
        if (ok) {
            PcStore.setLocal("favorite", seriesId, on)
            PageMemo.favoriteAt = 0L
            if (!on) PageMemo.favoriteCards = PageMemo.favoriteCards.filterNot { it.seriesId == seriesId }
        }
        return ok
    }
}
