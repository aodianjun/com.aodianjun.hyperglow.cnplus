package com.eza.hyperglow.root.lockscreen

/**
 * 一张锁屏媒体卡当前展示的歌曲信息(来自卡片自己的 MediaData 或歌名/歌手文本)。
 */
internal data class MediaCardLabel(val title: String?, val artist: String?) {
    val readable: Boolean get() = normalize(title).isNotEmpty()

    companion object {
        private val WHITESPACE = Regex("\\s+")

        /** 比较口径:去首尾空白、压连续空白、忽略大小写。 */
        fun normalize(value: String?): String =
            value?.trim()?.lowercase()?.replace(WHITESPACE, " ") ?: ""
    }
}

/**
 * 锁屏同时有多张媒体卡(例如视频 + 音乐)时,按歌词快照的歌名/歌手挑出歌词所属的那张。
 * 得分:歌名 + 歌手 3,仅歌名 2,仅歌手 1,0 为不匹配。
 */
internal object MediaCardMatcher {
    fun score(card: MediaCardLabel, title: String, artist: String): Int {
        val titleHit = textMatches(card.title, title)
        val artistHit = artistMatches(card.artist, artist)
        return when {
            titleHit && artistHit -> 3
            titleHit -> 2
            artistHit -> 1
            else -> 0
        }
    }

    /** 歌名比对:忽略空白/大小写后相等,或一方包含另一方(歌名被截断/带副标题时不丢匹配)。 */
    private fun textMatches(cardValue: String?, want: String): Boolean {
        val a = MediaCardLabel.normalize(cardValue)
        val b = MediaCardLabel.normalize(want)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        return shorter.length >= 2 && longer.contains(shorter)
    }

    /** 歌手比对:整串相等/包含,或按常见分隔符拆开后任一名对得上(多歌手卡只显示其一/被截断)。 */
    private fun artistMatches(cardArtist: String?, wantArtist: String): Boolean {
        if (textMatches(cardArtist, wantArtist)) return true
        val cardTokens = splitArtists(cardArtist)
        val wantTokens = splitArtists(wantArtist)
        if (cardTokens.isEmpty() || wantTokens.isEmpty()) return false
        return wantTokens.any { want -> cardTokens.any { card -> card == want || card.contains(want) || want.contains(card) } }
    }

    private fun splitArtists(raw: String?): List<String> =
        MediaCardLabel.normalize(raw)
            .split('/', '、', ',', '&', ';')
            .map { it.trim() }
            .filter { it.length >= 2 }

    /** 一张卡可能有多份可比对的信息(卡片自己的 MediaData、卡片上显示的歌名/歌手文本),取最高分。 */
    fun score(labels: List<MediaCardLabel>, title: String, artist: String): Int =
        labels.maxOfOrNull { score(it, title, artist) } ?: 0

    /**
     * 返回得分最高的卡片(同分取靠前的)。没有卡片对得上时:
     * - 卡片歌名可读 → 那是别的媒体(如正在播视频的卡),歌词不能盖上去,返回 null;
     * - 卡片歌名全都不可读(刚挂载/过渡态盲卡)→ 退回第一张,避免暂时丢歌词。
     */
    fun <T> pick(
        cards: List<T>,
        labels: (T) -> List<MediaCardLabel>,
        title: String,
        artist: String
    ): T? {
        if (cards.isEmpty()) return null
        if (MediaCardLabel.normalize(title).isEmpty() && MediaCardLabel.normalize(artist).isEmpty()) {
            return cards.first()
        }
        val scored = cards.map { it to score(labels(it), title, artist) }
        val best = scored.maxByOrNull { it.second } ?: return null
        if (best.second > 0) return best.first
        return cards.firstOrNull { candidate -> labels(candidate).none { it.readable } }
    }
}
