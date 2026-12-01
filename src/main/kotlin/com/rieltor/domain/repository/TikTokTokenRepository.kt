package com.rieltor.domain.repository

import com.rieltor.domain.model.StoredTokens

interface TikTokTokenRepository {
    fun save(tokens: StoredTokens)
    fun find(openId: String): StoredTokens?
    fun load(): StoredTokens?
    fun refresh(previous: StoredTokens, next: StoredTokens) {
        check(previous.openId == next.openId && load() == previous)
        save(next)
    }
}